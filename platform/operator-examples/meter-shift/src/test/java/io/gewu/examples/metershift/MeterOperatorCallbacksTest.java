package io.gewu.examples.metershift;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.gewu.examples.metershift.MeterRecords.*;
import static org.junit.jupiter.api.Assertions.*;

class MeterOperatorCallbacksTest {
  private static final String ZONE = "Asia/Shanghai";
  private static final long START = at("07:50");
  private static final long H = at("16:00");
  private static final long MINUTE = 60_000;
  private static final Identity CALENDAR_ID = new Identity("shift-calendar");
  private static final Identity DEVICE = new Identity("M1");
  private static final PackageDigest PACKAGE = PackageDigest.ofBytes(new byte[0]);
  private static final ConfigView EMPTY = new ConfigView(object(Map.of()));
  private static final Map<String, PublicValue> SCOPE = Map.of("analysisStartMillis", new Int64Value(START),
      "analysisEndMillis", new Int64Value(H), "coverageDomain", text("meter-energy"), "calendarId", text(CALENDAR_ID.value()));

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void outOfOrderInputsAndHReadingRequireWrapEvidenceForKnownQuantity(boolean hasWrapProof) {
    var scenario = new Scenario();
    scenario.read("08:20", "2", "2", null);
    scenario.read("08:30", "6", "2", 0);
    scenario.read("07:50", "990", "1", 0);
    scenario.read("08:00", "998", "1", 0);
    scenario.read("08:10", hasWrapProof ? "5" : "999", "1", hasWrapProof ? 1 : null);
    for (int following = 1; following <= 15; following++) {
      long time = at("08:30") + 30 * MINUTE * following;
      scenario.read(time, Integer.toString(6 + Math.min(following, 14)), "2", 0);
    }
    assertTrue(scenario.intervalEvents.isEmpty());

    // 一个 W 足以排空 19 个前置时间点和 36 条输出，每次定时器独立处理一对基线。
    scenario.watermark(H);
    assertEquals(1, scenario.reports.size());
    assertEquals(new BigDecimal("8.000000"), amount(scenario.reports.get(0).payload(), "knownQuantity"));
    assertEquals(0, number(scenario.reports.get(0).payload(), "unknownMillis"));
    assertEquals(1, list(scenario.reports.get(0).payload(), "outsideReport").size());
    assertEquals(time(at("15:30")), scenario.coverage());
    assertTrue(scenario.intervalEvents.stream().allMatch(event -> event.eventTime().equals(time(H))));

    scenario.finish();
    assertEquals(time(H), scenario.coverage());
    assertEquals(time(H + 1), scenario.intervalEvents.get(scenario.intervalEvents.size() - 1).eventTime());
    if (hasWrapProof) {
      scenario.assertSecond("25.000000", 10, "RESET_MISSING_OLD_ENDPOINT");
    } else {
      scenario.assertSecond("18.000000", 20, "AMBIGUOUS_WRAP", "RESET_MISSING_OLD_ENDPOINT");
      assertTrue(scenario.errors.isEmpty(), "缺少连续性证明与坏值拒绝是不同的责任");
    }
  }

  @Test void missingEndReadingAddsExplicitTailAfterRestartAndRetainsKnownQuantity() {
    var scenario = new Scenario();
    scenario.read("07:50", "990", "1", 0);
    scenario.read("08:00", "998", "1", 0);
    scenario.read("08:10", "5", "1", 1);
    scenario.read("08:20", "2", "2", null);
    scenario.read("08:30", "6", "2", 0);
    for (int following = 1; following <= 14; following++) {
      long time = at("08:30") + 30 * MINUTE * following;
      scenario.read(time, Integer.toString(6 + following), "2", 0);
    }
    scenario.read("15:50", "20", "2", 0);
    scenario.watermark(H);
    scenario.reopenOperators();

    scenario.finish();

    assertEquals(time(H), scenario.coverage());
    scenario.assertSecond("25.000000", 20, "RESET_MISSING_OLD_ENDPOINT", "MISSING_END_READING");
  }

  @Test void watermarkStrictlyAfterHCanSettleTheRightEndpointBeforeEnd() {
    var scenario = new Scenario();
    scenario.read("07:50", "990", "1", 0);
    scenario.read("15:50", "997", "1", 0);
    scenario.read("16:00", "999", "1", 0);

    scenario.watermark(H);
    assertEquals(1, scenario.reports.size());
    scenario.watermark(H + 1);
    assertEquals(2, scenario.reports.size());
    assertEquals("2.000000", amount(scenario.reports.get(1).payload(), "knownQuantity").toPlainString());
    scenario.finish();
    assertEquals(2, scenario.reports.size());
  }

  @Test void exactCrossBoundaryRetainsOriginalAmountAndIdentityAndDoesNotReissueReports() {
    var scenario = new Scenario();
    scenario.read("07:50", "990", "1", 0);
    scenario.read("08:10", "10", "1", 1);
    scenario.watermark(at("08:20"));
    var original = scenario.intervalEvents.get(0);

    scenario.reopenOperators();
    scenario.replay(original.value());
    var changed = new HashMap<>(original.payload().values());
    changed.put("quantity", decimal(new BigDecimal("19")));
    var conflict = output(original.recordKind(), original.entityKey(), original.eventTime(), object(changed), "GOOD");
    assertEquals("INTERVAL_ID_CONTENT_CONFLICT", assertThrows(IllegalArgumentException.class,
        () -> scenario.replay(conflict)).getMessage());

    scenario.finish();

    assertEquals(2, scenario.reports.size());
    for (var report : scenario.reports) {
      assertEquals(0, amount(report.payload(), "knownQuantity").intValueExact());
      var unallocated = (ObjectValue) list(report.payload(), "unallocated").get(0);
      assertEquals(20, amount(unallocated, "quantity").intValueExact());
      assertEquals(original.payload().values().get("intervalId"), unallocated.values().get("intervalId"));
    }
  }

  @Test void noReadingCannotBeReportedAsZeroUsage() {
    var scenario = new Scenario();
    scenario.finish();

    scenario.assertSecond("0.000000", 8 * 60, "MISSING_END_READING");
    assertEquals(time(H), scenario.coverage());
  }

  @Test void invalidAndConflictingMeasurementsCannotBecomeKnownDeltas() {
    var scenario = new Scenario();
    scenario.read("07:50", "990", "1", 0);
    scenario.read("08:00", "-1", "1", 0);
    scenario.read("08:10", "10", "1", 1);
    scenario.read("08:10", "12", "1", 1);
    scenario.watermark(H);
    scenario.finish();

    assertEquals(List.of("INVALID_READING", "CONFLICTING_SAME_TIME_READING"),
        scenario.errors.stream().map(error -> string(error.payload(), "reason")).toList());
    assertTrue(scenario.reports.stream().allMatch(report -> report.payload().values().get("totalQuantity") == NullValue.INSTANCE));
  }

  @Test void unresolvedCalendarDigestOrNonUnionInputIsRejectedAtPlanning() {
    var snapshot = calendar();
    var altered = new ResourceSnapshot(CALENDAR_ID, ResourceSnapshot.Kind.CALENDAR, PACKAGE, snapshot.description(), Set.of("read"));
    assertEquals("INTERVAL_CALENDAR_DIGEST_MISMATCH", assertThrows(IllegalArgumentException.class, () -> resolve(
        new CounterDelta.Planner(), counterConfig(), MeterContracts.CHECKED, Map.of(CALENDAR_ID, altered))).getMessage());
    assertEquals("INTERVAL_COVERAGE_INPUT_CONTRACT_REQUIRED", assertThrows(IllegalArgumentException.class, () -> resolve(
        new IntervalAggregate.Planner(), reportConfig(), MeterContracts.CHECKED, Map.of(CALENDAR_ID, snapshot))).getMessage());
  }

  @Test void coverageRequiresPriorExplanationAndCannotMoveBackwardOrAcrossDomains() {
    var scenario = new Scenario();
    var address = new IntervalCoverageContract.Address(DEVICE, new Identity("meter-energy"));
    var firstEnd = time(at("08:00"));
    var publication = time(at("08:01"));
    var firstBoundary = boundary(new IntervalCoverageContract.CoverageBoundary(address, publication, firstEnd));
    assertEquals("INTERVAL_COVERAGE_WITHOUT_EXPLANATION", assertThrows(IllegalArgumentException.class,
        () -> scenario.replay(firstBoundary)).getMessage());
    assertTrue(scenario.reports.isEmpty());

    scenario.replay(interval(new IntervalCoverageContract.QuantityInterval(address, publication, new Identity("first"),
        time(START), firstEnd, IntervalCoverageContract.Certainty.KNOWN, new BigDecimal("8.000000"), "kWh", null)));
    var otherDomain = new IntervalCoverageContract.Address(DEVICE, new Identity("other-meter-energy"));
    var wrongDomain = boundary(new IntervalCoverageContract.CoverageBoundary(otherDomain, publication, firstEnd));
    assertEquals("INTERVAL_COVERAGE_DOMAIN_MISMATCH", assertThrows(IllegalArgumentException.class,
        () -> scenario.replay(wrongDomain)).getMessage());
    assertTrue(scenario.reports.isEmpty());

    scenario.replay(firstBoundary);
    var rollback = boundary(new IntervalCoverageContract.CoverageBoundary(address, publication, time(at("07:59"))));
    assertEquals("INTERVAL_COVERAGE_WITHOUT_EXPLANATION", assertThrows(IllegalArgumentException.class,
        () -> scenario.replay(rollback)).getMessage());
    scenario.replay(firstBoundary);
    assertEquals(1, scenario.reports.size());
    assertEquals(new BigDecimal("8.000000"), amount(scenario.reports.get(0).payload(), "knownQuantity"));
  }

  private static final class Scenario {
    final ResourceSnapshot snapshot = calendar();
    final ResolvedNode counter = resolve(new CounterDelta.Planner(), counterConfig(), MeterContracts.CHECKED, Map.of(CALENDAR_ID, snapshot));
    final ResolvedNode aggregate =
        resolve(new IntervalAggregate.Planner(), reportConfig(), IntervalCoverageContract.contract(), Map.of(CALENDAR_ID, snapshot));
    final ResolvedNode qualityNode = resolve(new MeterQuality.Planner(), EMPTY, MeterContracts.SOURCE, Map.of());
    final Host counterHost = new Host(counter, Map.of(CALENDAR_ID, snapshot));
    final Host aggregateHost = new Host(aggregate, Map.of(CALENDAR_ID, snapshot));
    final Operator quality = new MeterQuality.Factory().create(qualityNode, new Host(qualityNode, Map.of()));
    final List<EventRecord> intervalEvents = new ArrayList<>();
    final List<OutputRecord> errors = new ArrayList<>();
    final List<OutputRecord> reports = new ArrayList<>();
    Operator counterInstance;
    Operator aggregateInstance;
    long published = Long.MIN_VALUE;
    int ordinal;

    Scenario() { reopenOperators(); }

    void reopenOperators() {
      if (counterInstance != null) counterInstance.close();
      if (aggregateInstance != null) aggregateInstance.close();
      counterInstance = new CounterDelta.Factory().create(counter, counterHost);
      aggregateInstance = new IntervalAggregate.Factory().create(aggregate, aggregateHost);
      counterInstance.open();
      aggregateInstance.open();
    }

    void read(String at, String value, String generation, Integer wraps) {
      read(at(at), value, generation, wraps);
    }

    void read(long at, String value, String generation, Integer wraps) {
      var payload = object(Map.of("value", decimal(new BigDecimal(value)), "generation", text(generation),
          "rollovers", wraps == null ? NullValue.INSTANCE : new Int32Value(wraps)));
      var record = output(MeterContracts.READ_KIND, text(DEVICE.value()), time(at), payload, "GOOD");
      quality.onEvent(event(record), (port, qualified) -> {
        if ("error".equals(port)) errors.add(qualified);
        else counterInstance.onEvent(event(qualified), this::counterOutput);
      });
    }

    void watermark(long watermark) {
      counterHost.target = time(watermark);
      var event = new WatermarkEvent(MeterPlanner.PROFILE, time(watermark), false, null, null);
      ((WatermarkAware) counterInstance).onWatermark(event, this::counterOutput);
      counterHost.drain(watermark, timer -> ((TimerAware) counterInstance).onTimer(timer, this::counterOutput));
      ((WatermarkAware) aggregateInstance).onWatermark(event, this::report);
      published = watermark;
    }

    void finish() {
      long publication = Math.max(H, published + 1);
      counterHost.target = time(publication);
      counterHost.drain(H, timer -> ((TimerAware) counterInstance).onTimer(timer, this::counterOutput));
      var event = new WatermarkEvent(MeterPlanner.PROFILE, published == Long.MIN_VALUE ? null : time(published),
          true, time(H), time(publication));
      ((WatermarkAware) counterInstance).onWatermark(event, this::counterOutput);
      ((WatermarkAware) aggregateInstance).onWatermark(event, this::report);
    }

    TimestampValue coverage() {
      var last = intervalEvents.get(intervalEvents.size() - 1);
      return ((IntervalCoverageContract.CoverageBoundary) IntervalCoverageContract.read(last)).closedThrough();
    }

    void assertSecond(String known, long unknownMinutes, String... reasons) {
      assertEquals(2, reports.size());
      var summary = reports.get(1).payload();
      assertEquals(new BigDecimal(known), amount(summary, "knownQuantity"));
      assertEquals(unknownMinutes * MINUTE, number(summary, "unknownMillis"));
      assertEquals(List.of(reasons), list(summary, "unknownRanges").stream().map(value -> string((ObjectValue) value, "reason")).toList());
      assertEquals(NullValue.INSTANCE, summary.values().get("totalQuantity"));
      assertEquals("PARTIAL", string(summary, "completeness"));
    }

    void replay(OutputRecord record) {
      aggregateInstance.onEvent(event(record), this::report);
    }

    private InputEvent event(OutputRecord record) {
      return new InputEvent("in", new EventRecord(new Identity("event-" + (++ordinal)), record, Map.of()));
    }

    private void counterOutput(String port, OutputRecord record) {
      if ("error".equals(port)) {
        errors.add(record);
      } else {
        var input = event(record);
        intervalEvents.add(input.event());
        aggregateInstance.onEvent(input, this::report);
      }
    }

    private void report(String port, OutputRecord record) { reports.add(record); }
  }

  private static ResolvedNode resolve(MeterPlanner planner, ConfigView config, EventContract input,
      Map<Identity, ResourceSnapshot> resources) {
    var context = new ResolveContext(new Identity("node"), new Revision("1"), resources, Set.of())
        .withBinding(new ResolveContext.Binding(PACKAGE, "test." + planner.getClass().getEnclosingClass().getSimpleName().toLowerCase(),
            PACKAGE));
    var contracts = new InputContracts(Map.of("in",
        List.of(new InputContracts.Binding(new Identity("edge"), new Identity("previous"), "out", input))));
    return planner.resolve(context, config, contracts);
  }

  private static ConfigView counterConfig() {
    var config = new HashMap<>(SCOPE);
    config.put("modulus", new Int32Value(1000));
    config.put("maxGapMillis", new Int64Value(30 * MINUTE));
    return new ConfigView(object(config));
  }

  private static ConfigView reportConfig() {
    var config = new HashMap<>(SCOPE);
    config.put("intervalUnit", text("kWh"));
    return new ConfigView(object(config));
  }

  private static ResourceSnapshot calendar() {
    var descriptor = object(Map.of("zoneId", text(ZONE), "periods", new ListValue(List.of(
        calendarPeriod("first", at("00:00"), at("08:00")), calendarPeriod("second", at("08:00"), H)))));
    return new ResourceSnapshot(CALENDAR_ID, ResourceSnapshot.Kind.CALENDAR,
        FixedCalendar.read(descriptor).contentDigest(), descriptor, Set.of("read"));
  }

  private static PublicValue calendarPeriod(String name, long start, long end) {
    return object(Map.of("periodId", text(name), "startMillis", new Int64Value(start), "endMillis", new Int64Value(end)));
  }

  private static long at(String local) {
    return LocalDate.of(2026, 1, 1).atTime(LocalTime.parse(local)).atZone(ZoneId.of(ZONE)).toInstant().toEpochMilli();
  }

  private static final class Host implements OperatorContext, OperatorContext.CallbackView, StateAccess, TimerAccess {
    private final ResolvedNode node;
    private final Map<Identity, ResourceSnapshot> resources;
    private final Map<Cell, PublicValue> memory = new HashMap<>();
    private TimerEvent scheduled;
    private TimestampValue target;
    private long sequence;

    Host(ResolvedNode node, Map<Identity, ResourceSnapshot> resources) {
      this.node = node;
      this.resources = resources;
    }

    private record Cell(StateDescriptor owner, PublicValue namespace) {}

    void drain(long boundary, Consumer<TimerEvent> consume) {
      while (scheduled != null && millis(scheduled.dueTime()) <= boundary) {
        var tick = scheduled;
        scheduled = null;
        consume.accept(tick);
      }
    }

    @Override public Identity nodeId() { return node.nodeId(); }
    @Override public Identity runScope() { return new Identity("test"); }
    @Override public PackageDigest packageDigest() { return PACKAGE; }
    @Override public ConfigView config() { return node.canonicalConfig(); }
    @Override public StateAccess state() { return this; }
    @Override public TimerAccess timers() { return this; }
    @Override public Map<Identity, ResourceSnapshot> resources() { return resources; }
    @Override public void diagnose(Diagnostic diagnostic) { fail(diagnostic.message()); }
    @Override public CallbackView current() { return this; }
    @Override public PublicValue businessKey() { return text(DEVICE.value()); }
    @Override public Identity keyDomain() { return new Identity("devices"); }
    @Override public Kind kind() { return Kind.EVENT; }
    @Override public TimestampValue processingTime() { return time(0); }
    @Override public TimestampValue watermark() { return null; }
    @Override public TimestampValue targetWatermark() { return target; }
    @Override public void register(Identity timerName, TimestampValue dueTime, PublicValue payload) {
      scheduled = new TimerEvent(timerName, dueTime, ++sequence, 1, payload);
    }
    @Override public void cancel(Identity timerName) { scheduled = null; }
    @Override public ValueState value(StateDescriptor descriptor) { return value(descriptor, null); }
    @Override public MapState map(StateDescriptor descriptor) { throw new UnsupportedOperationException(); }
    @Override public ListState list(StateDescriptor descriptor) { throw new UnsupportedOperationException(); }

    private ValueState value(StateDescriptor descriptor, PublicValue namespace) {
      var cell = new Cell(descriptor, namespace);
      return new ValueState() {
        @Override public FieldValue read() {
          return memory.containsKey(cell) ? FieldValue.of(memory.get(cell)) : FieldValue.missing();
        }
        @Override public void update(PublicValue value) { memory.put(cell, value); }
        @Override public void clear() { memory.remove(cell); }
        @Override public ValueState inNamespace(PublicValue namespace) { return value(descriptor, namespace); }
      };
    }
  }
}
