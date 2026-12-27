package io.gewu.examples.alarm;

import io.gewu.examples.conditions.ConditionRoute;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.nio.file.*;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static io.gewu.examples.alarm.Samples.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;
import static org.junit.jupiter.api.Assertions.*;

class AlarmLifecycleTest {
  private static final String U = "U01";

  private static List<Long> times(Harness h) {
    return h.events.stream().map(e -> e.eventTime().epochSeconds()).toList();
  }

  private static String immediate() throws Exception {
    return example().replace(": 60", ": 0").replace(": 30", ": 0");
  }

  @Test void expireReplaceAndStaleAction() throws Exception {
    try (var h = new Harness(example())) {
      h.row(U, 0, 90, 15, "AB");
      var stale = h.action(U);
      h.fire(U, 14, stale);
      assertEquals(stale, h.action(U));
      h.advance(U, 15);
      assertFalse(h.status(U).containsKey("conditionSince"));
      assertEquals(new TextValue("EXPIRED"), h.status(U).get("reason"));
      assertTrue(h.frames.get(U).timers().isEmpty());

      h.row(U, 15, 90, 60, "AB");
      h.fire(U, 70, stale);
      assertEquals(new TimestampValue(0, 0), h.status(U).get("conditionSince"));
      h.advance(U, 60);
      assertEquals(List.of(60L), times(h));
      assertEquals(new BooleanValue(true), h.status(U).get("active"));
      assertTrue(h.frames.get(U).timers().isEmpty());
      h.row(U, 65, 79, 70, "AB");
      h.row(U, 71, 79, 150, "AB");
      h.advance(U, 101);
      assertEquals(List.of(60L, 101L), times(h));
    }
  }

  @Test void twoMinutePumpSampleKeepsBothChangesAtSeventyFive() throws Exception {
    var data = JsonMapper.builder().build().readTree(Files.readString(SOURCE.resolveSibling("two-minutes.json")));
    var values = new HashMap<String, Integer>();
    var expiry = new HashMap<String, Long>();
    var middle = new ArrayList<BigDecimal>();
    try (var h = new Harness(example())) {
      for (var item : data.get("actions")) {
        long at = item.get("at").longValue();
        h.advance(U, at);
        if (!item.has("fields")) continue;
        String pump = item.get("local").get(0).asString();
        values.put(pump, item.get("fields").get("temperature").intValue());
        expiry.put(pump, at + data.get("params").get("ttl").longValue());
        if (values.size() < 2) continue;

        // 仅作上游均值夹具。两个同秒更新分别送给具名判断，保留 84.5 的回差段。
        var mean = BigDecimal.valueOf(values.get("D1") + values.get("D2")).divide(BigDecimal.valueOf(2)).setScale(6);
        if (at == 75) middle.add(mean);
        var raw = reading(U, at, null, item.get("order").longValue(), Collections.min(expiry.values()), "D1.D2");
        var row = change(new InputEvent("in", raw), Map.of("meanTemperature", new DecimalValue(mean)), raw.change());
        h.input(U, evaluate(h.condition, row.event()));
      }
      assertEquals(List.of(new BigDecimal("84.500000"), new BigDecimal("79.000000")), middle);
      assertEquals(List.of(60L, 105L), times(h));
      assertEquals(new BooleanValue(false), h.status(U).get("active"));
      assertTrue(h.frames.get(U).timers().isEmpty());
    }
  }

  @Test void noBackfillAfterTimerOrBadEvidence() throws Exception {
    try (var h = new Harness(example())) {
      h.row(0, 90);
      h.advance(U, 60);
      h.row(50, 79);
      assertEquals(List.of("ALARM_LATE"), h.diagnostics);
      h.row(U, 80, 79, 80, "D1.D2");
      assertEquals(new TextValue("EXPIRED"), h.status(U).get("reason"));
      h.row(U, 90, 79, 160, "");
      assertEquals(new TextValue("MISSING_MEMBERS"), h.status(U).get("reason"));
      h.advance(U, 160);
      assertEquals(List.of(60L), times(h));
      assertEquals(new BooleanValue(true), h.status(U).get("active"));
    }
  }

  @Test void membersAndObjectsAreIndependent() throws Exception {
    for (String mode : List.of("STABLE", "DYNAMIC")) {
      try (var h = new Harness(example().replace("STABLE", mode))) {
        h.row(U, 0, 90, 120, "AB");
        h.row("U02", 10, 90, 120, "AB");
        h.row(U, 40, 90, 120, "BC");
        h.row("U02", 50, null, 120, "AB");
        h.advance(U, 100);
        h.advance("U02", 100);
        assertEquals(List.of(mode.equals("STABLE") ? 100L : 60L), times(h));
        assertEquals(new BooleanValue(false), h.status("U02").get("active"));
        h.row(U, 105, 79, 190, "BC");
        h.row(U, 115, 79, 190, "CD");
        h.advance(U, 145);
        assertEquals(mode.equals("STABLE") ? 145L : 135L, times(h).get(1));
        assertEquals(mode.equals("STABLE") ? 2 : 0, h.diagnostics.size());
      }
    }
  }

  @Test void sameInstantCloseThenImmediateRecoveryAndNextEpisode() throws Exception {
    try (var h = new Harness(example().replace(": 30", ": 0"))) {
      h.row(0, 90);
      h.row(60, 79);
      assertEquals(List.of(60L, 60L), times(h));
      assertEquals(new TextValue("TRIGGERED"), h.events.get(0).payload().values().get("transition"));
      assertEquals(new TextValue("RECOVERED"), h.events.get(1).payload().values().get("transition"));
      assertNotEquals(h.events.get(0).payload().values().get("eventId"), h.events.get(1).payload().values().get("eventId"));
    }
    try (var h = new Harness(immediate())) {
      h.row(0, 90);
      h.row(0, 90);
      h.row(0, 80);
      h.row(0, 86);
      assertEquals(List.of(0L, 0L, 0L), times(h));
      assertNotEquals(h.events.get(0).payload().values().get("episodeId"), h.events.get(2).payload().values().get("episodeId"));
    }
  }

  @Test void simpleRecoveryRequiresKnownFalse() throws Exception {
    String simple = example().replace("\"recovery\": \"cool\",", "");
    try (var h = new Harness(simple)) {
      h.row(0, 90);
      h.row(70, null);
      h.row(120, 83);
      h.row(150, null);
      assertEquals(List.of(60L, 150L), times(h));
      assertEquals(new BooleanValue(false), h.status(U).get("active"));
    }
  }

  @Test void pointAlarmEvaluatesOnlyActualInputsAndFailedOutputDoesNotCommit() throws Exception {
    try (var h = new Harness(immediate().replace("INTERVAL", "POINT"))) {
      h.row(0, 85);
      var before = h.frames.get(U);
      var high = evaluate(h.condition, reading(U, 10, 86, 2, 11, "AB"));
      var failure = assertThrows(IllegalStateException.class, () -> h.callbacks.onEvent(before,
          new ManagedCallbacks.Observation(10000, null, null), h.operator, high,
          (port, value) -> { throw new IllegalStateException("OUTPUT_FAILED"); }));
      assertEquals("OUTPUT_FAILED", failure.getMessage());
      assertEquals(new BooleanValue(false), h.status(U).get("active"));
      h.input(U, high);
      h.input(U, high);
      assertTrue(h.frames.get(U).timers().isEmpty());
      h.input(U, evaluate(h.condition, reading(U, 60, null, 3, 61, "AB")));
      assertEquals(new BooleanValue(true), h.status(U).get("active"));
      h.input(U, evaluate(h.condition, reading(U, 70, 80, 4, 71, "AB")));
      assertEquals(List.of(10L, 70L), times(h));
    }
  }

  private static InputEvent change(InputEvent original, Map<String, PublicValue> add, RecordChange change) {
    var event = original.event();
    var fields = new TreeMap<>(event.payload().values());
    fields.putAll(add);
    return new InputEvent("in", new EventRecord(event.eventId(), new OutputRecord(KIND, event.entityKey(),
        event.eventTime(), new ObjectValue(fields), event.quality(), change), Map.of()));
  }

  private static void conflict(Harness h, int at, int revision) {
    var value = evaluate(h.condition, reading(U, at, 90, revision, at + 120, "D1.D2"));
    h.input(U, change(value, Map.of("condition_cool", new TextValue("TRUE"),
        "conditionConflict", new TextValue("hot/cool")), value.event().change()));
  }

  @Test void dynamicConflictCancelsBothDirectionsAndRedeliveryCannotExtend() throws Exception {
    try (var h = new Harness(example())) {
      h.row(0, 90);
      conflict(h, 40, 2);
      assertFalse(h.status(U).containsKey("conditionSince"));
      assertEquals(new TextValue("CONDITION_CONFLICT"), h.status(U).get("reason"));
      var hot = evaluate(h.condition, reading(U, 50, 90, 3, 120, "D1.D2"));
      h.input(U, hot);
      var first = h.action(U);
      h.input(U, evaluate(h.condition, reading(U, 50, 90, 3, 300, "D1.D2")));
      assertEquals(first, h.action(U));
      assertEquals(new TimestampValue(120, 0), h.status(U).get("validUntil"));
      h.advance(U, 110);
      var active = h.status(U).get("episodeId");
      h.input(U, evaluate(h.condition, reading(U, 115, 79, 4, 220, "D1.D2")));
      conflict(h, 116, 5);
      h.advance(U, 160);
      assertFalse(h.status(U).containsKey("conditionSince"));
      assertEquals(active, h.status(U).get("episodeId"));
      assertEquals(List.of("ALARM_CONFLICT", "ALARM_CONFLICT"), h.diagnostics);
      assertEquals(List.of(110L), times(h));
    }
  }

  @Test void incompatibleRuleCannotCloseOriginalEpisode() throws Exception {
    try (var old = new Harness(example());
         var incompatible = new Harness(example().replace(": 30", ": 0"));
         var compatible = new Harness(example().replace("\"ruleVersion\": \"1\"", "\"ruleVersion\": \"2\""));
         var other = new Harness(example().replace("high-temperature", "another"))) {
      old.row(0, 90);
      old.advance(U, 60);
      var episode = old.status(U).get("episodeId");
      incompatible.frames.putAll(old.frames);
      var error = assertThrows(IllegalStateException.class, () -> incompatible.row(80, 79));
      assertEquals("ALARM_ACTIVE_VERSION_BLOCKED", error.getMessage());
      assertEquals(old.frames, incompatible.frames);
      assertTrue(incompatible.events.isEmpty());
      other.row(0, 90);
      other.advance(U, 60);
      assertNotEquals(episode, other.status(U).get("episodeId"));

      old.row(80, 79);
      compatible.frames.putAll(old.frames);
      compatible.advance(U, 110);
      assertEquals(episode, compatible.events.get(0).payload().values().get("episodeId"));
      assertEquals(new TextValue("2"), compatible.events.get(0).payload().values().get("ruleVersion"));
      old.advance(U, 110);
      assertEquals(old.events.get(1).payload().values().get("eventId"),
          compatible.events.get(0).payload().values().get("eventId"));
    }
  }

  @Test void finalWindowHasNoImpliedDuration() throws Exception {
    var condition = condition().outputContracts().get("out");
    var fields = new TreeMap<>(condition.fields());
    fields.put("windowStart", new EventContract.Field(TIMESTAMP, true, null, null));
    fields.put("windowEnd", new EventContract.Field(TIMESTAMP, true, null, null));
    fields.put("windowRevision", new EventContract.Field(STRING, true, null, null));
    fields.put("windowFinal", new EventContract.Field(BOOLEAN, true, null, null));
    var input = new EventContract(condition.contractId(), condition.recordKinds(), fields, condition.keySemantics(),
        condition.timeSemantics(), new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND),
        List.of(), true), condition.qualityCodes());
    var alarm = new SustainedAlarm();
    try (var h = new Harness(alarm, plan(alarm, immediate().replace("INTERVAL", "FINAL_WINDOW"), input))) {
      Integer[] temperatures = {90, 83, 90, null, 90, 79};
      for (int i = 0; i < temperatures.length; i++) {
        int end = Math.max(i, 1) * 60;
        var row = evaluate(h.condition, reading(U, end, temperatures[i], i + 1, end + 1, "AB"));
        h.input(U, change(row, Map.of("windowStart", new TimestampValue(end - 60, 0),
            "windowEnd", new TimestampValue(end, 0), "windowRevision", new TextValue("2"),
            "windowFinal", new BooleanValue(i > 0)), new RecordChange.Append()));
      }
      assertEquals(List.of(120L, 300L), times(h));
      assertEquals(new TimestampValue(60, 0), h.events.get(0).payload().values().get("windowStart"));
      assertEquals(List.of("ALARM_WINDOW_NOT_FINAL"), h.diagnostics);
    }
  }

  @Test void planningRejectsIncompleteEvidence() throws Exception {
    var alarm = new SustainedAlarm();
    for (var json : List.of(example().replace(": 30", ": -1"), example().replace(": 60", ": 0.5"),
        example().replace("INTERVAL", "POINT"), example().replace("INTERVAL", "FINAL_WINDOW"),
        example().replace("cool", "hot"))) {
      var config = new ConfigView(new ConfigurationJsonCodec().canonicalize(json).value());
      assertFalse(alarm.validateConfig(config).valid());
    }
    var full = condition().outputContracts().get("out");
    var routes = plan(new ConditionRoute(), Files.readString(Path.of("../condition-routing/package/condition-route.example.json")), full);
    var wanted = plan(alarm, example(), full).portShape().require("in").requirement();
    for (var branch : routes.outputContracts().values()) {
      assertEquals("EVENT_INCOMPATIBLE", PlanningContractChecks.compare(wanted, branch).code());
      assertFalse(plan(alarm, example(), branch).diagnostics().isEmpty());
    }
    for (var name : List.of("membersVersion", "validUntil", "condition_cool")) {
      var fields = new HashMap<>(full.fields());
      fields.remove(name);
      var input = new EventContract(full.contractId(), full.recordKinds(), fields, full.keySemantics(),
          full.timeSemantics(), full.changeSemantics(), full.qualityCodes());
      assertEquals(name, PlanningContractChecks.compare(wanted, input).fieldPath());
      assertEquals("/in/" + name, plan(alarm, example(), input).diagnostics().get(0).location().jsonPointer());
    }
  }
}
