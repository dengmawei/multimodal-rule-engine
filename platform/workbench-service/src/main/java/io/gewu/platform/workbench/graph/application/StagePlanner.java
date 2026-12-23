package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.BoundedStagePlan;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.plan.SamplingPlan;
import io.gewu.platform.json.PackagePlanningWire.Context;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.TimeProfile;
import io.gewu.platform.plan.StrictAsyncPlan;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.domain.LogicalGraph;
import io.gewu.platform.workbench.graph.domain.LogicalGraph.Edge;
import io.gewu.platform.workbench.graph.domain.LogicalGraph.Endpoint;
import java.util.*;

/** 只有可信的图解析结果和平台准入声明可生成计划。 */
public final class StagePlanner {
  private static final Identity RULES = new Identity("stage-planner-v1");

  /** 由平台准入提供，不能从算子名称或用户草稿推断物理能力。 */
  public record NodeEvidence(Role role, Connector connector, boolean fusionSafe, boolean independentScaling,
      Set<String> retainedPartitionOutputs, boolean boundedSource) {
    public NodeEvidence {
      Objects.requireNonNull(role);
      if ((role == Role.OPERATOR) != (connector == null))
        throw new IllegalArgumentException("connector proof must match role");
      if (boundedSource && role != Role.SOURCE)
        throw new IllegalArgumentException("bounded source proof requires a source");
      retainedPartitionOutputs = Set.copyOf(retainedPartitionOutputs);
      retainedPartitionOutputs.forEach(Identity::new);
    }
  }

  public record StateFormat(StateDescriptor.Kind kind, Identity codecId, Revision version) {
    public StateFormat {
      Objects.requireNonNull(kind);
      Objects.requireNonNull(codecId);
      Objects.requireNonNull(version);
    }
  }

  public record Capabilities(Identity profile, Set<Identity> ordering, Set<Identity> time, Set<Identity> publication,
      Set<Identity> resourceClasses, Set<NodeRequirements.AsyncMode> async, Set<StateFormat> state,
      Set<EventContract.ChangeMode> changes, Map<Mode, Set<Identity>> exchange, Set<TerminalMode> terminal,
      Set<Identity> connectorProfiles, Set<Identity> keyEncodings, boolean boundedEnd) {
    public Capabilities {
      Objects.requireNonNull(profile);
      ordering = Set.copyOf(ordering);
      time = Set.copyOf(time);
      publication = Set.copyOf(publication);
      resourceClasses = Set.copyOf(resourceClasses);
      async = Set.copyOf(async);
      state = Set.copyOf(state);
      changes = Set.copyOf(changes);
      var admitted = new EnumMap<Mode, Set<Identity>>(Mode.class);
      exchange.forEach((mode, profiles) -> admitted.put(mode, Set.copyOf(profiles)));
      exchange = Map.copyOf(admitted);
      terminal = Set.copyOf(terminal);
      connectorProfiles = Set.copyOf(connectorProfiles);
      keyEncodings = Set.copyOf(keyEncodings);
    }

    boolean admits(Mode mode, Identity orderingProfile) {
      return exchange.getOrDefault(mode, Set.of()).contains(orderingProfile);
    }
  }

  public record Issue(String code, String nodeId, String edgeId, String portId) {}
  public record Result(ExecutionPlan plan, List<Issue> issues) {
    public Result { issues = List.copyOf(issues); }
  }

  public Result plan(GraphSemanticAnalyzer.Result analyzed,
      Map<String, NodeEvidence> evidence, List<TerminalSpec> terminals, Capabilities capabilities) {
    return plan(analyzed, evidence, terminals, capabilities, Map.of());
  }

  public Result plan(GraphSemanticAnalyzer.Result analyzed, Map<String, NodeEvidence> evidence,
      List<TerminalSpec> terminals, Capabilities capabilities, Map<Identity, ResourceSnapshot> resources) {
    return plan(analyzed, evidence, terminals, capabilities, resources, Map.of());
  }

  /** 逐节点取回包服务核对过的授权视图，同名资源在不同节点可有不同权限。 */
  public Result plan(GraphSemanticAnalyzer.Result analyzed, Map<String, NodeEvidence> evidence,
      List<TerminalSpec> terminals, Capabilities capabilities, Map<Identity, ResourceSnapshot> resources,
      Map<Identity, Context> contexts) {
    var topology = new GraphStructureAnalyzer().analyze(analyzed.graph());
    var issues = new LinkedHashSet<Issue>();
    if (topology.order().isEmpty() && topology.issues().isEmpty()) issues.add(issue("PLAN_GRAPH_EMPTY", null));
    for (var problem : topology.issues())
      issues.add(new Issue(problem.code(),problem.nodeId(),problem.edgeId(),problem.portId()));
    if (!issues.isEmpty()) return failed(issues);

    var inputs = new HashMap<String,List<Edge>>();
    var outputs = new HashMap<String,List<Edge>>();
    var links = new HashMap<Endpoint,Integer>();
    for (var edge : topology.edges()) {
      inputs.computeIfAbsent(edge.to().nodeId(), ignored -> new ArrayList<>()).add(edge);
      outputs.computeIfAbsent(edge.from().nodeId(), ignored -> new ArrayList<>()).add(edge);
      links.merge(edge.from(),1,Integer::sum);
      links.merge(edge.to(),1,Integer::sum);
    }
    var nodeSpecs = nodeSpecs(analyzed,evidence,capabilities,topology.order(),resources,contexts,issues);
    var terminalIndex = validateTerminals(terminals,capabilities,nodeSpecs,links,issues);
    // 只有已准入的终结策略才可满足图语义阶段报告的缺失出口。
    for (var problem : analyzed.issues()) {
      if (problem.detail() != null && problem.detail().severity() != Diagnostic.Severity.ERROR) continue;
      if (problem.code().equals("OUTPUT_CARDINALITY") && problem.nodeId() != null && problem.portId() != null
          && terminalIndex.containsKey(new Endpoint(problem.nodeId(),problem.portId()))) continue;
      issues.add(new Issue(problem.code(),problem.nodeId(),problem.edgeId(),problem.portId()));
    }
    if (!issues.isEmpty()) return failed(issues);
    checkPaths(topology.order(),nodeSpecs,inputs,outputs,terminalIndex.keySet(),issues);
    checkPorts(nodeSpecs,links,terminalIndex,issues);
    checkBoundedSources(topology.order(),nodeSpecs,evidence,inputs,issues);

    var edges = new LinkedHashMap<String,EdgeSpec>();
    var modes = new HashMap<Identity,Mode>();
    var inlined = new HashSet<Identity>();
    for (var edge : topology.edges()) {
      var event = analyzed.edgeContracts().get(edge.edgeId());
      var upstream = nodeSpecs.get(edge.from().nodeId()).resolved();
      var downstream = nodeSpecs.get(edge.to().nodeId()).resolved();
      if (event == null || !event.equals(upstream.outputContracts().get(edge.from().portId()))
          || downstream.portShape().ports().stream().noneMatch(port -> port.portId().equals(edge.to().portId())
              && port.direction() == PortContract.Direction.INPUT)) {
        issues.add(at("PLAN_EDGE_PROOF_MISSING",edge));
        continue;
      }
      var edgeId = new Identity(edge.edgeId());
      edges.put(edge.edgeId(),new EdgeSpec(edgeId,portRef(edge.from()),portRef(edge.to()),event));
      boolean eligible = canFuse(edge,nodeSpecs,evidence,inputs,outputs,terminalIndex.keySet());
      var mode = routing(edge, event, upstream, nodeSpecs.get(edge.to().nodeId()),
          evidence.get(edge.from().nodeId()), eligible, capabilities, issues);
      if (mode != null) modes.put(edgeId,mode);
      if (mode == Mode.FORWARD && eligible) inlined.add(edgeId);
    }
    if (!issues.isEmpty()) return failed(issues);

    var owners = new HashMap<String,StageDraft>();
    var groups = new ArrayList<StageDraft>();
    for (String node : topology.order()) {
      var incoming = inputs.getOrDefault(node,List.of());
      StageDraft stage = null;
      if (incoming.size() == 1) {
        var edge = incoming.get(0);
        if (inlined.contains(new Identity(edge.edgeId())))
          stage = owners.get(edge.from().nodeId());
      }
      if (stage == null) {
        stage = new StageDraft(nodeSpecs.get(node));
        groups.add(stage);
      }
      stage.members.add(new Identity(node));
      owners.put(node,stage);
    }
    for (var stage : groups) stage.identify();

    var exchanges = new ArrayList<ExchangeSpec>();
    for (var edge : topology.edges()) {
      var from = owners.get(edge.from().nodeId());
      var to = owners.get(edge.to().nodeId());
      var link = edges.get(edge.edgeId());
      if (from == to) {
        from.internal.add(link);
        continue;
      }
      var mode = modes.get(link.edgeId());
      // 每条跨阶段逻辑边使用独立稳定端口，保留多生产者及分支的传输责任。
      from.outputPorts.add(new PortMapping(link.edgeId(),link.from(),link.edgeId()));
      to.inputPorts.add(new PortMapping(link.edgeId(),link.to(),link.edgeId()));
      var key = PlanIdentity.identity("exchange",List.of(link.edgeId(),from.id,to.id,link.from().portId(),
          link.to().portId(),mode));
      exchanges.add(new ExchangeSpec(key,link,from.id,to.id,link.edgeId(),link.edgeId(),mode,
          to.demands.partition(),to.demands.orderingProfile()));
    }
    var plan = PlanIdentity.build(RULES,nodeSpecs,evidence,capabilities,
        groups.stream().map(StageDraft::finish).toList(),exchanges,List.copyOf(terminalIndex.values()),
        List.copyOf(edges.values()),modes,inlined);
    if (SamplingPlan.uses(plan)) {
      try {
        SamplingPlan.compile(plan);
      } catch (SamplingPlan.Rejected rejected) {
        issues.add(new Issue(rejected.getMessage(), rejected.nodeId, rejected.edgeId, rejected.portId));
        return failed(issues);
      }
    } else if (StrictAsyncPlan.uses(plan)) {
      try {
        StrictAsyncPlan.verify(plan);
      } catch (IllegalArgumentException unsupported) {
        issues.add(issue(unsupported.getMessage(), null));
        return failed(issues);
      }
    } else if (SamplePlanAdmission.usesStagedTime(plan)) {
      try {
        if (SamplePlanAdmission.usesBoundedStageTime(plan)) BoundedStagePlan.verify(plan);
        else SamplePlanAdmission.verifyStageExchangeContract(plan);
      } catch (IllegalArgumentException unsupported) {
        issues.add(issue(unsupported.getMessage(),null));
        return failed(issues);
      }
    }
    return new Result(plan,List.of());
  }

  private static Map<String,NodeSpec> nodeSpecs(GraphSemanticAnalyzer.Result analyzed, Map<String,NodeEvidence> evidence,
      Capabilities caps, List<String> order, Map<Identity,ResourceSnapshot> resources,
      Map<Identity,Context> contexts, Set<Issue> issues) {
    var specs = new LinkedHashMap<String,NodeSpec>();
    var original = new HashMap<String,LogicalGraph.Node>();
    for (var node : analyzed.graph().nodes()) original.put(node.nodeId(),node);
    for (String id : order) {
      var resolved = analyzed.nodes().get(id);
      var discovery = analyzed.discovered().get(id);
      var supplied = evidence.get(id);
      var binding = original.get(id).packageBinding();
      if (resolved == null || discovery == null || !binding.equals(discovery.binding())
          || !id.equals(discovery.nodeId()) || !id.equals(resolved.nodeId().value())
          || !binding.digest().equals(resolved.packageDigest().value())
          || !binding.operatorType().equals(resolved.operatorType())
          || !discovery.configFingerprint().equals(resolved.configFingerprint())
          || !Set.copyOf(discovery.ports().ports()).equals(Set.copyOf(resolved.portShape().ports()))) {
        issues.add(issue("PLAN_NODE_PROOF_MISSING",id));
        continue;
      }
      if (supplied == null) {
        issues.add(issue("NODE_EXECUTION_EVIDENCE_REQUIRED",id));
        continue;
      }
      var actual = resolved.requirements();
      // 严格异步的请求和续体归业务 onEvent 所有。连接器的异步 I/O 由接入或交付协议保管。
      if (actual.asyncMode() == NodeRequirements.AsyncMode.STRICT && supplied.role() != Role.OPERATOR) {
        issues.add(issue("STRICT_ASYNC_OPERATOR_REQUIRED", id));
        continue;
      }

      if (!caps.ordering().contains(actual.orderingProfile()) || !caps.time().contains(actual.time().profile())
          || !caps.publication().contains(actual.publicationProfile()) || !caps.resourceClasses().contains(actual.resourceClass())
          || !caps.async().contains(actual.asyncMode()) || !caps.changes().containsAll(actual.outputChanges())
          || resolved.stateDescriptors().stream().anyMatch(state -> !caps.state().contains(
              new StateFormat(state.kind(),state.codecId(),state.stateFormatVersion())))
          || actual.time().boundedEndRequired() && !caps.boundedEnd()
          || actual.partition().keySemantics() != null && !caps.keyEncodings().contains(actual.partition().keySemantics().encoding())
          || supplied.connector() != null && !caps.connectorProfiles().contains(supplied.connector().profile())) {
        issues.add(issue("NODE_EXECUTION_PROFILE_UNSUPPORTED",id));
      }
      if (!resolved.outputContracts().keySet().containsAll(supplied.retainedPartitionOutputs()))
        issues.add(issue("PARTITION_EVIDENCE_INVALID",id));
      var snapshots = new HashMap<Identity,ResourceSnapshot>();
      boolean lookup = resolved.requiredCapabilities().contains(StrictAsyncPlan.EXECUTOR);
      if (SamplingPlan.uses(resolved)) {
        var context = contexts.get(resolved.nodeId());
        if (context == null || !discovery.resourceContextFingerprint().equals(
            PlanningFingerprint.of("node-resource-context-v1", context))) {
          issues.add(issue("SAMPLING_CONTEXT_MISMATCH", id));
          continue;
        }
        for (var dependency : resolved.fixedDependencies().entrySet()) {
          var snapshot = context.resources().get(dependency.getKey());
          if (snapshot == null || !dependency.getValue().equals(snapshot.contentDigest())) {
            issues.add(issue("SAMPLING_RESOURCE_REQUIRED", id));
          } else {
            snapshots.put(dependency.getKey(), snapshot);
          }
        }
      } else if (lookup || NodeRequirements.Time.STAGE_EXCHANGE_EVENT_TIME_MS_V1.equals(actual.time().profile())
          || NodeRequirements.Time.usesBoundedStageTime(actual.time().profile())) {
        // 插件声明依赖身份和摘要，工作台使用当前空间的授权快照核对内容。
        resolved.fixedDependencies().forEach((key, digest) -> {
          var snapshot = resources.get(key);
          if (snapshot == null || !key.equals(snapshot.resourceId()) || !digest.equals(snapshot.contentDigest())) {
            issues.add(issue(lookup ? "STRICT_ASYNC_FIXED_RESOURCE_REQUIRED" : NodeRequirements.Time.usesBoundedStageTime(actual.time().profile())
                ? "BOUNDED_STAGE_FIXED_RESOURCE_REQUIRED" : "STAGE_EXCHANGE_FIXED_RELATION_REQUIRED", id));
          } else {
            snapshots.put(key, snapshot);
          }
        });
      }
      specs.put(id,new NodeSpec(resolved,new Revision(Long.toString(binding.generation())),discovery.validationAttempt(),
          supplied.role(),supplied.connector(),discovery.resourceContextFingerprint(),snapshots));
    }
    return specs;
  }

  private static Map<Endpoint,TerminalSpec> validateTerminals(List<TerminalSpec> terminals, Capabilities caps,
      Map<String,NodeSpec> nodes, Map<Endpoint,Integer> links, Set<Issue> issues) {
    var found = new LinkedHashMap<Endpoint,TerminalSpec>();
    var order = Comparator.comparing((TerminalSpec value) -> value.output().nodeId().value())
        .thenComparing(value -> value.output().portId().value());
    for (var terminal : terminals.stream().sorted(order).toList()) {
      String node = terminal.output().nodeId().value(), name = terminal.output().portId().value();
      var endpoint = new Endpoint(node,name);
      var value = nodes.get(node);
      boolean valid = caps.terminal().contains(terminal.mode()) && links.getOrDefault(endpoint,0) == 0 && value != null
          && value.resolved().portShape().ports().stream().anyMatch(port -> port.portId().equals(name)
              && port.direction() == PortContract.Direction.OUTPUT && port.connections().min() <= 1 && port.connections().max() >= 1);
      if (!valid || found.putIfAbsent(endpoint,terminal) != null)
        issues.add(new Issue("TERMINAL_POLICY_INVALID",node,null,name));
    }
    return found;
  }

  private static void checkPorts(Map<String,NodeSpec> nodes, Map<Endpoint,Integer> links,
      Map<Endpoint,TerminalSpec> terminals, Set<Issue> issues) {
    nodes.forEach((node,spec) -> {
      for (var port : spec.resolved().portShape().ports()) {
        var key = new Endpoint(node,port.portId());
        int count = links.getOrDefault(key,0) + (terminals.containsKey(key) ? 1 : 0);
        if (count < port.connections().min() || count > port.connections().max())
          issues.add(new Issue("PLAN_PORT_CARDINALITY",node,null,port.portId()));
        if (count == 0 && port.direction() == PortContract.Direction.OUTPUT)
          issues.add(new Issue("TERMINAL_REQUIRED",node,null,port.portId()));
      }
    });
  }

  private static void checkPaths(List<String> order, Map<String,NodeSpec> nodes,
      Map<String,List<Edge>> inputs, Map<String,List<Edge>> outputs, Set<Endpoint> terminals, Set<Issue> issues) {
    var begins = new HashSet<String>();
    var ends = new HashSet<String>();
    terminals.forEach(terminal -> ends.add(terminal.nodeId()));
    for (String node : order) {
      var role = nodes.get(node).role();
      if (role == Role.SOURCE && inputs.containsKey(node) || role == Role.SINK && outputs.containsKey(node))
        issues.add(issue("CONNECTOR_ROLE_BOUNDARY_INVALID",node));
      if (role == Role.SOURCE || inputs.getOrDefault(node,List.of()).stream().anyMatch(edge -> begins.contains(edge.from().nodeId())))
        begins.add(node);
    }
    for (int i=order.size()-1; i>=0; i--) {
      String node = order.get(i);
      if (nodes.get(node).role() == Role.SINK
          || outputs.getOrDefault(node,List.of()).stream().anyMatch(edge -> ends.contains(edge.to().nodeId()))) ends.add(node);
      if (!begins.contains(node) || !ends.contains(node)) issues.add(issue("SOURCE_TERMINAL_PATH_REQUIRED",node));
    }
  }

  private static void checkBoundedSources(List<String> order, Map<String,NodeSpec> nodes,
      Map<String,NodeEvidence> evidence, Map<String,List<Edge>> inputs, Set<Issue> issues) {
    var bounded = new HashSet<String>();
    for (String id : order) {
      var incoming = inputs.getOrDefault(id,List.of());
      var node = nodes.get(id);
      // 有界收尾要求所有实际输入都能结束，任一未证明的来源都会阻断该合流。
      boolean complete = node.role() == Role.SOURCE ? evidence.get(id).boundedSource()
          : !incoming.isEmpty() && incoming.stream().allMatch(edge -> bounded.contains(edge.from().nodeId()));
      if (complete) bounded.add(id);
      if (node.resolved().requirements().time().boundedEndRequired() && !complete)
        issues.add(issue("BOUNDED_SOURCE_PROOF_REQUIRED",id));
    }
  }

  private static Mode routing(Edge edge, EventContract event, ResolvedNode upstream, NodeSpec target,
      NodeEvidence source, boolean inlineEligible, Capabilities caps, Set<Issue> issues) {
    var from = upstream.requirements();
    var downstream = target.resolved();
    var to = downstream.requirements();
    var key = to.partition().keySemantics();
    // 首批只承认相同的时间进度协议，跨 profile 需要另有可验证的转换接口。
    if (!from.time().profile().equals(to.time().profile()) || to.time().domain() != event.timeSemantics().domain()
        || to.time().completeChangesRequired() && !event.changeSemantics().completeChanges()) {
      issues.add(at("STAGE_TIME_OR_CHANGE_EVIDENCE_MISSING",edge));
      return null;
    }
    // 在规划期从原边契约证明毫秒精度和变化模式，避免部署后截断时间或丢失修订。
    if (NodeRequirements.Time.POINT_EVENT_TIME_MS_V1.equals(to.time().profile())
        && !TimeProfile.POINT_EVENT_TIME_MS_V1.accepts(event)) {
      issues.add(at("STAGE_POINT_EVENT_TIME_CONTRACT_UNSUPPORTED", edge));
      return null;
    }
    if (NodeRequirements.Time.STAGE_EXCHANGE_EVENT_TIME_MS_V1.equals(to.time().profile())
        && !TimeProfile.STAGE_EXCHANGE_EVENT_TIME_MS_V1.accepts(event)) {
      issues.add(at("STAGE_EXCHANGE_TIME_CONTRACT_UNSUPPORTED",edge));
      return null;
    }
    if (NodeRequirements.Time.usesBoundedStageTime(to.time().profile())
        && !TimeProfile.require(to.time().profile()).accepts(event)) {
      issues.add(at("BOUNDED_STAGE_TIME_CONTRACT_UNSUPPORTED", edge));
      return null;
    }
    if (key != null && !canReadKey(event,key) && !SamplingPlan.groupsMembers(target, event)) {
      issues.add(at("PARTITION_KEY_UNAVAILABLE",edge));
      return null;
    }
    boolean sameOrder = from.orderingProfile().equals(to.orderingProfile());
    boolean forward = sameOrder && from.partition().equals(to.partition())
        && source.retainedPartitionOutputs().contains(edge.from().portId())
        && (key == null || key.equals(event.keySemantics()));
    boolean byKey = sameOrder && key != null;
    boolean rebalance = key == null && downstream.stateDescriptors().isEmpty()
        && to.orderingProfile().value().equals("unordered");
    if (forward && (inlineEligible || caps.admits(Mode.FORWARD,to.orderingProfile()))) return Mode.FORWARD;
    if (byKey && caps.admits(Mode.KEY_BY,to.orderingProfile())) return Mode.KEY_BY;
    if (rebalance && caps.admits(Mode.REBALANCE,to.orderingProfile())) return Mode.REBALANCE;
    issues.add(at(forward || byKey || rebalance ? "EXCHANGE_MODE_UNSUPPORTED" : "STAGE_ORDERING_UNPROVEN",edge));
    return null;
  }

  private static boolean canReadKey(EventContract event, EventContract.KeySemantics key) {
    if (event.keySemantics().equals(key)) return true;
    for (String path : key.fields()) {
      var field = event.fields().get(path);
      if (field == null || !field.required() || !Set.of(ValueType.Primitive.STRING,
          ValueType.Primitive.INT32,ValueType.Primitive.INT64).contains(field.type())) return false;
    }
    return true;
  }

  private static boolean canFuse(Edge edge, Map<String,NodeSpec> nodes, Map<String,NodeEvidence> evidence,
      Map<String,List<Edge>> inputs, Map<String,List<Edge>> outputs, Set<Endpoint> terminals) {
    String from = edge.from().nodeId(), to = edge.to().nodeId();
    return inline(nodes.get(from),evidence.get(from),inputs,outputs,terminals)
        && inline(nodes.get(to),evidence.get(to),inputs,outputs,terminals)
        && nodes.get(from).resolved().requirements().equals(nodes.get(to).resolved().requirements());
  }

  private static boolean inline(NodeSpec node, NodeEvidence evidence, Map<String,List<Edge>> inputs,
      Map<String,List<Edge>> outputs, Set<Endpoint> terminals) {
    var value = node.resolved();
    String id = value.nodeId().value();
    var profile = value.requirements().time().profile();
    long sideOutputs = (NodeRequirements.Time.STAGE_EXCHANGE_EVENT_TIME_MS_V1.equals(profile)
        || NodeRequirements.Time.usesBoundedStageTime(profile))
        ? terminals.stream().filter(terminal -> terminal.nodeId().equals(id)).count() : 0;
    return node.role() == Role.OPERATOR && evidence.fusionSafe() && !evidence.independentScaling()
        && value.stateDescriptors().isEmpty() && value.requirements().asyncMode() == NodeRequirements.AsyncMode.NONE
        && inputs.getOrDefault(id,List.of()).size() <= 1 && outputs.getOrDefault(id,List.of()).size() <= 1
        && value.outputContracts().size() == 1 + sideOutputs;
  }

  private static final class StageDraft {
    private final List<Identity> members = new ArrayList<>();
    private final List<PortMapping> inputPorts = new ArrayList<>();
    private final List<PortMapping> outputPorts = new ArrayList<>();
    private final List<EdgeSpec> internal = new ArrayList<>();
    private final Role role;
    private final NodeRequirements demands;
    private Identity id;

    private StageDraft(NodeSpec first) {
      this.role = first.role();
      this.demands = first.resolved().requirements();
    }

    private void identify() { id = PlanIdentity.identity("stage",List.of(members,role,demands.partition())); }

    private StageSpec finish() { return new StageSpec(id,members,role,demands,inputPorts,outputPorts,internal); }
  }

  private static PortRef portRef(Endpoint endpoint) {
    return new PortRef(new Identity(endpoint.nodeId()),new Identity(endpoint.portId()));
  }

  private static Result failed(Set<Issue> issues) { return new Result(null,List.copyOf(issues)); }

  private static Issue issue(String code,String node) { return new Issue(code,node,null,null); }

  private static Issue at(String code,Edge edge) {
    return new Issue(code,edge.to().nodeId(),edge.edgeId(),edge.to().portId());
  }
}
