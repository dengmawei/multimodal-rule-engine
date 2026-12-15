package io.gewu.platform.plan;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.Manifest;
import io.gewu.platform.contracts.ManifestCapabilityRegistry;
import io.gewu.platform.contracts.PortContract;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.NodeRequirements;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.sdk.StateDescriptor;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.List;

import static io.gewu.platform.contracts.ManifestCapabilityRegistry.CONTINUOUS_POINT_INPUT_V1;
import static io.gewu.platform.contracts.ManifestCapabilityRegistry.STAGE_EXCHANGE_TIME_V1;

/** 受控样本链路的能力边界。规划通过后仍独立核对可运行的连接器和节点能力。 */
public final class SamplePlanAdmission {
  private static final Set<String> ADMITTED_CAPABILITIES=Set.of("PORT_DISCOVERY_V1");
  private static final Set<String> TIME_CAPABILITIES = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1",
      "EVENT_TIME_TIMER_V1", "WATERMARK_AWARE_V1", "NAMESPACED_VALUE_STATE_V1", "BOUNDED_FINALIZE_BEFORE_TERMINAL",
      CONTINUOUS_POINT_INPUT_V1);
  private static final Set<String> STAGE_EXCHANGE_CAPABILITIES = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1",
      "EVENT_TIME_TIMER_V1", "WATERMARK_AWARE_V1", "NAMESPACED_VALUE_STATE_V1", STAGE_EXCHANGE_TIME_V1);
  private static final NodeRequirements.Partition DEVICES = partition("devices", "device");
  private static final NodeRequirements.Partition GROUPS = partition("groups", "group");
  private static final Set<EventContract.ChangeMode> APPEND = Set.of(EventContract.ChangeMode.APPEND);

  private SamplePlanAdmission() {}

  public record Profile(Set<Connector> finiteSources,Set<Connector> captureSinks,Set<Identity> timeProfiles,
      Set<Identity> orderingProfiles,Set<Identity> publicationProfiles,Set<Identity> resourceClasses) {
    public Profile {
      finiteSources=Set.copyOf(finiteSources);
      captureSinks=Set.copyOf(captureSinks);
      timeProfiles=Set.copyOf(timeProfiles);
      orderingProfiles=Set.copyOf(orderingProfiles);
      publicationProfiles=Set.copyOf(publicationProfiles);
      resourceClasses=Set.copyOf(resourceClasses);
    }
  }

  public static boolean meetsPackageRequirements(Manifest manifest) {
    return ManifestCapabilityRegistry.stages().keySet().containsAll(manifest.requiredCapabilities())
        && ADMITTED_CAPABILITIES.containsAll(ManifestCapabilityRegistry.deploymentRequirements(manifest));
  }

  public static boolean meetsTimePackageRequirements(Manifest manifest) {
    return ManifestCapabilityRegistry.stages().keySet().containsAll(manifest.requiredCapabilities())
        && TIME_CAPABILITIES.containsAll(ManifestCapabilityRegistry.deploymentRequirements(manifest));
  }

  public static boolean meetsStageExchangePackageRequirements(Manifest manifest) {
    return ManifestCapabilityRegistry.stages().keySet().containsAll(manifest.requiredCapabilities())
        && STAGE_EXCHANGE_CAPABILITIES.containsAll(ManifestCapabilityRegistry.deploymentRequirements(manifest))
        && manifest.requiredCapabilities().contains(STAGE_EXCHANGE_TIME_V1);
  }

  public static boolean usesPointTime(ExecutionPlan plan) {
    return plan.nodes().stream().anyMatch(node -> NodeRequirements.Time.POINT_EVENT_TIME_MS_V1
        .equals(node.resolved().requirements().time().profile()));
  }

  public static boolean usesStageExchangeTime(ExecutionPlan plan) {
    return plan.nodes().stream().anyMatch(node -> NodeRequirements.Time.STAGE_EXCHANGE_EVENT_TIME_MS_V1
        .equals(node.resolved().requirements().time().profile())
        || node.resolved().requiredCapabilities().contains(STAGE_EXCHANGE_TIME_V1));
  }

  public static boolean usesBoundedStageTime(ExecutionPlan plan) {
    return plan.nodes().stream().anyMatch(BoundedStagePlan::declaresProfile);
  }

  public static boolean usesStagedTime(ExecutionPlan plan) {
    return usesStageExchangeTime(plan) || usesBoundedStageTime(plan);
  }

  /** 从节点的冻结能力识别持续运行，历史上不要求 H 的计划仍沿用原责任边界。 */
  public static boolean usesContinuousTime(ExecutionPlan plan) {
    return plan.nodes().stream().anyMatch(node -> node.resolved().requiredCapabilities().contains(CONTINUOUS_POINT_INPUT_V1));
  }

  static void verifyContinuousTimeRequirements(ExecutionPlan plan) {
    if (!usesContinuousTime(plan)) return;
    for (var node : plan.nodes()) {
      var resolved = node.resolved();
      var time = resolved.requirements().time();
      if (!NodeRequirements.Time.POINT_EVENT_TIME_MS_V1.equals(time.profile()) || time.boundedEndRequired()
          || (resolved.requiredCapabilities().contains(CONTINUOUS_POINT_INPUT_V1) && node.role() != Role.OPERATOR)) {
        throw new IllegalArgumentException("CONTINUOUS_POINT_INPUT_PROFILE_UNSUPPORTED");
      }
    }
  }

  /** 仅在实际具备时间 Runner 的宿主启用。旧样本入口及其已有计划格式原样保留。 */
  public static SampleRound.Route verifyTime(ExecutionPlan plan, Profile profile) {
    if (usesStagedTime(plan)) throw new IllegalArgumentException("SAMPLE_STAGE_EXCHANGE_RUNTIME_UNAVAILABLE");
    verifyContinuousTimeRequirements(plan);
    var route = SampleRound.Route.from(plan);
    if (!route.keyed()) throw new IllegalArgumentException("TIME_SAMPLE_KEYED_OPERATOR_REQUIRED");
    var time = TimeProfile.POINT_EVENT_TIME_MS_V1;
    if (!time.accepts(route.input().edge().contract()) || !time.accepts(route.output().edge().contract())) {
      throw new IllegalArgumentException("TIME_SAMPLE_POINT_CONTRACT_REQUIRED");
    }
    for (var node : plan.nodes()) {
      var resolved = node.resolved();
      var requirements = resolved.requirements();
      if (!NodeRequirements.Time.POINT_EVENT_TIME_MS_V1.equals(requirements.time().profile())
          || requirements.time().domain() != EventContract.TimeDomain.EVENT_TIME
          || requirements.asyncMode() != NodeRequirements.AsyncMode.NONE
          || (requirements.time().boundedEndRequired() && (node.role() != Role.OPERATOR
              || !resolved.requiredCapabilities().contains("BOUNDED_FINALIZE_BEFORE_TERMINAL")))
          || !Set.of(EventContract.ChangeMode.APPEND).containsAll(requirements.outputChanges()) || !resolved.fixedDependencies().isEmpty()
          || !TIME_CAPABILITIES.containsAll(resolved.requiredCapabilities())
          || !profile.timeProfiles().contains(requirements.time().profile())
          || !profile.orderingProfiles().contains(requirements.orderingProfile())
          || !profile.publicationProfiles().contains(requirements.publicationProfile())
          || !profile.resourceClasses().contains(requirements.resourceClass())) {
        throw new IllegalArgumentException("TIME_SAMPLE_NODE_PROFILE_UNSUPPORTED");
      }
      switch (node.role()) {
        case SOURCE -> {
          if (!profile.finiteSources().contains(node.connector())) throw new IllegalArgumentException("SAMPLE_SOURCE_NOT_ADMITTED");
        }
        case SINK -> {
          if (!profile.captureSinks().contains(node.connector())) throw new IllegalArgumentException("SAMPLE_CAPTURE_NOT_ADMITTED");
        }
        case OPERATOR -> {
          var keys = requirements.partition().keySemantics();
          if (keys == null || !"device".equals(keys.kind()) || !List.of("entityKey").equals(keys.fields())
              || !new Identity("device-key").equals(keys.encoding()) || resolved.stateDescriptors().size() > 16
              || resolved.stateDescriptors().stream().anyMatch(state -> !resolved.nodeId().equals(state.nodeId())
                  || !keys.equals(state.keySemantics()) || state.kind() != io.gewu.platform.sdk.StateDescriptor.Kind.VALUE
                  || !SampleState.CODEC_ID.equals(state.codecId())
                  || state.cleanupPolicy().expiry() != io.gewu.platform.sdk.StateDescriptor.Expiry.NONE)) {
            throw new IllegalArgumentException("TIME_SAMPLE_STATE_PROFILE_UNSUPPORTED");
          }
        }
      }
    }
    return route;
  }

  /** 只有具备阶段时间交换运行能力的调用方才能进入此准入。 */
  public static void verifyStageExchangeTime(ExecutionPlan plan, Profile profile) {
    verifyStageExchangeContract(plan);
    for (var node : plan.nodes()) {
      var demands = node.resolved().requirements();
      if (!profile.timeProfiles().contains(demands.time().profile())
          || !profile.orderingProfiles().contains(demands.orderingProfile())
          || !profile.publicationProfiles().contains(demands.publicationProfile())
          || !profile.resourceClasses().contains(demands.resourceClass())) {
        throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_HOST_PROFILE_UNSUPPORTED");
      }
      if (node.role() == Role.SOURCE && !profile.finiteSources().contains(node.connector())) {
        throw new IllegalArgumentException("SAMPLE_SOURCE_NOT_ADMITTED");
      }
      if (node.role() == Role.SINK && !profile.captureSinks().contains(node.connector())) {
        throw new IllegalArgumentException("SAMPLE_CAPTURE_NOT_ADMITTED");
      }
    }
  }

  /** 规划、冻结和读取使用同一拓扑及契约边界。阶段顺序保留每次交换及状态的独立责任。 */
  public static void verifyStageExchangeContract(ExecutionPlan plan) {
    var stages = plan.stages();
    if (stages.size() < 5 || stages.get(0).role() != Role.SOURCE || stages.get(stages.size() - 1).role() != Role.SINK
        || plan.exchanges().size() != stages.size() - 1) {
      throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_ROUTE_UNSUPPORTED");
    }

    var nodes = new HashMap<Identity, NodeSpec>();
    var fixed = new HashSet<ResourceSnapshot>();
    int stateful = 0;
    for (var node : plan.nodes()) {
      verifyStageExchangeNode(node);
      if (nodes.put(node.resolved().nodeId(), node) != null)
        throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_ROUTE_UNSUPPORTED");
      if (!node.resolved().stateDescriptors().isEmpty()) stateful++;
      fixed.addAll(node.resourceSnapshots().values());
    }
    if (stateful < 2) throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_STATE_STAGES_REQUIRED");
    if (fixed.size() != 1) throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_FIXED_ROUTE_REQUIRED");

    var incoming = new HashMap<Identity, ExchangeSpec>();
    for (var exchange : plan.exchanges()) {
      if (incoming.put(exchange.toStage(), exchange) != null) {
        throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_ROUTE_UNSUPPORTED");
      }
    }
    var terminals = new HashMap<Identity, TerminalSpec>();
    for (var terminal : plan.terminals()) {
      var node = nodes.get(terminal.output().nodeId());
      var contract = node == null ? null : node.resolved().outputContracts().get(terminal.output().portId().value());
      if (node == null || node.role() == Role.SINK || terminal.mode() != TerminalMode.DISCARD_AUDITED
          || contract == null || !TimeProfile.STAGE_EXCHANGE_EVENT_TIME_MS_V1.accepts(contract)
          || !APPEND.equals(contract.changeSemantics().modes())
          || terminals.put(node.resolved().nodeId(), terminal) != null) {
        throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_TERMINAL_UNSUPPORTED");
      }
    }

    int repartitions = 0;
    var assigned = new HashSet<Identity>();
    for (int index = 0; index < stages.size(); index++) {
      var stage = stages.get(index);
      var role = index == 0 ? Role.SOURCE : index == stages.size() - 1 ? Role.SINK : Role.OPERATOR;
      var members = stage.nodeIds();
      if (members.isEmpty() || stage.role() != role || (role != Role.OPERATOR && members.size() != 1)
          || stage.internalEdges().size() != members.size() - 1) {
        throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_ROUTE_UNSUPPORTED");
      }
      var boundaryOut = new HashSet<Identity>();
      for (var member : members) {
        var node = nodes.get(member);
        if (node == null || !assigned.add(member) || node.role() != role
            || !node.resolved().requirements().equals(stage.demands())
            || (members.size() > 1 && !node.resolved().stateDescriptors().isEmpty())) {
          throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_ROUTE_UNSUPPORTED");
        }
        var terminal = terminals.get(member);
        long inputCount = node.resolved().portShape().ports().stream()
            .filter(port -> port.direction() == PortContract.Direction.INPUT).count();
        int outputCount = (role == Role.SINK ? 0 : 1) + (terminal == null ? 0 : 1);
        if (inputCount != (role == Role.SOURCE ? 0 : 1)
            || node.resolved().outputContracts().size() != outputCount) {
          throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_ROUTE_UNSUPPORTED");
        }
        if (terminal != null && !boundaryOut.add(terminal.output().portId())) {
          throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_TERMINAL_UNSUPPORTED");
        }
      }
      var outbound = index < stages.size() - 1 ? incoming.get(stages.get(index + 1).stageId()) : null;
      if (outbound != null && !boundaryOut.add(outbound.edge().from().portId())) {
        throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_TERMINAL_UNSUPPORTED");
      }
      for (var edge : stage.internalEdges()) {
        verifyStageExchangeEdge(edge, nodes, stage.demands().partition());
      }
      if (index > 0) {
        var previous = stages.get(index - 1);
        var exchange = incoming.get(stage.stageId());
        if (exchange == null || !previous.stageId().equals(exchange.fromStage())
            || !previous.nodeIds().get(previous.nodeIds().size() - 1).equals(exchange.edge().from().nodeId())
            || !members.get(0).equals(exchange.edge().to().nodeId())
            || !stage.demands().partition().equals(exchange.targetPartition())
            || !stage.demands().orderingProfile().equals(exchange.orderingProfile())
            || exchange.mode() == Mode.REBALANCE) {
          throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_ROUTE_UNSUPPORTED");
        }
        verifyStageExchangeEdge(exchange.edge(), nodes, exchange.targetPartition());
        if (exchange.mode() == Mode.KEY_BY) {
          var router = nodes.get(exchange.edge().from().nodeId());
          var receiver = nodes.get(exchange.edge().to().nodeId());
          var groupField = exchange.edge().contract().fields().get("groupId");
          if (!DEVICES.equals(previous.demands().partition()) || !GROUPS.equals(exchange.targetPartition())
              || !APPEND.equals(exchange.edge().contract().changeSemantics().modes())
              || groupField == null || !groupField.required() || groupField.type() != ValueType.Primitive.STRING
              || router.resourceSnapshots().size() != 1 || !router.resourceSnapshots().equals(receiver.resourceSnapshots())) {
            throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_FIXED_ROUTE_REQUIRED");
          }
          repartitions++;
        } else if (!previous.demands().partition().equals(exchange.targetPartition())) {
          throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_ROUTE_UNSUPPORTED");
        }
      }
    }
    if (repartitions != 1 || assigned.size() != nodes.size()) {
      throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_FIXED_ROUTE_REQUIRED");
    }
  }

  private static void verifyStageExchangeNode(NodeSpec node) {
    var resolved = node.resolved();
    var demands = resolved.requirements();
    var time = demands.time();
    var partition = demands.partition();
    var capabilities = resolved.requiredCapabilities();
    if (!NodeRequirements.Time.STAGE_EXCHANGE_EVENT_TIME_MS_V1.equals(time.profile())
        || time.domain() != EventContract.TimeDomain.EVENT_TIME || time.boundedEndRequired()
        || demands.asyncMode() != NodeRequirements.AsyncMode.NONE || !"ordered".equals(demands.orderingProfile().value())
        || !Set.of(DEVICES, GROUPS).contains(partition)
        || !capabilities.contains(STAGE_EXCHANGE_TIME_V1) || !STAGE_EXCHANGE_CAPABILITIES.containsAll(capabilities)
        || !Set.of(EventContract.ChangeMode.APPEND, EventContract.ChangeMode.UPSERT).containsAll(demands.outputChanges())
        || (node.role() == Role.SOURCE && (!DEVICES.equals(partition) || time.completeChangesRequired()))
        || (node.role() == Role.SINK && (!GROUPS.equals(partition) || time.completeChangesRequired()))
        || (node.role() != Role.OPERATOR && (!node.resourceSnapshots().isEmpty()
            || !resolved.stateDescriptors().isEmpty()))) {
      throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_NODE_PROFILE_UNSUPPORTED");
    }
    if (!resolved.fixedDependencies().keySet().equals(node.resourceSnapshots().keySet())) {
      throw new IllegalArgumentException("STAGE_EXCHANGE_FIXED_RELATION_REQUIRED");
    }
    node.resourceSnapshots().forEach((id, snapshot) -> {
      if (!id.equals(snapshot.resourceId()) || !resolved.fixedDependencies().get(id).equals(snapshot.contentDigest())) {
        throw new IllegalArgumentException("STAGE_EXCHANGE_FIXED_RELATION_INVALID");
      }
      FixedStageRelation.members(snapshot);
    });

    if (resolved.stateDescriptors().size() > 16 || resolved.stateDescriptors().stream().anyMatch(state ->
        !GROUPS.equals(partition) || !capabilities.contains("KEYED_STATE_V1")
            || state.kind() != StateDescriptor.Kind.VALUE || !SampleState.CODEC_ID.equals(state.codecId())
            || !"1".equals(state.stateFormatVersion().value())
            || state.cleanupPolicy().expiry() != StateDescriptor.Expiry.NONE
            || (state.namespaceSchema() != null && !capabilities.contains("NAMESPACED_VALUE_STATE_V1")))) {
      throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_STATE_PROFILE_UNSUPPORTED");
    }
  }

  private static void verifyStageExchangeEdge(EdgeSpec edge, Map<Identity, NodeSpec> nodes,
      NodeRequirements.Partition partition) {
    var from = nodes.get(edge.from().nodeId());
    var to = nodes.get(edge.to().nodeId());
    var contract = edge.contract();
    boolean complete = contract.changeSemantics().modes().equals(Set.of(EventContract.ChangeMode.UPSERT));
    if (from == null || to == null || !TimeProfile.STAGE_EXCHANGE_EVENT_TIME_MS_V1.accepts(contract)
        || !partition.keySemantics().equals(contract.keySemantics())
        || !contract.equals(from.resolved().outputContracts().get(edge.from().portId().value()))
        || to.resolved().requirements().time().completeChangesRequired() != complete
        || ((from.role() == Role.SOURCE || to.role() == Role.SINK) && complete)) {
      throw new IllegalArgumentException("STAGE_EXCHANGE_TIME_CONTRACT_UNSUPPORTED");
    }
  }

  private static NodeRequirements.Partition partition(String domain, String kind) {
    return new NodeRequirements.Partition(new Identity(domain),
        new EventContract.KeySemantics(kind, List.of("entityKey"), new Identity(kind + "-key")));
  }

  public static void verify(ExecutionPlan plan,Profile profile) {
    if (usesStagedTime(plan)) throw new IllegalArgumentException("SAMPLE_STAGE_EXCHANGE_RUNTIME_UNAVAILABLE");
    if (!plan.terminals().isEmpty())
      throw new IllegalArgumentException("SAMPLE_ROUTE_PROFILE_UNSUPPORTED");
    int sources=0, sinks=0;
    int keyedNodes=0;
    for (var node : plan.nodes()) {
      switch(node.role()) {
        case SOURCE -> {
          if (!profile.finiteSources().contains(node.connector())) throw new IllegalArgumentException("SAMPLE_SOURCE_NOT_ADMITTED");
          sources++;
        }
        case SINK -> {
          if (!profile.captureSinks().contains(node.connector())) throw new IllegalArgumentException("SAMPLE_CAPTURE_NOT_ADMITTED");
          sinks++;
        }
        case OPERATOR -> { /* 无外部连接器，仍须核对实际运行能力。 */ }
      }
      var resolved=node.resolved();
      var requirements=resolved.requirements();
      // 规划可以保存新时间协议，但旧样本执行器无法消费其独立时间轮次。
      if (NodeRequirements.Time.POINT_EVENT_TIME_MS_V1.equals(requirements.time().profile())) {
        throw new IllegalArgumentException("SAMPLE_TIME_RUNTIME_UNAVAILABLE");
      }

      var partition=requirements.partition();
      if (partition.keyDomain()!=null) {
        var keys=partition.keySemantics();
        if (node.role()!=Role.OPERATOR || !"device".equals(keys.kind()) || !List.of("entityKey").equals(keys.fields())
            || !new Identity("device-key").equals(keys.encoding()) || resolved.stateDescriptors().isEmpty()
            || resolved.stateDescriptors().size()>16) throw new IllegalArgumentException("SAMPLE_KEY_PROFILE_UNSUPPORTED");
        for (var state : resolved.stateDescriptors()) {
          if (!resolved.nodeId().equals(state.nodeId()) || !keys.equals(state.keySemantics()))
            throw new IllegalArgumentException("SAMPLE_STATE_KEY_PROFILE_MISMATCH");
          SampleState.requireDescriptor(state);
        }
        keyedNodes++;
      } else if (!resolved.stateDescriptors().isEmpty())
        throw new IllegalArgumentException("SAMPLE_STATE_KEY_REQUIRED");
      if (requirements.asyncMode()!=NodeRequirements.AsyncMode.NONE
          || requirements.time().domain()!=EventContract.TimeDomain.EVENT_TIME
          || requirements.time().boundedEndRequired()
          || !resolved.fixedDependencies().isEmpty()
          || !ADMITTED_CAPABILITIES.containsAll(resolved.requiredCapabilities())
          || !Set.of(EventContract.ChangeMode.APPEND).containsAll(requirements.outputChanges()))
        throw new IllegalArgumentException("SAMPLE_NODE_CAPABILITY_UNSUPPORTED");
      if (!profile.timeProfiles().contains(requirements.time().profile())
          || !profile.orderingProfiles().contains(requirements.orderingProfile())
          || !profile.publicationProfiles().contains(requirements.publicationProfile())
          || !profile.resourceClasses().contains(requirements.resourceClass()))
        throw new IllegalArgumentException("SAMPLE_NODE_PROFILE_UNSUPPORTED");
    }
    if (sources!=1 || sinks!=1) throw new IllegalArgumentException("SAMPLE_ONE_SOURCE_AND_CAPTURE_REQUIRED");
    long keyExchanges=plan.exchanges().stream().filter(exchange -> exchange.mode()==Mode.KEY_BY).count();
    long rebalance=plan.exchanges().stream().filter(exchange -> exchange.mode()==Mode.REBALANCE).count();
    if (keyedNodes>0 || keyExchanges>0 || rebalance>0) {
      var route=SampleRound.Route.from(plan);
      if (keyedNodes!=1 || keyExchanges!=1 || rebalance!=1 || !route.keyed())
        throw new IllegalArgumentException("SAMPLE_KEY_ROUTE_UNSUPPORTED");
    }
  }
}
