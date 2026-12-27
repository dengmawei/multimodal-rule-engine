package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.ExecutionPlan.*;
import java.util.*;

/** 机组持续告警的受信入口。只支持同一机组、完整判断流和严格事件时间，末级不发放外部写权。 */
public final class AlarmPlan {
  private AlarmPlan() {}

  public static final Identity RULE = new Identity("managed-group-alarm-v1");
  public static final List<String> IDS = List.of("source", "condition", "sustained-alarm", "mapping", "count");
  public static final List<String> TYPES = List.of("gewu.industrial.group-temperature-snapshot",
      "condition.evaluate", "alarm.sustained", "statistics.alarm-event-mapping", "statistics.event-count");

  public static boolean uses(ExecutionPlan plan) { return RULE.equals(plan.rules()); }

  public static ExecutionPlan alarm(PackageDigest graphFingerprint, List<NodeSpec> nodes) {
    if (nodes.size() != IDS.size()) throw new IllegalArgumentException("ALARM_CHAIN_REQUIRED");
    var stages = new ArrayList<StageSpec>();
    var exchanges = new ArrayList<ExchangeSpec>();
    var in = new Identity("in");
    var out = new Identity("out");
    for (int i = 0; i < IDS.size(); i++) {
      var spec = nodes.get(i);
      var node = spec.resolved();
      var id = node.nodeId();
      if (!id.value().equals(IDS.get(i)) || !node.operatorType().equals(TYPES.get(i))
          || spec.role() != (i == 0 ? Role.SOURCE : Role.OPERATOR) || (i == 0) != (spec.connector() != null)
          || !spec.resourceSnapshots().isEmpty()
          || !new Identity("groups").equals(node.requirements().partition().keyDomain())
          || i >= 2 && !new TextValue("STRICT").equals(node.canonicalConfig().value().values().get("policy")))
        throw new IllegalArgumentException("ALARM_CHAIN_REQUIRED");

      var inputs = new ArrayList<PortMapping>();
      var outputs = new ArrayList<PortMapping>();
      if (i > 0) {
        var previous = nodes.get(i - 1).resolved();
        var edgeId = new Identity(id.value() + ".in");
        var from = new PortRef(previous.nodeId(), out);
        var to = new PortRef(id, in);
        var edge = new EdgeSpec(edgeId, from, to, previous.outputContracts().get(out.value()));
        inputs.add(new PortMapping(in, to, edgeId));
        exchanges.add(new ExchangeSpec(edgeId, edge, previous.nodeId(), id, out, in,
            Mode.FORWARD, node.requirements().partition(), node.requirements().orderingProfile()));
      }
      if (i + 1 < IDS.size())
        outputs.add(new PortMapping(out, new PortRef(id, out), new Identity(IDS.get(i + 1) + ".in")));
      stages.add(new StageSpec(id, List.of(id), spec.role(), node.requirements(), inputs, outputs, List.of()));
    }

    var alarm = nodes.get(2).resolved().canonicalConfig().value().values();
    var mapping = nodes.get(3).resolved().canonicalConfig().value().values();
    if (!new TextValue("sustained-alarm").equals(mapping.get("sourceNodeId")))
      throw new IllegalArgumentException("ALARM_SOURCE_MISMATCH");
    for (var name : List.of("definitionId", "definitionVersion", "ruleVersion"))
      if (alarm.get(name) == null || !alarm.get(name).equals(mapping.get(name)))
        throw new IllegalArgumentException("ALARM_DEFINITION_MISMATCH");

    var terminal = new TerminalSpec(new PortRef(new Identity("count"), out), TerminalMode.DISCARD_AUDITED);
    var basis = PlanningFingerprint.of("alarm-inputs-v1", nodes.stream().map(spec ->
        List.of(spec.resolved(), spec.catalogGeneration(), spec.validationAttempt(),
            spec.resourceContextFingerprint())).toList());
    var source = nodes.get(0).connector();
    if (!source.profile().value().equals("group-temperature-snapshot"))
      throw new IllegalArgumentException("ALARM_SOURCE_MISMATCH");
    var fingerprint = PlanningFingerprint.of(RULE.value(),
        List.of(graphFingerprint, basis, source.profile(), source.descriptorDigest()));
    return new ExecutionPlan(RULE, graphFingerprint, basis, fingerprint, nodes, stages, exchanges, List.of(terminal));
  }

  public static void verify(ExecutionPlan plan) {
    if (!alarm(plan.graphFingerprint(), plan.nodes()).equals(plan))
      throw new IllegalArgumentException("ALARM_PLAN_MISMATCH");
  }
}
