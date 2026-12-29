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
    return alarm(graphFingerprint, nodes, null);
  }

  /** 只描述独立的逐条交付责任。授权、端点和租约均不从目录或计数终点推断。 */
  public static ExecutionPlan alarm(PackageDigest graphFingerprint, List<NodeSpec> nodes, HttpReceipt alarmDelivery) {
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
    if (alarmDelivery != null) {
      var contract = deliveryContract();
      requireDeliveryChain(nodes, contract);
      fingerprint = PlanningFingerprint.of("group-alarm-http-receipt-v1",
          List.of(fingerprint, nodes.get(2).resolved().nodeId(), out, contract, alarmDelivery.targetId(),
              alarmDelivery.bindingRevision(), alarmDelivery.resourceDigest()));
    }
    return new ExecutionPlan(RULE, graphFingerprint, basis, fingerprint, nodes, stages, exchanges,
        List.of(terminal), alarmDelivery);
  }

  private static void requireDeliveryChain(List<NodeSpec> nodes, EventContract contract) {
    var outputs = List.of("group-temperature-snapshot", "named-condition", "alarm-event", "business-event",
        "event-count");
    for (int index = 0; index < nodes.size(); index++) {
      var node = nodes.get(index).resolved();
      var output = node.outputContracts().get("out");
      if (output == null || node.outputContracts().size() != 1 || !node.diagnostics().isEmpty()
          || !output.contractId().value().equals(outputs.get(index))
          || !output.keySemantics().equals(contract.keySemantics())
          || !node.requirements().partition().keySemantics().equals(contract.keySemantics())
          || !node.requirements().orderingProfile().value().equals("ordered"))
        throw new IllegalArgumentException("ALARM_DELIVERY_CONTRACT_MISMATCH");
    }
    if (!nodes.get(0).resolved().outputContracts().get("out").equals(GroupTemperatureSnapshot.contract())
        || !nodes.get(2).resolved().outputContracts().get("out").equals(contract))
      throw new IllegalArgumentException("ALARM_DELIVERY_CONTRACT_MISMATCH");
  }

  /** 固定非窗口机组事件的完整契约，拒绝用统计、旧温度告警或缺少证据的投影替代。 */
  public static EventContract deliveryContract() {
    var fields = new TreeMap<String, EventContract.Field>();
    for (var name : List.of("runScope", "definitionId", "definitionVersion", "ruleVersion", "episodeId",
        "eventId", "transition", "condition", "evidenceId", "policy"))
      fields.put(name, new EventContract.Field(ValueType.Primitive.STRING, true, null, null));
    for (var name : List.of("conditionSince", "triggeredAt", "effectiveTime", "evidenceTime"))
      fields.put(name, new EventContract.Field(ValueType.Primitive.TIMESTAMP, true, null, null));
    return new EventContract(new Identity("alarm-event"), Set.of("alarm-event"), fields,
        GroupTemperatureSnapshot.contract().keySemantics(),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000,
            Map.of("effective", "effectiveTime")),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true), Set.of("DERIVED"));
  }

  static void verifyStored(ExecutionPlan plan) {
    if (!alarm(plan.graphFingerprint(), plan.nodes(), plan.alarmDelivery()).equals(plan))
      throw new IllegalArgumentException("ALARM_PLAN_MISMATCH");
  }

  /** 只有完整绑定的五阶段告警图可以声明事件交付。计划不能代替控制端的租约和首次发送核验。 */
  static void requireRuntime(ExecutionPlan plan) {
    if (plan.alarmDelivery() == null) return;
    if (!uses(plan)) throw new IllegalArgumentException("ALARM_DELIVERY_DENIED");
    verifyStored(plan);
  }

  public static void verify(ExecutionPlan plan) {
    verifyStored(plan);
  }
}
