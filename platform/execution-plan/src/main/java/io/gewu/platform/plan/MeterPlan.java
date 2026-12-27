package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.ExecutionPlan.*;
import java.util.*;

/** 同一表底差值原批分别进入班、日两个独立端口。禁止由班结果汇出日报或把截止授权传回来源。 */
public final class MeterPlan {
  private MeterPlan() {}

  public static final Identity RULE = new Identity("managed-meter-reports-v1");
  public static final List<String> IDS = List.of("source", "delta", "shift", "day");
  public static final List<String> TYPES = List.of("gewu.industrial.counter-source",
      "gewu.industrial.meter-delta", "gewu.industrial.interval-report", "gewu.industrial.interval-report");

  public static boolean uses(ExecutionPlan plan) { return RULE.equals(plan.rules()); }

  public static ExecutionPlan meter(PackageDigest graphFingerprint, List<NodeSpec> nodes) {
    if (nodes.size() != IDS.size()) throw new IllegalArgumentException("METER_CHAIN_REQUIRED");
    var stages = new ArrayList<StageSpec>();
    var exchanges = new ArrayList<ExchangeSpec>();
    var terminals = new ArrayList<TerminalSpec>();
    var in = new Identity("in");
    var out = new Identity("out");
    for (int i = 0; i < IDS.size(); i++) {
      var spec = nodes.get(i);
      var node = spec.resolved();
      var id = node.nodeId();
      if (!id.value().equals(IDS.get(i)) || !node.operatorType().equals(TYPES.get(i))
          || spec.role() != (i == 0 ? Role.SOURCE : Role.OPERATOR)
          || (i == 0) != (spec.connector() != null) || spec.resourceSnapshots().size() != Math.min(i, 2)
          || !new Identity("devices").equals(node.requirements().partition().keyDomain())
          || !IntervalCoverageContract.contract().keySemantics().equals(node.requirements().partition().keySemantics()))
        throw new IllegalArgumentException("METER_CHAIN_REQUIRED");
      if (i == 0) continue;

      var previous = nodes.get(i == 1 ? 0 : 1).resolved();
      var edgeId = new Identity(id.value() + ".in");
      var from = new PortRef(previous.nodeId(), out);
      var to = new PortRef(id, in);
      var edge = new EdgeSpec(edgeId, from, to, previous.outputContracts().get("out"));
      exchanges.add(new ExchangeSpec(edgeId, edge, previous.nodeId(), id, edgeId, in, Mode.FORWARD,
          node.requirements().partition(), node.requirements().orderingProfile()));
      if (i == 1) continue;

      var config = node.canonicalConfig().value().values();
      var counter = previous.canonicalConfig().value().values();
      if (!new TextValue("TIMELY").equals(config.get("policy"))
          || !new TextValue(i == 2 ? "SHIFT" : "NATURAL_DAY").equals(config.get("view"))
          || !spec.resourceSnapshots().equals(nodes.get(2).resourceSnapshots())
          || !spec.resourceSnapshots().entrySet().containsAll(nodes.get(1).resourceSnapshots().entrySet()))
        throw new IllegalArgumentException("METER_REPORT_MISMATCH");
      for (var field : List.of("spaceId", "scopeId", "scopeVersion", "unit", "field", "direction"))
        if (config.get(field) == null || !config.get(field).equals(counter.get(field)))
          throw new IllegalArgumentException("METER_SCOPE_MISMATCH");
      terminals.add(new TerminalSpec(new PortRef(id, out), TerminalMode.DISCARD_AUDITED));
    }

    for (var spec : nodes) {
      var node = spec.resolved();
      var id = node.nodeId();
      var inputs = exchanges.stream().filter(edge -> edge.toStage().equals(id))
          .map(edge -> new PortMapping(edge.inputStagePort(), edge.edge().to(), edge.edge().edgeId())).toList();
      var outputs = exchanges.stream().filter(edge -> edge.fromStage().equals(id))
          .map(edge -> new PortMapping(edge.outputStagePort(), edge.edge().from(), edge.edge().edgeId())).toList();
      stages.add(new StageSpec(id, List.of(id), spec.role(), node.requirements(), inputs, outputs, List.of()));
    }
    var source = nodes.get(0).connector();
    if (!source.profile().value().equals("counter-source")) throw new IllegalArgumentException("METER_SOURCE_MISMATCH");
    var basis = PlanningFingerprint.of("meter-inputs-v1", nodes.stream().map(spec ->
        List.of(spec.resolved(), spec.catalogGeneration(), spec.validationAttempt(),
            spec.resourceContextFingerprint())).toList());
    var fingerprint = PlanningFingerprint.of(RULE.value(),
        List.of(graphFingerprint, basis, source.profile(), source.descriptorDigest()));
    return new ExecutionPlan(RULE, graphFingerprint, basis, fingerprint, nodes, stages, exchanges, terminals);
  }

  public static void verify(ExecutionPlan plan) {
    if (!meter(plan.graphFingerprint(), plan.nodes()).equals(plan))
      throw new IllegalArgumentException("METER_PLAN_MISMATCH");
  }
}
