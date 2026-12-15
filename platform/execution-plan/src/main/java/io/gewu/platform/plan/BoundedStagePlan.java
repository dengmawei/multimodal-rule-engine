package io.gewu.platform.plan;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.FixedCalendar;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract;
import io.gewu.platform.contracts.Manifest;
import io.gewu.platform.contracts.ManifestCapabilityRegistry;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.plan.ExecutionPlan.Mode;
import io.gewu.platform.plan.ExecutionPlan.NodeSpec;
import io.gewu.platform.plan.ExecutionPlan.Role;
import io.gewu.platform.plan.ExecutionPlan.StageSpec;
import io.gewu.platform.sdk.NodeRequirements;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.sdk.StateDescriptor;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static io.gewu.platform.contracts.ManifestCapabilityRegistry.GRID_ALIGNMENT_TIME_V1;
import static io.gewu.platform.contracts.ManifestCapabilityRegistry.INTERVAL_COVERAGE_TIME_V1;
import static io.gewu.platform.contracts.ManifestCapabilityRegistry.MODE_COVERAGE_TIME_V1;

/** 有界阶段交换的规划与冻结约束。部署还需验证执行端实际提供同一 profile。 */
public final class BoundedStagePlan {
  private static final String FINALIZE = "BOUNDED_FINALIZE_BEFORE_TERMINAL";
  private static final Set<String> COMMON = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", "EVENT_TIME_TIMER_V1",
      "WATERMARK_AWARE_V1", "NAMESPACED_VALUE_STATE_V1", FINALIZE);
  private static final Set<EventContract.ChangeMode> APPEND = Set.of(EventContract.ChangeMode.APPEND);
  private static final Set<EventContract.ChangeMode> APPEND_AND_UPSERT = Set.of(
      EventContract.ChangeMode.APPEND, EventContract.ChangeMode.UPSERT);

  public record Range(long startMillis, long endMillis) {
    public Range {
      if (startMillis >= endMillis) throw new IllegalArgumentException("BOUNDED_STAGE_ANALYSIS_RANGE_INVALID");
    }
  }

  private BoundedStagePlan() {}

  static boolean declaresProfile(NodeSpec node) {
    var resolved = node.resolved();
    var caps = resolved.requiredCapabilities();
    return NodeRequirements.Time.usesBoundedStageTime(resolved.requirements().time().profile())
        || caps.contains(GRID_ALIGNMENT_TIME_V1) || caps.contains(INTERVAL_COVERAGE_TIME_V1)
        || caps.contains(MODE_COVERAGE_TIME_V1);
  }

  public static boolean meetsPackageRequirements(Manifest manifest, Identity profile) {
    var required = ManifestCapabilityRegistry.deploymentRequirements(manifest);
    String capability = capability(profile);
    return ManifestCapabilityRegistry.stages().keySet().containsAll(manifest.requiredCapabilities())
        && required.contains(capability)
        && required.stream().allMatch(item -> permits(item, capability));
  }

  public static void verifyHost(ExecutionPlan plan, SamplePlanAdmission.Profile host) {
    verify(plan);
    for (var node : plan.nodes()) {
      var demands = node.resolved().requirements();
      if (!host.timeProfiles().contains(demands.time().profile()) || !host.orderingProfiles().contains(demands.orderingProfile())
          || !host.publicationProfiles().contains(demands.publicationProfile()) || !host.resourceClasses().contains(demands.resourceClass())) {
        throw new IllegalArgumentException("BOUNDED_STAGE_TIME_HOST_PROFILE_UNSUPPORTED");
      }
      if (node.role() == Role.SOURCE && !host.finiteSources().contains(node.connector())) {
        throw new IllegalArgumentException("SAMPLE_SOURCE_NOT_ADMITTED");
      }
      if (node.role() == Role.SINK && !host.captureSinks().contains(node.connector())) {
        throw new IllegalArgumentException("SAMPLE_CAPTURE_NOT_ADMITTED");
      }
    }
  }

  public static void verify(ExecutionPlan plan) {
    var stages = plan.stages();
    if (stages.size() < 4 || plan.exchanges().size() != stages.size() - 1) {
      throw new IllegalArgumentException("BOUNDED_STAGE_TIME_ROUTE_UNSUPPORTED");
    }
    var profile = stages.get(0).demands().time().profile();
    String required = capability(profile);
    var time = TimeProfile.require(profile);
    boolean grid = time == TimeProfile.GRID_ALIGNMENT_EVENT_TIME_MS_V1;

    var nodes = new HashMap<Identity, NodeSpec>();
    var resources = new HashSet<ResourceSnapshot>();
    for (var node : plan.nodes()) {
      verifyNode(node, profile, required, grid);
      if (nodes.put(node.resolved().nodeId(), node) != null) {
        throw new IllegalArgumentException("BOUNDED_STAGE_TIME_ROUTE_UNSUPPORTED");
      }
      resources.addAll(node.resourceSnapshots().values());
    }
    if (resources.size() != 1) throw new IllegalArgumentException("BOUNDED_STAGE_FIXED_RESOURCE_REQUIRED");
    var fixed = resources.iterator().next();
    range(plan);

    var incoming = new HashMap<Identity, ExecutionPlan.ExchangeSpec>();
    for (var exchange : plan.exchanges()) {
      if (incoming.put(exchange.toStage(), exchange) != null) {
        throw new IllegalArgumentException("BOUNDED_STAGE_TIME_ROUTE_UNSUPPORTED");
      }
    }
    int stateStages = 0;
    int repartitions = 0;
    int coverageExchanges = 0;
    for (int index = 0; index < stages.size(); index++) {
      var stage = stages.get(index);
      var role = index == 0 ? Role.SOURCE : index == stages.size() - 1 ? Role.SINK : Role.OPERATOR;
      boolean state = stage.nodeIds().stream().map(nodes::get).anyMatch(node ->
          node != null && !node.resolved().stateDescriptors().isEmpty());
      if (stage.nodeIds().isEmpty() || stage.role() != role
          || ((state || role != Role.OPERATOR) && stage.nodeIds().size() != 1)) {
        throw new IllegalArgumentException("BOUNDED_STAGE_TIME_ROUTE_UNSUPPORTED");
      }
      if (state) {
        stateStages++;
        if (grid && !nodes.get(stage.nodeIds().get(0)).resourceSnapshots().containsValue(fixed)) {
          throw new IllegalArgumentException("BOUNDED_STAGE_FIXED_RESOURCE_REQUIRED");
        }
      }
      for (var edge : stage.internalEdges()) {
        if (!accepts(time, edge, nodes) || coverage(edge.contract())) {
          throw new IllegalArgumentException("BOUNDED_STAGE_TIME_CONTRACT_UNSUPPORTED");
        }
      }
      if (index == 0) continue;

      var previous = stages.get(index - 1);
      var exchange = incoming.get(stage.stageId());
      if (exchange == null || !previous.stageId().equals(exchange.fromStage())
          || !previous.nodeIds().get(previous.nodeIds().size() - 1).equals(exchange.edge().from().nodeId())
          || !stage.nodeIds().get(0).equals(exchange.edge().to().nodeId())
          || !accepts(time, exchange.edge(), nodes)
          || !Objects.equals(stage.demands().partition().keySemantics(), exchange.edge().contract().keySemantics())
          || exchange.mode() == Mode.REBALANCE) {
        throw new IllegalArgumentException("BOUNDED_STAGE_TIME_CONTRACT_UNSUPPORTED");
      }
      if (exchange.mode() == Mode.KEY_BY) {
        verifyRepartition(grid, nodes, previous, stage, exchange);
        repartitions++;
      }
      if (coverage(exchange.edge().contract())) {
        if (previous.role() != Role.OPERATOR || role != Role.OPERATOR || exchange.mode() != Mode.FORWARD) {
          throw new IllegalArgumentException("BOUNDED_STAGE_COVERAGE_ROUTE_UNSUPPORTED");
        }
        var consumer = nodes.get(exchange.edge().to().nodeId());
        if (consumer == null || !consumer.resourceSnapshots().containsValue(fixed)) {
          throw new IllegalArgumentException("BOUNDED_STAGE_FIXED_RESOURCE_REQUIRED");
        }
        coverageExchanges++;
      }
    }
    if (stateStages < 2 || repartitions != (grid ? 1 : 0) || (!grid && coverageExchanges != 1)) {
      throw new IllegalArgumentException("BOUNDED_STAGE_TIME_ROUTE_UNSUPPORTED");
    }
    for (var terminal : plan.terminals()) {
      var node = nodes.get(terminal.output().nodeId());
      var contract = node == null ? null : node.resolved().outputContracts().get(terminal.output().portId().value());
      if (contract == null || !time.accepts(contract) || coverage(contract)) {
        throw new IllegalArgumentException("BOUNDED_STAGE_TIME_TERMINAL_UNSUPPORTED");
      }
    }
  }

  /** 固定资源节点共享业务边界。接入用同一范围验证有界运行声明。 */
  public static Range range(ExecutionPlan plan) {
    boolean grid = NodeRequirements.Time.GRID_ALIGNMENT_EVENT_TIME_MS_V1.equals(
        plan.stages().get(0).demands().time().profile());
    Range range = null;
    List<?> signature = null;
    for (var node : plan.nodes()) {
      if (node.resourceSnapshots().isEmpty()) continue;
      var config = node.resolved().canonicalConfig().value().values();
      var configured = grid ? new Range(number(config, "startMillis"), number(config, "endMillis"))
          : new Range(number(config, "analysisStartMillis"), number(config, "analysisEndMillis"));
      var resource = text(config, grid ? "relationId" : "calendarId");
      if (!node.resourceSnapshots().containsKey(resource)) {
        throw new IllegalArgumentException("BOUNDED_STAGE_FIXED_RESOURCE_MISMATCH");
      }
      List<?> current = grid ? List.of(configured, resource, text(config, "gridId"), number(config, "originMillis"),
          number(config, "stepMillis")) : List.of(configured, resource, text(config, "coverageDomain"));
      if (signature != null && !signature.equals(current)) {
        throw new IllegalArgumentException(grid ? "GRID_STAGE_CONFIGURATION_MISMATCH" : "INTERVAL_STAGE_CONFIGURATION_MISMATCH");
      }
      signature = current;
      range = configured;
    }
    if (range == null) throw new IllegalArgumentException("BOUNDED_STAGE_ANALYSIS_RANGE_REQUIRED");
    return range;
  }

  private static long number(Map<String, PublicValue> config, String field) {
    var value = config.get(field);
    if (value instanceof PublicValue.Int32Value integer) return integer.value();
    if (value instanceof PublicValue.Int64Value integer) return integer.value();
    if (value instanceof PublicValue.DecimalValue decimal) {
      try {
        return decimal.value().longValueExact();
      } catch (ArithmeticException outOfRange) {
        throw new IllegalArgumentException("BOUNDED_STAGE_ANALYSIS_VALUE_INVALID", outOfRange);
      }
    }
    throw new IllegalArgumentException("BOUNDED_STAGE_ANALYSIS_VALUE_INVALID");
  }

  private static Identity text(Map<String, PublicValue> config, String field) {
    if (config.get(field) instanceof PublicValue.TextValue text) return new Identity(text.value());
    throw new IllegalArgumentException("BOUNDED_STAGE_ANALYSIS_VALUE_INVALID");
  }

  private static boolean accepts(TimeProfile time, ExecutionPlan.EdgeSpec edge, Map<Identity, NodeSpec> nodes) {
    var to = nodes.get(edge.to().nodeId());
    boolean complete = edge.contract().changeSemantics().modes().contains(EventContract.ChangeMode.UPSERT);
    return to != null && time.accepts(edge.contract())
        && to.resolved().requirements().time().completeChangesRequired() == complete;
  }

  private static boolean coverage(EventContract contract) {
    return IntervalCoverageContract.matches(contract) || IntervalCoverageContract.matchesMode(contract);
  }

  private static void verifyRepartition(boolean grid, Map<Identity, NodeSpec> nodes, StageSpec from, StageSpec to,
      ExecutionPlan.ExchangeSpec exchange) {
    var sender = nodes.get(exchange.edge().from().nodeId());
    var receiver = nodes.get(exchange.edge().to().nodeId());
    var fromKeys = from.demands().partition().keySemantics();
    var toKeys = to.demands().partition().keySemantics();
    if (!grid || fromKeys == null || !"device".equals(fromKeys.kind()) || toKeys == null
        || !"group".equals(toKeys.kind()) || sender == null || receiver == null
        || sender.resourceSnapshots().isEmpty() || !sender.resourceSnapshots().equals(receiver.resourceSnapshots())) {
      throw new IllegalArgumentException("BOUNDED_STAGE_FIXED_ROUTE_REQUIRED");
    }
  }

  private static void verifyNode(NodeSpec node, Identity profile, String required, boolean grid) {
    var resolved = node.resolved();
    var demands = resolved.requirements();
    var time = demands.time();
    var keys = demands.partition().keySemantics();
    var caps = resolved.requiredCapabilities();
    if (!profile.equals(time.profile()) || (grid && time.completeChangesRequired()) || keys == null
        || !("device".equals(keys.kind()) || grid && "group".equals(keys.kind()))
        || !keys.fields().equals(List.of("entityKey")) || !keys.encoding().value().equals(keys.kind() + "-key")
        || !demands.partition().keyDomain().value().equals(keys.kind() + "s")
        || !"ordered".equals(demands.orderingProfile().value()) || demands.asyncMode() != NodeRequirements.AsyncMode.NONE
        || !(grid ? APPEND : APPEND_AND_UPSERT).containsAll(demands.outputChanges()) || !caps.contains(required)
        || caps.stream().anyMatch(item -> !permits(item, required))
        || time.boundedEndRequired() != caps.contains(FINALIZE)
        || (time.boundedEndRequired() && (node.role() != Role.OPERATOR || !caps.contains("WATERMARK_AWARE_V1")))
        || (node.role() != Role.OPERATOR && !resolved.stateDescriptors().isEmpty())
        || resolved.stateDescriptors().size() > 16 || resolved.stateDescriptors().stream().anyMatch(state ->
              !resolved.nodeId().equals(state.nodeId()) || !keys.equals(state.keySemantics())
                  || !caps.contains("KEYED_STATE_V1") || state.kind() != StateDescriptor.Kind.VALUE
                  || !SampleState.CODEC_ID.equals(state.codecId()) || !"1".equals(state.stateFormatVersion().value())
                  || state.cleanupPolicy().expiry() != StateDescriptor.Expiry.NONE
                  || (state.namespaceSchema() != null && !caps.contains("NAMESPACED_VALUE_STATE_V1")))) {
      throw new IllegalArgumentException("BOUNDED_STAGE_TIME_NODE_PROFILE_UNSUPPORTED");
    }
    if (!resolved.fixedDependencies().keySet().equals(node.resourceSnapshots().keySet())) {
      throw new IllegalArgumentException("BOUNDED_STAGE_FIXED_RESOURCE_REQUIRED");
    }
    node.resourceSnapshots().forEach((id, snapshot) -> {
      if (!id.equals(snapshot.resourceId()) || !snapshot.contentDigest().equals(resolved.fixedDependencies().get(id))) {
        throw new IllegalArgumentException("BOUNDED_STAGE_FIXED_RESOURCE_INVALID");
      }
      if (grid) FixedStageRelation.members(snapshot);
      else requireCalendar(snapshot);
    });
  }

  public static FixedCalendar requireCalendar(ResourceSnapshot snapshot) {
    if (snapshot.kind() != ResourceSnapshot.Kind.CALENDAR || !snapshot.permittedActions().equals(Set.of("read"))) {
      throw new IllegalArgumentException("BOUNDED_STAGE_FIXED_CALENDAR_INVALID");
    }
    var calendar = FixedCalendar.read(snapshot.description());
    if (!calendar.contentDigest().equals(snapshot.contentDigest())) {
      throw new IllegalArgumentException("BOUNDED_STAGE_FIXED_CALENDAR_INVALID");
    }
    return calendar;
  }

  private static boolean permits(String item, String capability) {
    return capability.equals(item) || COMMON.contains(item)
        || ((INTERVAL_COVERAGE_TIME_V1.equals(capability) || MODE_COVERAGE_TIME_V1.equals(capability))
            && "BUSINESS_COVERAGE_V1".equals(item));
  }

  private static String capability(Identity profile) {
    if (NodeRequirements.Time.GRID_ALIGNMENT_EVENT_TIME_MS_V1.equals(profile)) return GRID_ALIGNMENT_TIME_V1;
    if (NodeRequirements.Time.INTERVAL_COVERAGE_EVENT_TIME_MS_V1.equals(profile)) return INTERVAL_COVERAGE_TIME_V1;
    if (NodeRequirements.Time.MODE_COVERAGE_EVENT_TIME_MS_V1.equals(profile)) return MODE_COVERAGE_TIME_V1;
    throw new IllegalArgumentException("BOUNDED_STAGE_TIME_PROFILE_UNSUPPORTED");
  }
}
