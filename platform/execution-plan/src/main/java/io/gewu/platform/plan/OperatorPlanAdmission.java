package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/**
 * 在工作台切阶段之后编译目标计划。包回执、资产授权与宿主证明均由服务端独立取得，
 * 不能由画布提交。发布、试算、接管分别重取这些材料，不复用预览的准入结论。
 */
public final class OperatorPlanAdmission {
  private OperatorPlanAdmission() {}

  /** 保留请求原文以核对 RPC 摘要，重新序列化集合不保证原字节顺序。 */
  public record Proof(PackagePlanningWire.Definition definition, String resolutionJson,
                      PackagePlanningWire.Response response) {
    /** 从已鉴权的两次 RPC 原文组装。先查各自的请求身份，再确认两次读取的是同一份安装证据。 */
    public static Proof capture(String discoverRequest, String discoverReply, String resolveRequest, String resolveReply) {
      var first = PackagePlanningWire.request(discoverRequest);
      var discovery = PackagePlanningWire.response(discoverReply);
      var second = PackagePlanningWire.request(resolveRequest);
      var resolution = PackagePlanningWire.response(resolveReply);
      String base = path(first.node().nodeId());
      check(first.phase() == PlanningWire.Phase.DISCOVER && discovery.phase() == first.phase()
          && discovery.requestDigest().equals(PlanningWire.digest(discoverRequest)),
          "DISCOVERY_PROOF_MISMATCH", base + "/requestDigest");
      check(second.phase() == PlanningWire.Phase.RESOLVE && resolution.phase() == second.phase()
          && resolution.requestDigest().equals(PlanningWire.digest(resolveRequest)),
          "RESOLUTION_PROOF_MISMATCH", base + "/requestDigest");
      for (var reply : List.of(discovery, resolution)) {
        if ("OK".equals(reply.code())) continue;
        String field = reply.diagnostics().stream().map(Diagnostic::location).filter(Objects::nonNull)
            .map(Diagnostic.Location::jsonPointer).filter(Objects::nonNull).findFirst().orElse("");
        throw new Rejected(reply.code(), base + field);
      }
      var frozen = PackagePlanningWire.discoveryDigest(first.node(), discovery.basis(), discovery.definition());
      check(first.node().equals(second.node()) && discovery.basis().equals(resolution.basis())
          && frozen.equals(discovery.discoveryDigest()) && frozen.equals(second.discoveryDigest())
          && frozen.equals(resolution.discoveryDigest()), "DISCOVERY_DIGEST_MISMATCH", base + "/discoveryDigest");
      return new Proof(discovery.definition(), resolveRequest, resolution);
    }
  }

  public record Format(StateDescriptor.Kind kind, Identity codec, Revision version) {}

  /** 进度按节点提供合并后的全部输入证明，恢复组合包含动作代次、状态和输入位置。 */
  public record Target(Set<String> capabilities, Set<Format> formats, Set<Identity> resourceClasses,
                       Map<Identity, RuntimeWindow.ProgressSource> progress, Set<Identity> reliableCutoff,
                       boolean atomicRecovery) {
    public Target {
      capabilities = Set.copyOf(capabilities);
      formats = Set.copyOf(formats);
      resourceClasses = Set.copyOf(resourceClasses);
      progress = Map.copyOf(progress);
      reliableCutoff = Set.copyOf(reliableCutoff);
    }
  }

  /** 授权由资产侧逐版本核验，传入原版资源正文，不接受客户端提供的覆盖结论。 */
  public record Assets(AssetResourceRef.ReadScope access, Map<AssetResourceRef, String> documents,
                       Map<PackageDigest, BindingSnapshot> relations) {
    public Assets {
      documents = Map.copyOf(documents);
      relations = Map.copyOf(relations);
    }
  }

  public record Detail(Identity node, PackageDigest digest, Identity keyDomain, String clock,
                       long stateBytes, long timers, String scope, List<String> capabilities) {}

  /** 仅供读取已核验的图、分区和解释。正式调用仍只接受 Compiled，不接受隔离结果。 */
  public sealed interface PlanView permits Compiled, AlarmAdmission.IsolatedAlarm {
    Identity space();
    ExecutionPlan graph();
    LogicalPartitionPlan partitions();
    PackageDigest fingerprint();
    WorkbenchMessages.Plan preview(WorkbenchMessages.GraphRef ref, String previewId, long editSequence,
                                   Identity node, String snapshotId);
  }

  public record Compiled(Identity space, ExecutionPlan graph, LogicalPartitionPlan partitions, PackageDigest fingerprint,
                         List<Detail> details) implements PlanView {
    public Compiled {
      // 公开构造器也是正式边界，不能用隔离视图的字段拼出带告警旁路的运行材料。
      requireRuntime(graph);
      details = List.copyOf(details);
    }

    /** 页面协议每次解释选中的一个精确包，计划指纹始终包含全图与分区。 */
    public WorkbenchMessages.Plan preview(WorkbenchMessages.GraphRef ref, String previewId, long editSequence,
                                          Identity node, String snapshotId) {
      return explain(this, details, ref, previewId, editSequence, node, snapshotId);
    }
  }

  static WorkbenchMessages.Plan explain(PlanView view, List<Detail> details, WorkbenchMessages.GraphRef ref,
      String previewId, long editSequence, Identity node, String snapshotId) {
    check(ref.spaceId().equals(view.space().value()), "SPACE_MISMATCH", "/graph/spaceId");
    var detail = details.stream().filter(d -> d.node().equals(node)).findFirst().orElseThrow();
    var plan = new WorkbenchMessages.PlanRef(ref, view.fingerprint().value(), detail.digest().value(), snapshotId);
    var caps = details.stream().flatMap(d -> d.capabilities().stream()).distinct().sorted().toList();
    String key = detail.keyDomain() == null ? "无键" : detail.keyDomain().value();
    return new WorkbenchMessages.Plan(previewId, editSequence, plan, key, caps,
        "按 " + key + " 计算，" + detail.clock() + "，每键状态 " + detail.stateBytes()
            + " 字节，动作上限 " + detail.timers() + "，" + detail.scope()
            + "，分区策略 " + view.partitions().selected().strategy());
  }

  public static final class Rejected extends IllegalArgumentException {
    private final String pointer;

    Rejected(String code, String pointer) {
      super(code);
      this.pointer = pointer;
    }

    public String pointer() { return pointer; }
  }

  static void check(boolean condition, String code, String pointer) {
    if (!condition) throw new Rejected(code, pointer);
  }

  static String path(Identity id) { return "/nodes/" + id.value(); }

  private static void requireRuntime(ExecutionPlan plan) {
    AlarmPlan.requireRuntime(plan);
    // 即使有人摘掉旁路，也不能让原来的带目标指纹变成无目标计划。
    if (AlarmPlan.uses(plan)) AlarmPlan.verifyStored(plan);
  }

  public static Compiled compile(ExecutionPlan plan, Map<Identity, Proof> proofs, Target target,
                                 Assets assets, PartitionPlanner.Request request, PartitionPlanner.Strategy strategy) {
    requireRuntime(plan);
    var verified = validate(plan, proofs, target, assets, request, strategy);
    return new Compiled(assets.access().spaceId(), plan, verified.partitions(),
        PlanningFingerprint.of("operator-admission-v1", verified.basis()), verified.details());
  }

  /** 内部校验结果不携带运行许可。各入口用独立用途的指纹和结果类型，不能由请求指定准入方式。 */
  record Validation(LogicalPartitionPlan partitions, List<Object> basis, List<Detail> details) {}

  static Validation validate(ExecutionPlan plan, Map<Identity, Proof> proofs, Target target,
                             Assets assets, PartitionPlanner.Request request, PartitionPlanner.Strategy strategy) {
    var nodes = new LinkedHashMap<Identity, NodeSpec>();
    var inputs = new HashMap<Identity, InputContracts>();
    var details = new LinkedHashMap<Identity, Detail>();
    var windows = new HashMap<Identity, ManagedRules.Window>();
    var meterKeys = new HashMap<Identity, Set<Identity>>();
    var bindings = new ArrayList<Object>();
    for (var spec : plan.nodes()) {
      var node = spec.resolved();
      var id = node.nodeId();
      check(nodes.put(id, spec) == null, "PLAN_NODE_DUPLICATE", path(id));
      var proof = proofs.get(id);
      inputs.put(id, verifyBinding(spec, proof, assets.access().spaceId()));
      details.put(id, describe(spec, target, assets, windows, meterKeys));
      bindings.add(List.of(proof.response().discoveryDigest(), node,
          target.progress().getOrDefault(id, RuntimeWindow.ProgressSource.NONE), target.reliableCutoff().contains(id)));
    }
    check(!nodes.isEmpty() && proofs.keySet().equals(nodes.keySet()), "PLAN_NODE_COVERAGE", "/nodes");

    verifyEdges(plan, nodes, inputs, windows);
    var partitions = partitions(plan, details, request, strategy, assets, meterKeys);
    return new Validation(partitions, List.of(plan.planFingerprint(), List.copyOf(bindings), partitions.digest()),
        List.copyOf(details.values()));
  }

  private static InputContracts verifyBinding(NodeSpec spec, Proof proof, Identity space) {
    var node = spec.resolved();
    String base = path(node.nodeId());
    check(proof != null, "PACKAGE_PROOF_REQUIRED", base + "/packageDigest");
    var response = proof.response();
    check(response.phase() == PlanningWire.Phase.RESOLVE && response.code().equals("OK")
        && response.requestDigest().equals(PlanningWire.digest(proof.resolutionJson())),
        "RESOLUTION_PROOF_MISMATCH", base + "/requestDigest");
    PackagePlanningWire.Request request;
    try {
      request = PackagePlanningWire.request(proof.resolutionJson());
    } catch (WireException malformed) {
      throw new Rejected("INVALID_RESOLUTION_REQUEST", base + "/request");
    }
    var pin = request.node();
    check(pin.packageDigest().equals(node.packageDigest()), "PACKAGE_DIGEST_MISMATCH", base + "/packageDigest");
    check(pin.nodeId().equals(node.nodeId()) && pin.spaceId().equals(space)
        && pin.operatorType().equals(node.operatorType()) && pin.catalogGeneration().equals(spec.catalogGeneration())
        && response.basis().validationAttempt().equals(spec.validationAttempt()),
        "PACKAGE_BINDING_MISMATCH", base + "/catalogGeneration");
    check(response.discoveryDigest().equals(request.discoveryDigest())
        && response.discoveryDigest().equals(PackagePlanningWire.discoveryDigest(pin, response.basis(), proof.definition())),
        "DISCOVERY_DIGEST_MISMATCH", base + "/discoveryDigest");

    ConfigurationJsonCodec.Document config;
    try {
      config = new ConfigurationJsonCodec().canonicalize(proof.definition().canonicalConfigJson());
    } catch (WireException malformed) {
      throw new Rejected("CONFIG_FINGERPRINT_MISMATCH", base + "/configFingerprint");
    }
    check(config.value().equals(node.canonicalConfig().value()) && config.fingerprint().equals(node.configFingerprint())
        && config.fingerprint().equals(proof.definition().configFingerprint()),
        "CONFIG_FINGERPRINT_MISMATCH", base + "/configFingerprint");
    check(new HashSet<>(proof.definition().ports().ports()).equals(new HashSet<>(node.portShape().ports())),
        "PORT_SHAPE_UNSTABLE", base + "/ports");
    check(response.resolved().equals(node), "RESOLVED_NODE_MISMATCH", base + "/resolved");
    check(PlanningFingerprint.of("node-resource-context-v1", pin.context()).equals(spec.resourceContextFingerprint()),
        "RESOURCE_CONTEXT_MISMATCH", base + "/resources");
    node.fixedDependencies().forEach((id, digest) -> {
      var snapshot = spec.resourceSnapshots().get(id);
      check(snapshot != null && snapshot.equals(pin.context().resources().get(id))
          && snapshot.contentDigest().equals(digest) && !snapshot.permittedActions().isEmpty(),
          "RESOURCE_BINDING_MISMATCH", base + "/resources/" + id.value());
    });
    check(node.fixedDependencies().keySet().equals(spec.resourceSnapshots().keySet()),
        "UNBOUND_RESOURCE", base + "/resources");
    return request.inputs();
  }

  private static Detail describe(NodeSpec spec, Target target, Assets assets, Map<Identity, ManagedRules.Window> windows,
                                 Map<Identity, Set<Identity>> meterKeys) {
    var node = spec.resolved();
    var id = node.nodeId();
    var base = path(id);
    var caps = node.requiredCapabilities();
    var demands = node.requirements();
    check(target.resourceClasses().contains(demands.resourceClass()), "RESOURCE_CLASS_MISSING",
        base + "/requirements/resourceClass");
    boolean managed = ManagedProfile.requested(node);
    boolean legacyTimer = caps.contains("EVENT_TIME_TIMER_V1");
    if (managed || legacyTimer || !node.stateDescriptors().isEmpty()) {
      check(demands.partition().keyDomain() != null && caps.contains("KEYED_STATE_V1"),
          "KEYED_STATE_REQUIRED", base + "/requirements/partition");
      check(target.atomicRecovery(), "ATOMIC_RECOVERY_REQUIRED", base + "/stateDescriptors");
    }
    long bytes = 0;
    for (int i = 0; i < node.stateDescriptors().size(); i++) {
      var state = node.stateDescriptors().get(i);
      var field = base + "/stateDescriptors/" + i;
      check(target.formats().contains(new Format(state.kind(), state.codecId(), state.stateFormatVersion())),
          "STATE_FORMAT_UNSUPPORTED", field + "/stateFormatVersion");
      try {
        int copies = managed && state.namespaceSchema() != null ? ManagedProfile.MAX_WINDOWS : 1;
        bytes = Math.addExact(bytes, Math.multiplyExact(state.resourceLimit().maximumBytes(), copies));
      } catch (ArithmeticException overflow) {
        throw new Rejected("STATE_BUDGET_OVERFLOW", field + "/resourceLimit");
      }
    }

    String clock = demands.time().domain().name();
    String scope = "固定依赖 " + node.fixedDependencies().size() + " 项";
    if (managed) {
      ManagedProfile profile;
      try {
        profile = ManagedProfile.require(node, target.capabilities());
      } catch (IllegalArgumentException invalid) {
        throw new Rejected(invalid.getMessage(), base + (invalid.getMessage().startsWith("MANAGED_STATE")
            ? "/stateDescriptors" : "/requiredCapabilities"));
      }
      var rules = new ManagedRules(spec, target, assets);
      clock = rules.clock(profile);
      var window = rules.window();
      if (window != null) {
        windows.put(id, window);
        clock += "，窗口 " + window.startMillis() + " 至 " + window.endMillis() + "，" + window.metric();
      }
      scope = rules.metering(scope, meterKeys);
    } else if (legacyTimer) {
      check(demands.time().domain() == EventContract.TimeDomain.EVENT_TIME
          && target.progress().getOrDefault(id, RuntimeWindow.ProgressSource.NONE) != RuntimeWindow.ProgressSource.NONE,
          "TRUSTED_PROGRESS_REQUIRED", base + "/requirements/time");
    }
    check(target.capabilities().containsAll(caps), "CAPABILITY_MISSING", base + "/requiredCapabilities");
    return new Detail(id, node.packageDigest(), demands.partition().keyDomain(), clock, bytes,
        managed ? ManagedProfile.MAX_TIMERS : legacyTimer ? 1 : 0, scope, caps.stream().sorted().toList());
  }

  private static void verifyEdges(ExecutionPlan plan, Map<Identity, NodeSpec> nodes,
                                  Map<Identity, InputContracts> inputs, Map<Identity, ManagedRules.Window> windows) {
    var routes = new HashMap<Identity, Mode>();
    var inline = new HashSet<Identity>();
    for (var stage : plan.stages())
      for (var edge : stage.internalEdges()) {
        inline.add(edge.edgeId());
        routes.put(edge.edgeId(), Mode.FORWARD);
      }
    for (var exchange : plan.exchanges()) routes.put(exchange.edge().edgeId(), exchange.mode());

    var edges = new ArrayList<EdgeSpec>();
    for (var stage : plan.stages()) {
      for (var id : stage.nodeIds()) {
        check(nodes.containsKey(id), "PLAN_NODE_OWNERSHIP", path(id));
        var node = nodes.get(id).resolved();
        var input = inputs.get(id);
        var ports = new HashSet<String>();
        var upstream = new ArrayList<Identity>();
        for (var port : node.portShape().ports()) {
          String field = path(id) + "/ports/" + port.portId();
          if (port.direction() == PortContract.Direction.OUTPUT) {
            compare(port, node.outputContracts().get(port.portId()), field);
            check(PlanningContractChecks.matchesInherited(port, node.outputContracts().get(port.portId()), input),
                "INHERITED_CONTRACT_MISMATCH", field);
            continue;
          }
          ports.add(port.portId());
          var bindings = input.byPort().getOrDefault(port.portId(), List.of());
          check(bindings.size() >= port.connections().min() && bindings.size() <= port.connections().max(),
              "INPUT_CARDINALITY", field);
          for (var binding : bindings) {
            compare(port, binding.contract(), field);
            upstream.add(binding.upstreamNodeId());
            edges.add(new EdgeSpec(binding.edgeId(),
                new PortRef(binding.upstreamNodeId(), new Identity(binding.upstreamPortId())),
                new PortRef(id, new Identity(port.portId())), binding.contract()));
          }
        }
        check(ports.containsAll(input.byPort().keySet()), "UNKNOWN_INPUT_PORT", path(id) + "/ports");
        ManagedRules.inherit(id, upstream, windows);
        if (ManagedProfile.requested(node) && node.stateDescriptors().stream().anyMatch(s -> s.namespaceSchema() != null))
          check(windows.containsKey(id), "WINDOW_REQUIRED", path(id) + "/config/window");
      }
    }
    try {
      // 此处只核交换、端口与归属。正式准入在 compile 入口和 Compiled 构造时分别把关。
      ExecutionPlanVerifier.verifyStored(plan, plan.nodes(), edges, plan.terminals(), routes, inline);
    } catch (IllegalArgumentException invalid) {
      throw new Rejected(invalid.getMessage(), "/edges");
    }
  }

  private static void compare(PortContract port, EventContract contract, String field) {
    var problem = PlanningContractChecks.compare(port.requirement(), contract);
    if (problem == null) return;
    if (problem.fieldPath() != null)
      field += "/fields/" + problem.fieldPath().replace("~", "~0").replace("/", "~1");
    throw new Rejected(problem.code(), field);
  }

  private static void verifyRelations(ExecutionPlan plan, PartitionPlanner.Request request, Assets assets) {
    // 旧版采样按原协议复核。受管入口和原事件定时入口的换键只允许使用已授权的完整成员关系。
    if (SamplingPlan.uses(plan) && plan.nodes().stream().noneMatch(spec -> ManagedProfile.requested(spec.resolved())
        || spec.resolved().requiredCapabilities().contains("EVENT_TIME_TIMER_V1"))) {
      request.requireGraph(plan);
      return;
    }
    request.requireTopology(plan);
    var destinations = new HashMap<Identity, Identity>();
    plan.exchanges().forEach(e -> destinations.put(e.exchangeId(), e.edge().to().nodeId()));
    var nodes = new HashMap<Identity, NodeSpec>();
    plan.nodes().forEach(n -> nodes.put(n.resolved().nodeId(), n));
    for (var exchange : request.exchanges()) {
      if (exchange.links().isEmpty()) continue;
      var snapshot = assets.relations().get(exchange.relationDigest());
      var node = nodes.get(destinations.get(exchange.exchangeId()));
      String field = "/exchanges/" + exchange.exchangeId().value() + "/relationDigest";
      check(snapshot != null && snapshot.ref().spaceId().equals(assets.access().spaceId())
          && node.resourceSnapshots().values().stream().anyMatch(r -> r.kind() == ResourceSnapshot.Kind.RELATION
              && r.permittedActions().contains("readMembers") && r.contentDigest().equals(exchange.relationDigest())),
          "PARTITION_RELATION_REQUIRED", field);
      check(exchange.equals(PartitionPlanner.Exchange.toGroup(exchange.exchangeId(), exchange.fromStage(),
          exchange.toStage(), snapshot)), "PARTITION_RELATION_MISMATCH", field);
    }
  }

  private static LogicalPartitionPlan partitions(ExecutionPlan plan, Map<Identity, Detail> details,
                                                 PartitionPlanner.Request request, PartitionPlanner.Strategy strategy,
                                                 Assets assets, Map<Identity, Set<Identity>> meterKeys) {
    try {
      verifyRelations(plan, request, assets);
      var stages = new HashMap<Identity, PartitionPlanner.Stage>();
      request.stages().forEach(stage -> stages.put(stage.stageId(), stage));
      for (var stage : plan.stages()) {
        var layout = stages.get(stage.stageId());
        if (layout == null) continue;
        long bytes = 0;
        long timers = 0;
        for (var id : stage.nodeIds()) {
          bytes = Math.addExact(bytes, details.get(id).stateBytes());
          timers = Math.addExact(timers, details.get(id).timers());
          var allowed = meterKeys.get(id);
          if (allowed != null)
            for (var member : layout.members())
              check(allowed.contains(member.key()), "METER_KEY_OUT_OF_SCOPE",
                  "/stages/" + stage.stageId().value() + "/members/" + member.key().value());
        }
        for (var member : layout.members()) {
          var field = "/stages/" + stage.stageId().value() + "/members/" + member.key().value();
          check(member.stateBytes() >= bytes, "PARTITION_STATE_UNDERESTIMATED", field + "/stateBytes");
          check(member.timers() >= timers, "PARTITION_TIMER_UNDERESTIMATED", field + "/timers");
        }
      }
      var conflict = PartitionPlanner.evaluate(request, strategy).conflict();
      if (conflict != null)
        throw new Rejected(conflict.reason(), "/stages/" + conflict.stageId().value() + "/budgets");
      return LogicalPartitionPlan.freeze(request, strategy);
    } catch (Rejected problem) {
      throw problem;
    } catch (IllegalArgumentException invalid) {
      throw new Rejected(invalid.getMessage(), "/partitions");
    } catch (ArithmeticException overflow) {
      throw new Rejected("PARTITION_BUDGET_OVERFLOW", "/partitions");
    }
  }
}
