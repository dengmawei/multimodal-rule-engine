package io.gewu.examples.conditions;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import io.gewu.examples.groupalarm.LatestAssociation;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.platform.contracts.EventContract.ChangeMode.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;
import static org.junit.jupiter.api.Assertions.*;

class ConditionTest {
  private static final String KIND = "group-temperature-snapshot";
  private static final Path EXAMPLE = Path.of("package/named-condition.example.json");
  private static final EventRecordJsonCodec CODEC = new EventRecordJsonCodec();
  private static final Quality GOOD = new Quality(Set.of("GOOD"), null, List.of(new Identity("source")));
  private static final Path FIXTURES = Path.of("../../build-support/local-integration/pump-samples/v2");

  static EventContract snapshot(String unit) {
    return new EventContract(new Identity(KIND), Set.of(KIND), Map.of(
        "groupId", field(STRING), "effectiveTime", field(TIMESTAMP), "windowEnd", field(TIMESTAMP),
        "membersComplete", field(BOOLEAN),
        "meanTemperature", new EventContract.Field(new ValueType.NullableType(
            new ValueType.DecimalType(24, 6)), true, unit, null)),
        new EventContract.KeySemantics("group", List.of("entityKey"), new Identity("group-key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000,
            Map.of("effective", "effectiveTime")),
        new EventContract.ChangeSemantics(Set.of(UPSERT), List.of("groupId"), true), Set.of("GOOD", "UNKNOWN"));
  }

  private static EventContract.Field field(ValueType type) {
    return new EventContract.Field(type, true, null, null);
  }

  private static EventRecord snapshot(String object, int at, String t, boolean complete, int revision) {
    var time = new TimestampValue(at, 0);
    var key = new TextValue(object);
    var payload = new ObjectValue(Map.of("groupId", key, "effectiveTime", time,
        "windowEnd", new TimestampValue(300, 0), "membersComplete", new BooleanValue(complete),
        "meanTemperature", t.isEmpty() ? NullValue.INSTANCE : new DecimalValue(new BigDecimal(t).setScale(6))));
    return new EventRecord(new Identity("source" + revision), new OutputRecord(KIND, key, time, payload, GOOD,
        new RecordChange.Upsert(new Identity(object), new Revision(Integer.toString(revision)))), Map.of());
  }

  static InputContracts inputs(EventContract in) {
    return new InputContracts(Map.of("in", List.of(new InputContracts.Binding(
        new Identity("edge"), new Identity("upstream"), "out", in))));
  }

  private static ConfigView config(String json) {
    return new ConfigView(new ConfigurationJsonCodec().canonicalize(json).value());
  }

  private static ResolvedNode resolve(String json, EventContract input) {
    var document = new ConfigurationJsonCodec().canonicalize(json);
    var context = new ResolveContext(new Identity("condition"), new Revision("1"), Map.of(),
        ConditionPlan.CAPABILITIES, new ResolveContext.Binding(PackageDigest.ofBytes(new byte[]{1}),
            "condition.evaluate", document.fingerprint()));
    return new NamedCondition().resolve(context, new ConfigView(document.value()), inputs(input));
  }

  static void assertWiring(ResolvedNode main, ResolvedNode side) {
    var full = main.outputContracts().get("out");
    // 下游声明完整变化。刻意也允许 APPEND，以证明阻断原因是旁路丢失变化。
    var alarm = new PortContract.EventRequirement(Set.of(KIND), Set.of(APPEND, UPSERT),
        EventContract.TimeDomain.EVENT_TIME, List.of(new PortContract.FieldRequirement("condition_hot", STRING, false)),
        Set.of("GOOD", "UNKNOWN"), true);
    assertNull(PlanningContractChecks.compare(alarm, full));
    assertEquals(Set.of("matched", "unmatched", "unknown"), side.outputContracts().keySet());
    for (var branch : side.outputContracts().entrySet()) {
      assertEquals("EVENT_INCOMPATIBLE", PlanningContractChecks.compare(alarm, branch.getValue()).code(), branch.getKey());
      assertFalse(branch.getValue().changeSemantics().completeChanges());
    }
  }

  private static OutputRecord run(Operator operator, EventRecord event, String expected) {
    var records = new ArrayList<OutputRecord>();
    operator.onEvent(new InputEvent("in", event), (port, output) -> {
      assertEquals(expected, port);
      records.add(output);
    });
    assertEquals(1, records.size());
    return records.get(0);
  }

  private static String text(OutputRecord result, String field) {
    return ((TextValue) result.payload().values().get(field)).value();
  }

  static List<OutputRecord> boundaries(Operator condition, Operator route, ResolvedNode main, ResolvedNode side)
      throws IOException {
    var results = new ArrayList<OutputRecord>();
    int revision = 0;
    condition.open();
    route.open();
    try {
      for (var line : Files.readAllLines(Path.of("package/boundaries.csv")).stream().skip(1).toList()) {
        var row = line.split(",");
        var input = snapshot(row[0], Integer.parseInt(row[1]), row[2], Boolean.parseBoolean(row[3]), ++revision);
        CODEC.requireContract(input, snapshot("Cel"));
        var result = run(condition, input, "out");
        results.add(result);
        assertEquals(row[4], text(result, "condition_hot"), line);
        assertEquals(row[5], text(result, "condition_cool"), line);
        assertEquals(row[6], text(result, "condition_shortage"), line);
        assertEquals("", text(result, "conditionConflict"));
        String reason = !Boolean.parseBoolean(row[3]) ? "REQUIREMENT/membersComplete"
            : row[2].isEmpty() ? "MISSING/meanTemperature" : "";
        assertEquals(reason, text(result, "reason_hot"));
        assertEquals(reason, text(result, "reason_cool"));
        assertEquals(input.change(), result.change());
        assertEquals(input.eventTime(), result.eventTime());
        assertEquals(input.entityKey(), result.entityKey());
        assertEquals(input.quality(), result.quality());
        assertTrue(result.payload().values().entrySet().containsAll(input.payload().values().entrySet()));

        var event = new EventRecord(new Identity("result" + revision), result, Map.of());
        CODEC.requireContract(event, main.outputContracts().get("out"));
        var branch = run(route, event, row[7]);
        results.add(branch);
        assertEquals(new RecordChange.Append(), branch.change());
        assertEquals(row[0], text(branch, "sourceResultKey"));
        assertEquals(Integer.toString(revision), text(branch, "sourceRevision"));
        assertTrue(branch.payload().values().entrySet().containsAll(result.payload().values().entrySet()));
        CODEC.requireContract(new EventRecord(new Identity("branch" + revision), branch, Map.of()),
            side.outputContracts().get(row[7]));
      }
    } finally {
      condition.close();
      route.close();
    }
    assertEquals(22, results.size());
    return results;
  }

  @Test void interruptionAndSameInstantChanges() throws IOException {
    var node = resolve(Files.readString(EXAMPLE), snapshot("Cel"));
    assertTrue(node.diagnostics().isEmpty());
    var compute = new NamedCondition().create(node, null);
    var fixture = JsonMapper.builder().build().readTree(Files.readString(FIXTURES.resolve("alarm-interruption.json")));
    assertEquals("v2", fixture.get("version").asString());
    var rows = new ArrayList<String>();
    for (var sample : fixture.get("actions")) {
      if (sample.has("action")) continue;
      var temp = sample.get("fields").get("temperature");
      int at = sample.get("at").intValue();
      var value = run(compute, snapshot("U01", at, temp.isNull() ? "" : temp.asString(), true,
          sample.get("order").intValue()), "out");
      rows.add(at + "/" + text(value, "condition_hot") + "/" + text(value, "condition_cool"));
    }
    assertEquals(List.of("0/TRUE/FALSE", "40/UNKNOWN/UNKNOWN", "50/TRUE/FALSE", "100/TRUE/FALSE",
        "120/FALSE/FALSE", "130/FALSE/TRUE", "150/UNKNOWN/UNKNOWN", "170/FALSE/TRUE"), rows);

    var changes = new ArrayList<String>();
    for (var line : Files.readAllLines(Path.of("../../docs/pump-samples/v2/two-minutes.csv"))) {
      var row = line.split(",");
      if (!row[2].equals("75") || !row[4].equals("realtime")) continue;
      var value = run(compute, snapshot(row[3], 75, row[10], true, changes.size() + 1), "out");
      changes.add(text(value, "condition_hot") + "/" + text(value, "condition_cool"));
    }
    assertEquals(List.of("FALSE/FALSE", "FALSE/TRUE"), changes);
  }

  @Test void acceptsLegacyAssociationAndKeepsCoverageEvenWhenMeanIsUnknown() throws IOException {
    var relation = config("{\"groups\":{\"U01\":[\"P101\",\"P102\"]}}").value();
    var id = new Identity("rel-a");
    var digest = PackageDigest.ofBytes(new byte[]{1});
    var frozen = new ResourceSnapshot(id, ResourceSnapshot.Kind.RELATION, digest, relation, Set.of("read"));
    var context = new ResolveContext(new Identity("association"), new Revision("1"), Map.of(id, frozen),
        ConditionPlan.CAPABILITIES, new ResolveContext.Binding(digest, "temperature.association", digest));
    var source = new LatestAssociation.Planner().resolve(context, config("{}"), new InputContracts(Map.of()))
        .outputContracts().get("out");
    var node = resolve(Files.readString(EXAMPLE), source);
    assertTrue(node.diagnostics().isEmpty());

    var row = snapshot("U01", 40, "", false, 2);
    var payload = new LinkedHashMap<>(row.payload().values());
    payload.remove("windowEnd");
    payload.put("members", new ListValue(List.of()));
    var event = new EventRecord(row.eventId(), new OutputRecord(KIND, row.entityKey(), row.eventTime(),
        new ObjectValue(payload), Quality.unknown(), row.change()), Map.of());
    CODEC.requireContract(event, source);
    var value = run(new NamedCondition().create(node, null), event, "out");
    assertEquals("TRUE", text(value, "condition_shortage"));
    assertEquals("UNKNOWN", text(value, "condition_hot"));
    assertEquals("UNKNOWN", text(value, "condition_cool"));
    assertEquals(Quality.unknown(), value.quality());
    CODEC.requireContract(new EventRecord(new Identity("result"), value, Map.of()), node.outputContracts().get("out"));
  }

  @Test void rejectsUnitReferenceConflictAndUnsupportedInput() throws IOException {
    var planner = new NamedCondition();
    var example = Files.readString(EXAMPLE);
    assertEquals("/conditions/0/all/0/unit", planner.validateConfig(config(example.replace(
        "85,\"unit\":\"Cel\"", "85,\"unit\":\"K\""))).diagnostics().get(0).location().jsonPointer());
    assertEquals("/exclusive", planner.validateConfig(config(Files.readString(Path.of("package/static-conflict.json"))))
        .diagnostics().get(0).location().jsonPointer());
    var gap = Files.readString(Path.of("package/static-conflict.json")).replace("GE", "GT")
        .replace("\"LE\",\"value\":85", "\"LT\",\"value\":86");
    assertTrue(planner.validateConfig(config(gap.replace("FLOAT64", "INT32"))).valid());
    assertFalse(planner.validateConfig(config(gap)).valid());
    assertFalse(planner.validateConfig(config(example.replace("\"field\":\"meanTemperature\"",
        "\"field\":\"condition_hot\""))).valid());
    assertFalse(planner.validateConfig(config(example.replace("\"id\":\"cool\"", "\"id\":\"hot\""))).valid());
    var wanted = planner.describePorts(config(example)).require("in").requirement();
    assertEquals(new PlanningContractChecks.Mismatch("FIELD_UNIT_MISMATCH", "meanTemperature"),
        PlanningContractChecks.compare(wanted, snapshot("K")));
    var in = snapshot("Cel");
    for (var change : List.of(new EventContract.ChangeSemantics(Set.of(UPSERT), List.of("groupId"), false),
        new EventContract.ChangeSemantics(Set.of(UPSERT), List.of("groupId"), true, true),
        new EventContract.ChangeSemantics(Set.of(RETRACT), List.of("groupId"), true))) {
      var node = resolve(example, new EventContract(in.contractId(), in.recordKinds(), in.fields(), in.keySemantics(),
          in.timeSemantics(), change, in.qualityCodes()));
      assertEquals(Diagnostic.Severity.ERROR, node.diagnostics().get(0).severity());
    }
  }

  @Test void selectsRecoveryAndKeepsAppendIncomplete() throws IOException {
    var t = new EventContract.Field(FLOAT64, true, "Cel", null);
    var main = resolve(Files.readString(Path.of("package/dynamic-conflict.json")), reading(Map.of("t", t, "limit", t)));
    var planner = new ConditionRoute();
    var route = config("{\"kind\":\"reading\",\"condition\":\"cool\"}");
    var context = new ResolveContext(new Identity("route"), new Revision("1"), Map.of(), ConditionPlan.CAPABILITIES,
        new ResolveContext.Binding(main.packageDigest(), "condition.route", main.configFingerprint()));
    var node = planner.resolve(context, route, inputs(main.outputContracts().get("out")));
    assertTrue(node.diagnostics().isEmpty());
    var event = reading(Map.of("t", new Float64Value(80), "limit", new Float64Value(80)), GOOD);
    var output = run(new NamedCondition().create(main, null), event, "out");
    assertEquals("FALSE", text(output, "condition_hot"));
    assertEquals(output, run(planner.create(node, null), new EventRecord(event.eventId(), output, Map.of()), "matched"));
    assertFalse(node.outputContracts().get("matched").changeSemantics().completeChanges());
    var bad = config("{\"kind\":\"reading\",\"condition\":\"absent\"}");
    var mismatch = PlanningContractChecks.compare(planner.describePorts(bad).require("in").requirement(),
        main.outputContracts().get("out"));
    assertEquals(new PlanningContractChecks.Mismatch("FIELD_MISSING", "condition_absent"), mismatch);
  }

  private static EventContract reading(Map<String, EventContract.Field> fields) {
    var in = snapshot("Cel");
    return new EventContract(new Identity("reading"), Set.of("reading"), fields, in.keySemantics(),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(APPEND), List.of(), false), Set.of("GOOD", "UNKNOWN"));
  }

  private static EventRecord reading(Map<String, PublicValue> values, Quality quality) {
    return new EventRecord(new Identity("sample"), new OutputRecord("reading", new TextValue("U01"),
        new TimestampValue(10, 0), new ObjectValue(values), quality, new RecordChange.Append()), Map.of());
  }

  @Test void dynamicOverlapPreservesBothAndDiagnoses() throws IOException {
    var t = new EventContract.Field(FLOAT64, true, "Cel", null);
    var node = resolve(Files.readString(Path.of("package/dynamic-conflict.json")), reading(Map.of("t", t, "limit", t)));
    assertTrue(node.diagnostics().isEmpty());
    var problems = new ArrayList<Diagnostic>();
    var context = (OperatorContext) java.lang.reflect.Proxy.newProxyInstance(OperatorContext.class.getClassLoader(),
        new Class<?>[]{OperatorContext.class}, (proxy, method, args) -> {
          assertEquals("diagnose", method.getName());
          problems.add((Diagnostic) args[0]);
          return null;
        });
    var condition = new NamedCondition().create(node, context);
    var sample = reading(Map.of("t", new Float64Value(86), "limit", new Float64Value(87)), GOOD);
    var result = run(condition, sample, "out");
    assertEquals("TRUE", text(result, "condition_hot"));
    assertEquals("TRUE", text(result, "condition_cool"));
    assertEquals("hot/cool", text(result, "conditionConflict"));
    assertEquals("CONDITION_CONFLICT", problems.get(0).code());
    assertEquals("UNAVAILABLE", text(run(condition, reading(sample.payload().values(), Quality.unknown()), "out"),
        "reason_cool"));
    assertEquals(1, problems.size());
    assertFalse(node.outputContracts().get("out").changeSemantics().completeChanges());
  }

  @Test void unknownLogicAndValidityBoundary() {
    String json = """
        {"kind":"reading","fields":[{"id":"a","type":"STRING"},{"id":"b","type":"BOOLEAN"},
          {"id":"end","type":"TIMESTAMP"}],"conditions":[
          {"id":"both","all":[{"field":"b","op":"EQ","value":true},{"field":"a","op":"EQ","value":"off"}]},
          {"id":"either","any":[{"field":"b","op":"EQ","value":true},{"field":"a","op":"IN","value":["on","run"]}]},
          {"id":"absent","not":true,"all":[{"field":"b","op":"AVAILABLE"}]},
          {"id":"negated","not":true,"all":[{"field":"b","op":"EQ","value":true}]},
          {"id":"live","validUntil":"end","all":[{"field":"a","op":"EQ","value":"on"}]}]}
        """;
    var node = resolve(json, reading(Map.of("a", field(STRING), "b", field(new ValueType.NullableType(BOOLEAN)),
        "end", field(TIMESTAMP))));
    assertTrue(node.diagnostics().isEmpty());
    var op = new NamedCondition().create(node, null);
    for (int end : List.of(10, 11)) {
      var sample = reading(Map.of("a", new TextValue("on"), "b", NullValue.INSTANCE, "end", new TimestampValue(end, 0)), GOOD);
      var result = run(op, sample, "out");
      assertEquals("FALSE", text(result, "condition_both"));
      assertEquals("TRUE", text(result, "condition_either"));
      assertEquals("TRUE", text(result, "condition_absent"));
      assertEquals("UNKNOWN", text(result, "condition_negated"));
      assertEquals(end == 10 ? "EXPIRED/end" : "", text(result, "reason_live"));
      assertEquals(end == 10 ? "UNKNOWN" : "TRUE", text(result, "condition_live"));
    }
  }
}
