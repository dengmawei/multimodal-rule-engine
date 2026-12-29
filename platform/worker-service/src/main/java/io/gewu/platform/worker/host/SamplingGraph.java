package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.PassiveOperatorLoader.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.WorkerPreparation.Command;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.host.PartitionRoutes.Scope;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.zip.ZipFile;

/**
 * 受信控制端交付同次准入结果和取材命令。图拥有加载器和本机全部分区实例，
 * 入口、接管日志、计算日志、共享执行池与实时授权仍由会话持有。停稳全部分区后才释放包。
 */
public final class SamplingGraph implements AutoCloseable {
  public static final Identity VERSION = new Identity("sampling-graph-v1");
  private record Package(Manifest manifest, OperatorFactory factory) {}

  private final OwnedPreparation owner;
  private final Map<Partition, SamplingStage> stages = new LinkedHashMap<>();
  private final List<RuntimeSamplingStage> runtimeStages = new ArrayList<>();
  record Passive(SamplingKernel kernel, PackageDigest base) {}
  final Map<Partition, Passive> passive = new LinkedHashMap<>();
  private volatile boolean closed;

  boolean closed() { return closed; }

  private SamplingGraph(OwnedPreparation owner) { this.owner = owner; }

  /** 每个许可须绑定该版本的逻辑分区及实时写权。命令不接受试算前缀或局部节点替换。 */
  public static SamplingGraph open(Path workspace, PackageMaterialClient materials, Command command,
                                   OperatorPlanAdmission.Compiled admitted, PartitionRoutes routes,
                                   Collection<Permit> local, Consumer<Permit> authorize) throws Exception {
    return assemble(workspace, materials, command, admitted, routes, local, Permit::partition, authorize,
        (graph, permit, kernel, base) -> graph.stages.put(permit.partition(),
            new SamplingStage(permit, new Boundary(permit.partition(), 0, 0, base), authorize, kernel)));
  }

  /** 只接受正式签发并已查清原尝试的日志。控制方按命令、会话、计划、分区及实时授权核实 current。 */
  public static SamplingGraph openRuntime(Path workspace, PackageMaterialClient materials, Command command,
                                          OperatorPlanAdmission.Compiled admitted, PartitionRoutes routes,
                                          Collection<RuntimeSamplingStage.Binding> local) throws Exception {
    return assemble(workspace, materials, command, admitted, routes, local,
        binding -> RuntimeSamplingStage.address(binding.journal().current().head().partition()),
        binding -> binding.journal().current(),
        (graph, binding, kernel, base) -> graph.runtimeStages.add(new RuntimeSamplingStage(binding, kernel,
            routes, base)));
  }

  private interface Installation<T> {
    void install(SamplingGraph graph, T assignment, SamplingKernel kernel, PackageDigest base);
  }

  /** 只创建候选实例。未安装任何日志、授权、调度、订阅或外发端点。 */
  static SamplingGraph prepare(Path workspace, PackageMaterialClient materials, Command command,
                               OperatorPlanAdmission.Compiled admitted, PartitionRoutes routes,
                               Collection<Partition> partitions) throws Exception {
    return assemble(workspace, materials, command, admitted, routes, partitions, id -> id, ignored -> {},
        (graph, id, kernel, base) -> graph.passive.put(id, new Passive(kernel, base)));
  }

  Path originFile() throws IOException { return owner.file(".origin"); }

  /** 上段日志已关闭且新段已核权。保留原包和零态，废弃所有绑定旧日志的执行实例。 */
  synchronized void detach() {
    if (closed) throw new IllegalStateException("GRAPH_REOPEN_REQUIRED");
    runtimeStages.forEach(RuntimeSamplingStage::stop);
    runtimeStages.clear();
  }

  synchronized void activate(PartitionRoutes routes, Map<Partition, RuntimeSamplingStage.Binding> bindings) {
    if (closed || !runtimeStages.isEmpty() || !passive.keySet().equals(bindings.keySet()))
      throw new IllegalStateException("GRAPH_ASSIGNMENT_MISMATCH");
    for (var entry : passive.entrySet()) {
      var part = entry.getValue();
      runtimeStages.add(new RuntimeSamplingStage(bindings.get(entry.getKey()), part.kernel(), routes, part.base()));
    }
    runtimeStages.forEach(RuntimeSamplingStage::current);
  }

  private static <T> SamplingGraph assemble(Path workspace, PackageMaterialClient materials, Command command,
                                           OperatorPlanAdmission.Compiled admitted, PartitionRoutes routes,
                                           Collection<T> local, java.util.function.Function<T, Partition> address,
                                           Consumer<T> authorize, Installation<T> installation) throws Exception {
    var plan = command.plan();
    if (command.selectedStageId() != null || command.recoveryPoint() != null || !SamplingPlan.uses(plan)
        || !admitted.space().value().equals(command.spaceId())
        || !ExecutionPlanCodec.freeze(admitted.graph()).digest().value().equals(command.planPayloadDigest()))
      throw new IllegalArgumentException("GRAPH_ADMISSION_MISMATCH");

    var layout = admitted.partitions();
    layout.request().requireGraph(plan);
    var permits = List.copyOf(local);
    if (permits.isEmpty()) throw new IllegalArgumentException("GRAPH_ASSIGNMENT_MISSING");
    var scope = Scope.of(address.apply(permits.get(0)));
    if (!scope.space().equals(admitted.space()) || !scope.run().value().equals(command.runScope())
        || !routes.plan(scope).digest().equals(layout.digest()))
      throw new IllegalArgumentException("GRAPH_SCOPE_MISMATCH");

    var assigned = new LinkedHashMap<Partition, T>();
    for (var permit : permits) {
      var id = address.apply(permit);
      if (!Scope.of(id).equals(scope) || assigned.put(id, permit) != null)
        throw new IllegalArgumentException("GRAPH_ASSIGNMENT_MISMATCH");
      authorize.accept(permit);
    }

    var sdk = LocalSdkBinding.fingerprint(workspace);
    var owner = new OwnedPreparation(Files.createTempDirectory(workspace, "sampling-graph-"));
    var graph = new SamplingGraph(owner);
    try {
      // 先核对整图材料，再创建任何算子。SDK、运行引用、目录代次、验证尝试与 ZIP 摘要由取材客户端核实。
      var packages = new HashMap<PackageDigest, Package>();
      for (var binding : command.bindings()) {
        var archive = owner.file(".zip");
        materials.fetch(command, binding, sdk.value(), archive);
        try (var zip = new ZipFile(archive.toFile())) {
          var manifest = manifest(zip);
          packages.put(new PackageDigest(binding.packageDigest()),
              new Package(manifest, factory(zip, manifest.backend(), owner)));
        }
      }

      var nodes = new HashMap<Identity, NodeSpec>();
      for (var spec : plan.nodes()) {
        var node = spec.resolved();
        nodes.put(node.nodeId(), spec);
        if (!packages.get(node.packageDigest()).manifest().operatorType().equals(node.operatorType()))
          throw new IOException("WORKER_PACKAGE_TYPE_MISMATCH");
      }

      for (var stage : plan.stages()) {
        var keys = new LinkedHashMap<Partition, Set<Identity>>();
        var placement = layout.request().stages().stream()
            .filter(s -> stage.stageId().equals(s.stageId())).findFirst().orElseThrow();
        // 空分区同样保留原点和槽位，禁止从缺少成员推断该分区不存在。
        for (int i = 0; i < placement.budgets().size(); i++) {
          var id = new Partition(scope.space(), scope.run(), scope.version(), stage.stageId(), new Identity("p" + i));
          if (assigned.containsKey(id)) keys.put(id, new LinkedHashSet<>());
        }
        for (var member : placement.members()) {
          var part = routes.partition(scope.space(), scope.run(), scope.version(), stage.stageId(), member.key());
          var id = new Partition(scope.space(), scope.run(), scope.version(), stage.stageId(), part);
          keys.computeIfAbsent(id, ignored -> new LinkedHashSet<>()).add(member.key());
        }
        for (var entry : keys.entrySet()) {
          var id = entry.getKey();
          var permit = assigned.remove(id);
          if (permit == null) continue;
          authorize.accept(permit);
          var base = PlanningFingerprint.of("sampling-graph-v1", List.of(id.spaceId(), id.runScope(),
              id.version(), id.stageId(), id.partitionId(), command.planPayloadDigest(),
              layout.digest(), admitted.fingerprint(), sdk));
          var instance = new SamplingKernel(id,
              new SamplingTopology(plan, layout, stage, id, nodes), entry.getValue());
          for (var node : stage.nodeIds()) {
            var spec = nodes.get(node);
            var material = packages.get(spec.resolved().packageDigest());
            instance.bind(spec, material.manifest(), material.factory(), owner);
          }
          authorize.accept(permit);
          installation.install(graph, permit, instance, base);
        }
      }
      if (!assigned.isEmpty()) throw new IllegalArgumentException("GRAPH_ASSIGNMENT_MISMATCH");
      return graph;
    } catch (Exception | LinkageError | AssertionError failure) {
      try { owner.close(); }
      catch (Exception release) {
        failure.addSuppressed(release);
        throw new io.gewu.platform.worker.application.PreparationLedger.Unreleased(owner, failure);
      }
      throw failure;
    }
  }

  public Collection<SamplingStage> stages() { return List.copyOf(stages.values()); }

  public Collection<RuntimeSamplingStage> runtimeStages() { return List.copyOf(runtimeStages); }

  @Override public synchronized void close() throws Exception {
    if (!closed) {
      for (var stage : stages.values()) stage.requireStopped();
      stages.values().forEach(SamplingStage::stop);
      runtimeStages.forEach(RuntimeSamplingStage::stop);
      closed = true;
    }
    owner.close();
  }
}
