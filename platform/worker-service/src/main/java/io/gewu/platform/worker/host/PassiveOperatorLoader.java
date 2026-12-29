package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ManifestJsonCodec;
import io.gewu.platform.plan.BoundedStagePlan;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.SamplingPlan;
import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.plan.TimeProfile;
import io.gewu.platform.plan.StrictAsyncPlan;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.PluginClassLoader;
import java.io.*;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

public final class PassiveOperatorLoader {
  public static final class LivePluginThreads extends IOException {
    private LivePluginThreads() { super("WORKER_PLUGIN_THREADS_ACTIVE"); }
  }

  private static final long JAR_LIMIT = 32L << 20;
  private final Path workspace;
  private final PackageMaterialClient material;
  private final SamplePlanAdmission.Profile admission;
  private final String sdkDigest;
  private final boolean timeExecution;
  private final boolean boundedStages;
  private final DeviceAreaProvider asyncProvider;

  public PassiveOperatorLoader(Path workspace, PackageMaterialClient material, SamplePlanAdmission.Profile admission, String sdkDigest) {
    this(workspace, material, admission, sdkDigest, false);
  }

  public PassiveOperatorLoader(Path workspace, PackageMaterialClient material, SamplePlanAdmission.Profile admission,
      String sdkDigest, boolean timeExecution) {
    this(workspace, material, admission, sdkDigest, timeExecution, false);
  }

  public PassiveOperatorLoader(Path workspace, PackageMaterialClient material, SamplePlanAdmission.Profile admission,
      String sdkDigest, boolean timeExecution, boolean boundedStages) {
    this(workspace,material,admission,sdkDigest,timeExecution,boundedStages,null);
  }

  public PassiveOperatorLoader(Path workspace, PackageMaterialClient material, SamplePlanAdmission.Profile admission,
      String sdkDigest, boolean timeExecution, boolean boundedStages, DeviceAreaProvider asyncProvider) {
    this.workspace = workspace;
    this.material = material;
    this.admission = admission;
    this.sdkDigest = sdkDigest;
    this.timeExecution = timeExecution;
    this.boundedStages = boundedStages;
    this.asyncProvider = asyncProvider;
  }

  public AutoCloseable open(Command command) throws Exception {
    var plan = command.plan();
    if (SamplingPlan.uses(plan)) return prepareSampling(command, plan);
    if (io.gewu.platform.plan.EventPlan.uses(plan) || io.gewu.platform.plan.AlarmPlan.uses(plan)
        || io.gewu.platform.plan.MeterPlan.uses(plan) || io.gewu.platform.plan.PowerPlan.uses(plan))
      return EventPackages.load(workspace, material, sdkDigest, command, plan);
    boolean bounded = SamplePlanAdmission.usesBoundedStageTime(plan);
    boolean strict = StrictAsyncPlan.uses(plan);
    boolean stageExchange = timeExecution && SamplePlanAdmission.usesStageExchangeTime(plan);
    var timeRoute = timeExecution && SamplePlanAdmission.usesPointTime(plan)
        ? SamplePlanAdmission.verifyTime(plan, admission) : null;
    if (command.selectedStageId() != null && !bounded && !strict && !stageExchange && timeRoute == null) {
      throw new IllegalStateException("WORKER_STAGE_PREPARATION_PROFILE_UNSUPPORTED");
    }
    if (strict) {
      if (asyncProvider == null) throw new IllegalStateException("STRICT_ASYNC_DISABLED");
      StrictAsyncPlan.verifyHost(plan,admission);
    } else if (bounded) {
      // 本进程必须显式开放有界阶段执行。准入文件中的 profile 只限定部署范围。
      if (!timeExecution || !boundedStages) throw new IllegalStateException("WORKER_BOUNDED_STAGE_TIME_DISABLED");
      BoundedStagePlan.verifyHost(plan, admission);
    } else if (stageExchange) SamplePlanAdmission.verifyStageExchangeTime(plan, admission);
    else if (timeRoute == null) SamplePlanAdmission.verify(plan,admission);
    var directory = Files.createTempDirectory(workspace,"passive-run-");
    var resources = new OwnedPreparation(directory);
    try {
      var factories = new HashMap<String,OperatorFactory>();
      PreparedAsyncRun.Operation asyncOperation = null;
      var nodeTypes = new HashMap<String,String>();
      var selectedNodes = command.nodesForPreparation(plan);
      for (var node : selectedNodes) {
        String digest = node.resolved().packageDigest().value();
        String old = nodeTypes.putIfAbsent(digest,node.resolved().operatorType());
        if (old!=null && !old.equals(node.resolved().operatorType())) throw new IOException("WORKER_PACKAGE_TYPE_CONFLICT");
      }
      var requiresFactory = new HashSet<String>();
      for (var node : selectedNodes) {
        if (node.role()==ExecutionPlan.Role.OPERATOR) requiresFactory.add(node.resolved().packageDigest().value());
      }
      for (var binding : command.bindings()) {
        Path archive = resources.file(".zip");
        material.fetch(command,binding,sdkDigest,archive);
        try (var zip = new ZipFile(archive.toFile())) {
          Manifest manifest = manifest(zip);
          if (!manifest.operatorType().equals(nodeTypes.get(binding.packageDigest())))
            throw new IOException("WORKER_PACKAGE_TYPE_MISMATCH");
          // 历史固定计划可能缺少包声明。加载工厂前核对精确归档，拒绝缺失的必需部署能力。
          boolean supported = strict && requiresFactory.contains(binding.packageDigest()) ? StrictAsyncPlan.supportsPackage(manifest)
              : bounded ? BoundedStagePlan.meetsPackageRequirements(manifest, plan.stages().get(0).demands().time().profile())
              : stageExchange ? SamplePlanAdmission.meetsStageExchangePackageRequirements(manifest)
              : timeRoute == null ? SamplePlanAdmission.meetsPackageRequirements(manifest)
              : SamplePlanAdmission.meetsTimePackageRequirements(manifest);
          if (!supported)
            throw new IllegalStateException("WORKER_PACKAGE_CAPABILITY_UNSUPPORTED");
          if (requiresFactory.contains(binding.packageDigest())) {
            var factory = factory(zip,manifest.backend(),resources);
            factories.put(binding.packageDigest(),factory);
            if (strict) {
              var node = plan.nodes().stream().filter(n -> n.role() == ExecutionPlan.Role.OPERATOR).findFirst().orElseThrow();
              asyncOperation = bindAsync(zip,manifest,node,factory.getClass().getClassLoader(),resources);
            }
          }
        }
      }
      if (stageExchange || bounded) return openTimeStages(command, plan, factories, resources);
      if (strict) {
        var node = plan.nodes().stream().filter(n -> n.role() == ExecutionPlan.Role.OPERATOR).findFirst().orElseThrow();
        var factory = factories.get(node.resolved().packageDigest().value());
        var plugin = factory.getClass().getClassLoader();
        var context = new OperatorExecutionContext(new Identity(command.runScope()),node.resolved(),node.resourceSnapshots());
        try (var invocation = new PluginInvocationScope(plugin)) {
          var operator = Objects.requireNonNull(factory.create(node.resolved(),context));
          holdPlugin(operator::close,plugin,resources);
          operator.open();
          return new PreparedAsyncRun(command,node,StrictAsyncPlan.verify(plan),operator,context,
              Objects.requireNonNull(asyncOperation),asyncProvider,plugin,resources);
        }
      }
      if (timeRoute != null) {
        var resolved = plan.nodes().stream().filter(node -> node.role() == ExecutionPlan.Role.OPERATOR)
            .findFirst().orElseThrow().resolved();
        var runner = new TimeOperatorRunner(new Identity(command.runScope()), resolved,
            timeRoute.input().edge().to().portId().value(), timeRoute.input().edge().contract(),
            Objects.requireNonNull(factories.get(resolved.packageDigest().value())));
        resources.hold(runner);
        return new PreparedTimeRun(command, Map.of(timeRoute.stage().stageId().value(), runner), resources);
      }
      // 仅业务算子走 SDK 工厂。来源与捕获节点的连接器由后续宿主准备句柄提供。
      var opened = new HashMap<Identity,PreparedSampleRun.Node>();
      for (var node : plan.nodes()) {
        if (node.role()!=ExecutionPlan.Role.OPERATOR) continue;
        var resolved = node.resolved();
        var entry = Objects.requireNonNull(factories.get(resolved.packageDigest().value()));
        var context = new OperatorExecutionContext(new Identity(command.runScope()),resolved);
        var plugin=entry.getClass().getClassLoader();
        try (var invocation=new PluginInvocationScope(plugin)) {
          var operator=Objects.requireNonNull(entry.create(resolved,context));
          resources.hold(() -> {
            try (var closing=new PluginInvocationScope(plugin)) {
              operator.close();
            }
          });
          operator.open();
          opened.put(resolved.nodeId(),new PreparedSampleRun.Node(operator,context,plugin));
        }
      }
      return new PreparedSampleRun(command,opened,resources);
    } catch (Exception | LinkageError | AssertionError failure) {
      try { resources.close(); }
      catch (Exception release) {
        failure.addSuppressed(release);
        throw new io.gewu.platform.worker.application.PreparationLedger.Unreleased(resources,failure);
      }
      if (failure instanceof Exception expected) throw expected;
      throw new IOException("WORKER_PLUGIN_PREPARATION_FAILED",failure);
    }
  }

  /** 固定会话被动装配整个采样计划。任一节点或输入端口缺失时统一关闭，不能签发局部就绪。 */
  private AutoCloseable prepareSampling(Command command, ExecutionPlan plan) throws Exception {
    if (command.selectedStageId() != null || command.recoveryPoint() != null)
      throw new IllegalArgumentException("SAMPLING_FULL_PLAN_REQUIRED");
    SamplingPlan.compile(plan);
    var resources = new OwnedPreparation(Files.createTempDirectory(workspace, "sampling-run-"));
    try {
      var inputs = new HashMap<Identity, Map<String, EventContract>>();
      plan.exchanges().forEach(exchange -> connect(inputs, exchange.edge()));
      plan.stages().forEach(stage -> stage.internalEdges().forEach(edge -> connect(inputs, edge)));

      var opened = new HashMap<Identity, Object>();
      for (var binding : command.bindings()) {
        var archive = resources.file(".zip");
        material.fetch(command, binding, sdkDigest, archive);
        try (var zip = new ZipFile(archive.toFile())) {
          var manifest = manifest(zip);
          var factory = factory(zip, manifest.backend(), resources);
          var loader = factory.getClass().getClassLoader();
          for (var spec : plan.nodes()) {
            var node = spec.resolved();
            if (!node.packageDigest().value().equals(binding.packageDigest())) continue;
            if (!node.operatorType().equals(manifest.operatorType())) throw new IOException("WORKER_PACKAGE_TYPE_MISMATCH");
            var context = new OperatorExecutionContext(new Identity(command.runScope()), node, spec.resourceSnapshots());
            try (var invocation = new PluginInvocationScope(loader)) {
              var operator = factory.create(node, context);
              holdPlugin(operator::close, loader, resources);
              operator.open();
              Object instance = spec.role() == ExecutionPlan.Role.SINK ? (ReceiptOutput) operator
                  : new SamplingGroupRunner(manifest, node, context, operator, inputs.getOrDefault(node.nodeId(), Map.of()));
              if (opened.put(node.nodeId(), instance) != null) throw new IOException("SAMPLING_NODE_DUPLICATE");
            }
          }
        }
      }
      if (opened.size() != plan.nodes().size()) throw new IOException("SAMPLING_NODE_MISSING");
      return new PreparedSamplingRun(plan, Map.copyOf(opened), resources);
    } catch (Exception | LinkageError | AssertionError error) {
      try { resources.close(); }
      catch (Exception release) {
        error.addSuppressed(release);
        throw new io.gewu.platform.worker.application.PreparationLedger.Unreleased(resources, error);
      }
      if (error instanceof Exception expected) throw expected;
      throw new IOException("WORKER_PLUGIN_PREPARATION_FAILED", error);
    }
  }

  private static void connect(Map<Identity, Map<String, EventContract>> inputs, ExecutionPlan.EdgeSpec edge) {
    var ports = inputs.computeIfAbsent(edge.to().nodeId(), ignored -> new HashMap<>());
    var old = ports.putIfAbsent(edge.to().portId().value(), edge.contract());
    if (old != null && !old.equals(edge.contract())) throw new IllegalArgumentException("SAMPLING_PORT_CONFLICT");
  }

  private static PreparedTimeRun openTimeStages(Command command, ExecutionPlan plan,
      Map<String, OperatorFactory> factories, OwnedPreparation resources) {
    var nodes = new HashMap<Identity, ExecutionPlan.NodeSpec>();
    for (var node : plan.nodes()) nodes.put(node.resolved().nodeId(), node);

    // 已验证的冻结计划确定命令内各阶段的实体工厂、边与资源。先保管，再打开，关闭失败可按原命令重试。
    var stages = new HashMap<String, TimeOperatorRunner>();
    for (var stage : plan.stages()) {
      if (stage.role() != ExecutionPlan.Role.OPERATOR) continue;
      if (command.selectedStageId() != null && !command.selectedStageId().equals(stage.stageId().value())) continue;
      var input = plan.exchanges().stream().filter(edge -> edge.toStage().equals(stage.stageId()))
          .findFirst().orElseThrow().edge();
      var output = plan.exchanges().stream().filter(edge -> edge.fromStage().equals(stage.stageId()))
          .findFirst().orElseThrow().edge();
      var chain = new ArrayList<TimeOperatorRunner.OperatorBinding>();
      for (var nodeId : stage.nodeIds()) {
        var node = nodes.get(nodeId);
        var resolved = node.resolved();
        var next = output.from().nodeId().equals(nodeId) ? output
            : stage.internalEdges().stream().filter(edge -> edge.from().nodeId().equals(nodeId))
                .findFirst().orElseThrow();
        chain.add(new TimeOperatorRunner.OperatorBinding(resolved, input.to().portId(), input.contract(),
            next.from().portId(), node.resourceSnapshots(), factories.get(resolved.packageDigest().value())));
        input = next;
      }
      var time = TimeProfile.require(stage.demands().time().profile());
      var runner = new TimeOperatorRunner(new Identity(command.runScope()), stage.demands().partition().keyDomain(), time, chain);
      resources.hold(runner);
      runner.open();
      stages.put(stage.stageId().value(), runner);
    }
    return new PreparedTimeRun(command, stages, resources);
  }

  /** 按原包摘要、schema 字节和声明重建执行器，单个对象一次只服务一个物理尝试。 */
  private static PreparedAsyncRun.Operation bindAsync(ZipFile zip, Manifest manifest, ExecutionPlan.NodeSpec node,
      ClassLoader loader, OwnedPreparation resources) throws Exception {
    var expected = node.resolved().asyncOperation();
    if (!manifest.backend().asyncOperations().equals(List.of(expected.declaration())) || !manifest.backend().codecs().isEmpty())
      throw new IllegalArgumentException("ASYNC_OPERATION_MATERIAL_MISMATCH");
    var declaration = expected.declaration();
    var schemas = new HashMap<PackagePath,AsyncValueSchema>();
    var digests = new HashMap<PackagePath,PackageDigest>();
    for (var path : List.of(declaration.parameterSchema(),declaration.resultSchema(),declaration.continuationSchema())) {
      var entry = zip.getEntry(path.value());
      if (entry == null || entry.isDirectory() || entry.getSize() < 1 || entry.getSize() > 65_536)
        throw new IllegalArgumentException("ASYNC_SCHEMA_MATERIAL_MISSING");
      try (var in = zip.getInputStream(entry)) {
        var bytes = in.readNBytes(65_537);
        if (bytes.length != entry.getSize()) throw new IOException("ASYNC_SCHEMA_SIZE_MISMATCH");
        digests.put(path,PackageDigest.ofBytes(bytes));
        schemas.put(path,new AsyncValueSchema(bytes));
      }
    }
    if (!expected.equals(OperationRef.bind(node.resolved().packageDigest(),declaration,digests)))
      throw new IllegalArgumentException("ASYNC_OPERATION_MATERIAL_MISMATCH");
    var executors = new ArrayList<PackageAsyncExecutor>();
    try (var invocation = new PluginInvocationScope(loader)) {
      var type = Class.forName(declaration.implementationClass(),false,loader).asSubclass(PackageAsyncExecutor.class);
      if (type.getClassLoader() != loader) throw new IOException("ASYNC_EXECUTOR_ORIGIN_MISMATCH");
      var constructor = type.getConstructor();
      for (int i=0; i<4; i++) {
        var executor = constructor.newInstance();
        holdPlugin(executor,loader,resources);
        executor.open(node.resourceSnapshots());
        executors.add(executor);
      }
    }
    return new PreparedAsyncRun.Operation(schemas.get(declaration.parameterSchema()),schemas.get(declaration.resultSchema()),
        schemas.get(declaration.continuationSchema()),List.copyOf(executors));
  }

  static void holdPlugin(AutoCloseable handle,ClassLoader loader,OwnedPreparation resources) {
    resources.hold(() -> {
      try (var invocation = new PluginInvocationScope(loader)) { handle.close(); }
    });
  }

  static Manifest manifest(ZipFile zip) throws IOException {
    var entry = zip.getEntry("manifest.json");
    if (entry==null || entry.isDirectory()) throw new IOException("WORKER_MANIFEST_MISSING");
    try (var input = zip.getInputStream(entry)) {
      byte[] bytes = input.readNBytes(1_048_577);
      if (bytes.length>1_048_576) throw new IOException("WORKER_MANIFEST_LIMIT");
      return new ManifestJsonCodec().read(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
    }
  }

  static OperatorFactory factory(ZipFile zip, Manifest.Backend backend, OwnedPreparation resources) throws Exception {
    var urls = new ArrayList<URL>();
    urls.add(copyJar(zip,zip.getEntry(backend.entryJar().value()),resources));
    if (backend.dependencyDirectory()!=null) {
      String prefix = backend.dependencyDirectory().value()+"/";
      var entries = zip.stream().filter(row -> !row.isDirectory() && row.getName().startsWith(prefix)
          && row.getName().endsWith(".jar")).sorted(Comparator.comparing(ZipEntry::getName)).toList();
      if (entries.size()>63) throw new IOException("WORKER_DEPENDENCY_LIMIT");
      for (var dependency : entries) urls.add(copyJar(zip,dependency,resources));
    }
    var loader = new PluginClassLoader(urls.toArray(URL[]::new));
    resources.hold(() -> {
      // 已成功的算子关闭回调不重做。尚有归属本包的线程时保留加载器及原材料。
      if (PluginInvocationScope.hasLiveThreads(loader)) throw new LivePluginThreads();
      loader.close();
    });
    try (var invocation=new PluginInvocationScope(loader)) {
      var type=Class.forName(backend.factoryClass(),false,loader).asSubclass(OperatorFactory.class);
      if (type.getClassLoader()!=loader) throw new IOException("WORKER_FACTORY_ORIGIN_MISMATCH");
      return type.getConstructor().newInstance();
    }
  }

  private static URL copyJar(ZipFile zip, ZipEntry entry, OwnedPreparation resources) throws IOException {
    if (entry==null || entry.isDirectory() || entry.getSize()<1 || entry.getSize()>JAR_LIMIT)
      throw new IOException("WORKER_JAR_LIMIT_OR_MISSING");
    Path target = resources.file(".jar");
    try (var input = zip.getInputStream(entry); var output = Files.newOutputStream(target)) {
      long copied = 0;
      int count;
      byte[] buffer = new byte[65536];
      while ((count=input.read(buffer))!=-1) {
        copied+=count;
        if (count==0 || copied>entry.getSize()) throw new IOException("WORKER_JAR_LENGTH_MISMATCH");
        output.write(buffer,0,count);
      }
      if (copied!=entry.getSize()) throw new IOException("WORKER_JAR_LENGTH_MISMATCH");
    }
    return target.toUri().toURL();
  }

  static final class OwnedPreparation implements AutoCloseable {
    private final Deque<AutoCloseable> releases = new ArrayDeque<>();
    private final Path directory;

    OwnedPreparation(Path directory) {
      this.directory=directory;
      hold(() -> Files.deleteIfExists(directory));
    }

    void hold(AutoCloseable release) { releases.push(release); }

    Path file(String suffix) throws IOException {
      var path = Files.createTempFile(directory,"material-",suffix);
      hold(() -> Files.deleteIfExists(path));
      return path;
    }

    @Override public void close() throws Exception {
      // 逆序释放，失败动作保留原位置以便按相同命令复查。释放前不会将阶段记为 CLOSED。
      while (!releases.isEmpty()) {
        try { releases.peek().close(); }
        catch (LinkageError | AssertionError failed) { throw new IOException("WORKER_PLUGIN_CLOSE_FAILED",failed); }
        releases.pop();
      }
    }
  }
}
