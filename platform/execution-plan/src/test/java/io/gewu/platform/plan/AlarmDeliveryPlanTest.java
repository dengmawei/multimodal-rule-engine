package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 只验证冻结结构和拒绝执行的边界。节点声明没有安装证明，不提供包准入或目录授权。 */
class AlarmDeliveryPlanTest {
  private static final JsonMapper JSON = new JsonMapper();
  private static final String AUDIT = "execution-plan-storage-group-alarm-v1";
  private static final String HTTP = "execution-plan-storage-group-alarm-http-v1";
  private static final String BLOCKED = "ALARM_DELIVERY_RUNTIME_UNAVAILABLE";
  private static final Identity OUT = id("out");
  private static final Revision ONE = new Revision("1");
  private final PackageDigest graph = digest("revision");
  private final HttpReceipt target = new HttpReceipt(id("receiver"), ONE, digest("resource"));
  private final List<NodeSpec> nodes = declarations(AlarmPlan.deliveryContract());

  private static Identity id(String name) { return new Identity(name); }
  private static PackageDigest digest(String text) { return PackageDigest.ofBytes(text.getBytes(UTF_8)); }

  @Test void oldConstructorAndCanonicalAuditPayloadHaveNoAdditionalProperty() {
    var plan = AlarmPlan.alarm(graph, nodes);
    var basis = PlanningFingerprint.of("alarm-inputs-v1", nodes.stream().map(n ->
        List.of(n.resolved(), n.catalogGeneration(), n.validationAttempt(), n.resourceContextFingerprint())).toList());
    var source = nodes.get(0).connector();
    var old = PlanningFingerprint.of("managed-group-alarm-v1",
        List.of(graph, basis, source.profile(), source.descriptorDigest()));
    var expected = new ExecutionPlan(AlarmPlan.RULE, graph, basis, old, nodes, plan.stages(), plan.exchanges(),
        List.of(new TerminalSpec(new PortRef(id("count"), OUT), TerminalMode.DISCARD_AUDITED)));
    assertEquals(expected, plan);
    var frozen = ExecutionPlanCodec.freeze(plan);
    assertFalse(frozen.payload().contains("alarmDelivery"));
    assertEquals(AUDIT, JSON.readTree(frozen.payload()).required("format").stringValue());
    assertEquals(frozen, ExecutionPlanCodec.freeze(ExecutionPlanCodec.read(frozen)));
    assertEquals(expected, command(plan, frozen).plan());
    AlarmPlan.verify(plan);
  }

  @Test void explicitBindingChangesOnlyDeliveryIdentityAndKeepsMappingExchange() {
    var audit = AlarmPlan.alarm(graph, nodes);
    var plan = AlarmPlan.alarm(graph, nodes, target);
    assertEquals(audit.exchanges(), plan.exchanges());
    assertEquals(audit.terminals(), plan.terminals());
    var edge = plan.exchanges().get(2).edge();
    assertEquals(new PortRef(id("sustained-alarm"), OUT), edge.from());
    assertEquals(new PortRef(id("mapping"), id("in")), edge.to());
    assertEquals(AlarmPlan.deliveryContract(), edge.contract());
    assertNotEquals(audit.planFingerprint(), plan.planFingerprint());
    assertEquals(PlanningFingerprint.of("group-alarm-http-receipt-v1",
        List.of(audit.planFingerprint(), edge.from().nodeId(), OUT, edge.contract(),
            target.targetId(), target.bindingRevision(), target.resourceDigest())), plan.planFingerprint());

    var frozen = ExecutionPlanCodec.freeze(plan);
    var wire = (ObjectNode) JSON.readTree(frozen.payload());
    assertEquals(HTTP, wire.required("format").stringValue());
    assertEquals(JSON.valueToTree(target), wire.required("alarmDelivery"));
    assertEquals(plan, ExecutionPlanCodec.read(frozen));
    // 还原旧图字段后须逐字回到原审计载荷，不能把目标塞入某个旧端口或节点。
    wire.remove("alarmDelivery");
    wire.put("format", AUDIT);
    wire.put("planFingerprint", audit.planFingerprint().value());
    assertEquals(ExecutionPlanCodec.freeze(audit).payload(), JSON.writeValueAsString(wire));
    for (var other : List.of(new HttpReceipt(id("another"), ONE, target.resourceDigest()),
        new HttpReceipt(target.targetId(), new Revision("2"), target.resourceDigest()),
        new HttpReceipt(target.targetId(), ONE, digest("changed")))) {
      var changed = AlarmPlan.alarm(graph, nodes, other);
      assertNotEquals(plan.planFingerprint(), changed.planFingerprint());
      assertNotEquals(frozen.digest(), ExecutionPlanCodec.freeze(changed).digest());
      var stale = new ExecutionPlan(plan.rules(), graph, plan.planningInputFingerprint(), plan.planFingerprint(),
          nodes, plan.stages(), plan.exchanges(), plan.terminals(), other);
      assertThrows(IllegalArgumentException.class, () -> ExecutionPlanCodec.freeze(stale));
    }
  }

  @Test void cachedPayloadCannotAuthorizeOtherBytesOrStripRequiredBinding() {
    var frozen = ExecutionPlanCodec.freeze(AlarmPlan.alarm(graph, nodes, target));
    var plan = ExecutionPlanCodec.read(frozen);
    assertSame(plan, ExecutionPlanCodec.read(ExecutionPlanCodec.fromStored(frozen.digest(), frozen.payload())));
    var altered = frozen.payload().replace(target.resourceDigest().value(), digest("other").value());
    assertNotEquals(frozen.payload(), altered);
    assertThrows(IllegalArgumentException.class, () -> ExecutionPlanCodec.fromStored(frozen.digest(), altered));
    reject(altered);
    reject(frozen.payload().replace(HTTP, AUDIT));
    reject(frozen.payload().replace(HTTP, "execution-plan-storage-power-http-v1"));
    reject(frozen.payload().replace(plan.rules().value(), PowerPlan.RULE.value()));
    reject(frozen.payload().replace("evidenceTime", "otherTime"));
    var wire = (ObjectNode) JSON.readTree(frozen.payload());
    wire.remove("alarmDelivery");
    reject(JSON.writeValueAsString(wire));
    wire.put("format", AUDIT);
    reject(JSON.writeValueAsString(wire));
    var audit = (ObjectNode) JSON.readTree(ExecutionPlanCodec.freeze(AlarmPlan.alarm(graph, nodes)).payload());
    audit.putNull("alarmDelivery");
    reject(JSON.writeValueAsString(audit));
    audit.set("alarmDelivery", JSON.valueToTree(target));
    reject(JSON.writeValueAsString(audit));
  }

  @Test void onlyTheCompleteOriginalAlarmEventMayBeBound() {
    var expected = AlarmPlan.deliveryContract();
    var fields = new TreeMap<>(expected.fields());
    assertEquals(14, fields.size());
    assertNotNull(fields.remove("evidenceTime"));
    var partial = new EventContract(expected.contractId(), expected.recordKinds(), fields, expected.keySemantics(),
        expected.timeSemantics(), expected.changeSemantics(), expected.qualityCodes());
    var wrongQuality = new EventContract(expected.contractId(), expected.recordKinds(), expected.fields(),
        expected.keySemantics(), expected.timeSemantics(), expected.changeSemantics(), Set.of("GOOD"));
    for (var contract : List.of(partial, wrongQuality, GroupTemperatureSnapshot.contract()))
      assertEquals("ALARM_DELIVERY_CONTRACT_MISMATCH", assertThrows(IllegalArgumentException.class,
          () -> AlarmPlan.alarm(graph, declarations(contract), target)).getMessage());
    assertThrows(IllegalArgumentException.class, () -> AlarmPlan.alarm(graph, nodes.subList(0, 4), target));
    var plan = AlarmPlan.alarm(graph, nodes, target);
    for (var rule : List.of(PowerPlan.RULE, id("generic"), id("managed-window")))
      assertThrows(IllegalArgumentException.class, () -> new ExecutionPlan(rule, graph, plan.planningInputFingerprint(),
          plan.planFingerprint(), nodes, plan.stages(), plan.exchanges(), plan.terminals(), target));
    var extra = new TerminalSpec(new PortRef(id("sustained-alarm"), OUT), TerminalMode.HTTP_RECEIPT, target);
    var forged = new ExecutionPlan(plan.rules(), graph, plan.planningInputFingerprint(), plan.planFingerprint(),
        nodes, plan.stages(), plan.exchanges(), List.of(plan.terminals().get(0), extra), target);
    assertThrows(IllegalArgumentException.class, () -> ExecutionPlanCodec.freeze(forged));
  }

  @Test void cachedAndColdPlansCannotRunOnTheCurrentAuditOnlyHost() {
    var plan = AlarmPlan.alarm(digest("other-graph"), nodes, target);
    var frozen = ExecutionPlanCodec.freeze(plan);
    var command = command(plan, frozen);
    for (int i = 0; i < 2; i++) {
      assertEquals(BLOCKED, assertThrows(IllegalArgumentException.class, command::plan).getMessage());
      assertEquals(plan, ExecutionPlanCodec.read(frozen));
    }
    assertEquals(BLOCKED, assertThrows(IllegalArgumentException.class, () -> AlarmPlan.verify(plan)).getMessage());
    assertEquals(BLOCKED, assertThrows(IllegalArgumentException.class,
        () -> new AlarmAdmission(Map.of()).compile(plan, null, null, null)).getMessage());
    assertEquals(BLOCKED, assertThrows(IllegalArgumentException.class,
        () -> OperatorPlanAdmission.compile(plan, Map.of(), null, null, null, null)).getMessage());
    assertEquals(BLOCKED, assertThrows(IllegalArgumentException.class, () ->
        new OperatorPlanAdmission.Compiled(id("plant"), plan, null, plan.planFingerprint(), List.of())).getMessage());
    assertEquals(BLOCKED, assertThrows(IllegalArgumentException.class,
        () -> ExecutionPlanVerifier.verify(plan, nodes, List.of(), plan.terminals(), Map.of(), Set.of())).getMessage());
  }

  @Test void isolatedEntryRequiresTheOriginalReceiptAndCannotReturnRuntimeAdmission() {
    var admission = new AlarmAdmission(Map.of());
    var plan = AlarmPlan.alarm(graph, nodes, target);
    assertEquals("ALARM_DELIVERY_REQUIRED", assertThrows(IllegalArgumentException.class,
        () -> admission.compileIsolated(AlarmPlan.alarm(graph, nodes), null, null, null)).getMessage());
    // 原图指纹不变时，摘掉目标或替换其版本都要在读取宿主材料前拒绝。
    for (var altered : Arrays.asList(null, new HttpReceipt(target.targetId(), new Revision("2"), target.resourceDigest()))) {
      var stale = new ExecutionPlan(plan.rules(), graph, plan.planningInputFingerprint(), plan.planFingerprint(),
          nodes, plan.stages(), plan.exchanges(), plan.terminals(), altered);
      assertEquals("ALARM_PLAN_MISMATCH", assertThrows(IllegalArgumentException.class,
          () -> admission.compileIsolated(stale, null, null, null)).getMessage());
      var code = altered == null ? "ALARM_PLAN_MISMATCH" : BLOCKED;
      assertEquals(code, assertThrows(IllegalArgumentException.class, () ->
          new OperatorPlanAdmission.Compiled(id("plant"), stale, null, plan.planFingerprint(), List.of())).getMessage());
      assertEquals(code, assertThrows(IllegalArgumentException.class,
          () -> OperatorPlanAdmission.compile(stale, Map.of(), null, null, null, null)).getMessage());
    }
    assertTrue(OperatorPlanAdmission.PlanView.class.isSealed());
    assertEquals(Set.of(OperatorPlanAdmission.Compiled.class, AlarmAdmission.IsolatedAlarm.class),
        Set.of(OperatorPlanAdmission.PlanView.class.getPermittedSubclasses()));
    assertEquals(0, AlarmAdmission.IsolatedAlarm.class.getConstructors().length);
    assertFalse(OperatorPlanAdmission.Compiled.class.isAssignableFrom(AlarmAdmission.IsolatedAlarm.class));
  }

  private static void reject(String payload) {
    var frozen = new ExecutionPlanCodec.Frozen(digest(payload), payload);
    assertThrows(IllegalArgumentException.class, () -> ExecutionPlanCodec.read(frozen));
  }

  private static WorkerPreparation.Command command(ExecutionPlan plan, ExecutionPlanCodec.Frozen frozen) {
    var bindings = plan.nodes().stream().map(n -> new WorkerPreparation.Binding(n.resolved().nodeId().value(),
        n.resolved().packageDigest().value(), n.catalogGeneration().value(), n.validationAttempt().value())).toList();
    return new WorkerPreparation.Command("prepare", "worker", "session", "plant", "run", "scope", "graph", "1",
        WorkerPreparation.fingerprint("graph", "1", frozen.digest().value()), frozen.digest().value(),
        frozen.payload(), bindings);
  }

  private static PortContract port(boolean input, EventContract contract) {
    var wanted = new PortContract.EventRequirement(contract.recordKinds(), contract.changeSemantics().modes(),
        contract.timeSemantics().domain(), List.of(), contract.qualityCodes(), true);
    return new PortContract(input ? "in" : "out",
        input ? PortContract.Direction.INPUT : PortContract.Direction.OUTPUT, input ? "input" : "output",
        new PortContract.Cardinality(1, 1), wanted, input ? PortContract.OutputRule.NONE
            : PortContract.OutputRule.RESOLVED, null);
  }

  private static List<NodeSpec> declarations(EventContract alarm) {
    var group = GroupTemperatureSnapshot.contract();
    var condition = new EventContract(id("named-condition"), group.recordKinds(), group.fields(), group.keySemantics(),
        group.timeSemantics(), group.changeSemantics(), group.qualityCodes());
    var outputs = new ArrayList<>(List.of(group, condition, alarm));
    for (var kind : List.of("business-event", "event-count")) outputs.add(new EventContract(id(kind), Set.of(kind),
        Map.of(), group.keySemantics(), group.timeSemantics(),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true), Set.of("DERIVED")));
    var specs = new ArrayList<NodeSpec>();
    for (int i = 0; i < AlarmPlan.IDS.size(); i++) {
      var name = AlarmPlan.IDS.get(i);
      var contract = outputs.get(i);
      var ports = new ArrayList<PortContract>();
      if (i > 0) ports.add(port(true, outputs.get(i - 1)));
      ports.add(port(false, contract));
      var config = new ConfigurationJsonCodec().canonicalize(i < 2 ? "{}" : """
          {"definitionId":"heat","definitionVersion":"1","ruleVersion":"1",
           "policy":"STRICT","sourceNodeId":"sustained-alarm"}
          """);
      var demands = new NodeRequirements(new NodeRequirements.Partition(id("groups"), group.keySemantics()),
          new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, id("alarm-event-time-ms"), true, false),
          id("ordered"), NodeRequirements.AsyncMode.NONE, contract.changeSemantics().modes(), id("append"), id("default"));
      var node = new ResolvedNode(id(name), AlarmPlan.TYPES.get(i), digest(name), new ConfigView(config.value()),
          config.fingerprint(), new PortShape(ports), Map.of("out", contract), List.of(), demands, Map.of(),
          Set.of("PORT_DISCOVERY_V1"), List.of());
      specs.add(new NodeSpec(node, ONE, id("tested"), i == 0 ? Role.SOURCE : Role.OPERATOR,
          i == 0 ? new Connector(id("group-temperature-snapshot"), digest("assets")) : null, digest("resources")));
    }
    return List.copyOf(specs);
  }
}
