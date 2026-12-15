package io.gewu.platform.worker.host;

import io.gewu.examples.periodaggregate.PeriodAggregateFactory;
import io.gewu.examples.periodaggregate.PeriodAggregatePlanner;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.json.ManifestJsonCodec;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.ExecutionFrame.OutputKind;
import io.gewu.platform.plan.ExecutionRound;
import io.gewu.platform.plan.ExecutionRound.Binding;
import io.gewu.platform.plan.ExecutionRound.Control;
import io.gewu.platform.plan.ExecutionRound.Input;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.plan.ExecutionRound.LanePosition;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.sdk.ConfigView;
import io.gewu.platform.sdk.InputContracts;
import io.gewu.platform.sdk.NodeRequirements;
import io.gewu.platform.sdk.ResolveContext;
import io.gewu.platform.sdk.ResolvedNode;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PeriodAggregateTest {
  private static final Identity SCOPE = new Identity("scope");
  private static final Identity STAGE = new Identity("stage");
  private static final PackageDigest DIGEST = PackageDigest.ofBytes(new byte[]{1});
  private static final AppendEventJsonCodec CODEC = new AppendEventJsonCodec();

  @Test
  void twoDevicesEmitFullAndPartialWindowsWithTheConfirmedSampleValues() throws Exception {
    var planner = new PeriodAggregatePlanner();
    var config = new ConfigView(new ObjectValue(Map.of("windowOriginMillis", new DecimalValue(BigDecimal.ZERO))));
    assertTrue(planner.validateConfig(config).valid());
    var resolved = resolved(planner, config);
    assertTrue(resolved.requirements().time().boundedEndRequired());
    assertEquals(1, resolved.stateDescriptors().size());
    assertFalse(resolved.requiredCapabilities().contains("CONTINUOUS_POINT_INPUT_V1"));

    try (var runner = new TimeOperatorRunner(SCOPE, resolved, "in", inputContract(), new PeriodAggregateFactory())) {
      var d1 = new Device("D1", runner);
      var d2 = new Device("D2", runner);
      d1.data("e1", 0, 20); d2.data("e2", 0, 10);
      d1.data("e3", 10_000, 30); d1.data("e4", 20_000, 22); d1.data("e5", 20_000, 24);
      d2.data("e6", 59_999, 14); d1.data("e8", 60_000, 40);

      assertResult(d1.watermark(), 4, "96.00", "24.00", 0, 60_000, 60_000, "GOOD");
      assertResult(d2.watermark(), 2, "24.00", "12.00", 0, 60_000, 60_000, "GOOD");
      d1.data("e10", 70_000, 44); d2.data("e11", 80_000, 18);
      assertResult(d1.finish(), 2, "84.00", "42.00", 60_000, 90_000, 120_000, "PARTIAL_TIME_RANGE");
      assertResult(d2.finish(), 1, "18.00", "18.00", 60_000, 90_000, 120_000, "PARTIAL_TIME_RANGE");
    }
  }

  @Test
  void continuousWindowsUseBoundedTimerNamesAndDoNotFinalizeOnEnd() throws Exception {
    var planner = new PeriodAggregatePlanner();
    var config = new ConfigView(new ObjectValue(Map.of("inputMode", new TextValue("CONTINUOUS"))));
    assertTrue(planner.validateConfig(config).valid());
    var invalid = new ConfigView(new ObjectValue(Map.of("inputMode", new TextValue("FOREVER"))));
    assertEquals("/inputMode", planner.validateConfig(invalid).diagnostics().get(0).location().jsonPointer());
    var resolved = resolved(planner, config);
    assertFalse(resolved.requirements().time().boundedEndRequired());
    assertTrue(resolved.requiredCapabilities().contains("CONTINUOUS_POINT_INPUT_V1"));
    assertEquals(2, resolved.stateDescriptors().size());

    try (var runner = new TimeOperatorRunner(SCOPE, resolved, "in", inputContract(), new PeriodAggregateFactory())) {
      var device = new Device("D1", runner);
      // 超过宿主 256 个 timer 名称槽，连续按 W 关闭窗口并复用一个已结算的名称。
      for (int index = 0; index < 300; index++) {
        long start = index * 60_000L;
        device.data("sample-" + index, start, 20);
        assertTrue(new ManagedTimerService(device.state.timers()).nextDue(time(start)).isEmpty());
        var fired = device.watermark(start + 60_000, "watermark-" + index);
        assertResult(fired, 1, "20.00", "20.00", start, start + 60_000, start + 60_000, "GOOD");
        assertEquals("minute-slot-0", fired.round().timer().timerName().value());
        assertEquals(index + 1L, fired.round().timer().generation());
        assertTrue(device.state.values().isEmpty());
      }
      assertEquals(1, device.state.timers().slots().size());
      var withoutWatermark = new Device("D2", runner);
      withoutWatermark.data("still-open", 60_000, 20);
      assertThrows(IllegalStateException.class, withoutWatermark::finish);
    }
  }

  @Test
  void continuousOverlappingWindowsUseDistinctSlotsUntilTheOldestCloses() throws Exception {
    var config = new ConfigView(new ObjectValue(Map.of("inputMode", new TextValue("CONTINUOUS"))));
    var resolved = resolved(new PeriodAggregatePlanner(), config);
    try (var runner = new TimeOperatorRunner(SCOPE, resolved, "in", inputContract(), new PeriodAggregateFactory())) {
      var device = new Device("D1", runner);
      device.data("start", 0, 20);
      device.data("future", 120_000, 30);
      var first = device.watermark(60_000, "w1");
      assertEquals("minute-slot-0", first.round().timer().timerName().value());
      device.data("middle", 60_000, 25);
      var middle = device.watermark(120_000, "w2");
      assertEquals("minute-slot-0", middle.round().timer().timerName().value());
      assertEquals(2, middle.round().timer().generation());
      var future = device.watermark(180_000, "w3");
      assertEquals("minute-slot-1", future.round().timer().timerName().value());
      assertEquals(1, future.round().timer().generation());
      assertResult(future, 1, "30.00", "30.00", 120_000, 180_000, 180_000, "GOOD");
    }
  }

  private static ResolvedNode resolved(PeriodAggregatePlanner planner, ConfigView config) throws Exception {
    var context = new ResolveContext(new Identity("aggregate"), new Revision("1"), Map.of(),
        Set.of("PORT_DISCOVERY_V1", "CONTINUOUS_POINT_INPUT_V1"),
        new ResolveContext.Binding(DIGEST, "gewu.industrial.period-temperature", DIGEST));
    var raw = planner.resolve(context, config, new InputContracts(Map.of()));
    var manifest = new ManifestJsonCodec().read(Files.readString(
        Path.of("../operator-examples/period-aggregate/package/manifest.json")));
    var capabilities = new HashSet<>(raw.requiredCapabilities());
    capabilities.addAll(ManifestCapabilityRegistry.deploymentRequirements(manifest));
    return new ResolvedNode(raw.nodeId(), raw.operatorType(), raw.packageDigest(), raw.canonicalConfig(),
        raw.configFingerprint(), raw.portShape(), raw.outputContracts(), raw.stateDescriptors(), raw.requirements(),
        raw.fixedDependencies(), capabilities, raw.diagnostics());
  }

  private static EventContract inputContract() {
    var keys = new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key"));
    return new EventContract(new Identity("point-temperature"), Set.of("measurement"),
        Map.of("value", new EventContract.Field(new ValueType.DecimalType(18, 2), true, "Cel", null)), keys,
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true), Set.of("GOOD", "BAD"));
  }

  private static void assertResult(ExecutionFrame frame, long count, String sum, String average, long start,
      long end, long nominalEnd, String quality) {
    var effects = frame.outputs().stream().filter(output -> output.kind() == OutputKind.DATA).toList();
    assertEquals(1, effects.size());
    var output = CODEC.decode(effects.get(0).eventPayload());
    var payload = output.payload().values();
    assertEquals(new Int64Value(count), payload.get("count"));
    assertEquals(new DecimalValue(new BigDecimal(sum)), payload.get("sum"));
    assertEquals(new DecimalValue(new BigDecimal(average)), payload.get("avg"));
    assertEquals(time(start), payload.get("start"));
    assertEquals(time(end), payload.get("end"));
    assertEquals(time(nominalEnd), payload.get("nominalEnd"));
    assertEquals(time(end), output.eventTime());
    assertEquals(Set.of(quality), output.quality().flags());
  }

  private static TimestampValue time(long millis) {
    var instant = Instant.ofEpochMilli(millis);
    return new TimestampValue(instant.getEpochSecond(), instant.getNano());
  }

  private static final class Device {
    private final TextValue key;
    private final Binding binding;
    private final TimeOperatorRunner runner;
    private TimeOperatorRunner.Snapshot state = TimeOperatorRunner.Snapshot.empty();
    private long sequence;

    Device(String device, TimeOperatorRunner runner) {
      this.key = new TextValue(device);
      this.runner = runner;
      var unit = new Identity(InitialUnitPreparation.Unit.keyedUnitId(SCOPE.value(), STAGE.value(), "devices",
          SampleState.key("devices", key)));
      binding = new Binding(new Identity("run"), SCOPE, STAGE, unit, new Identity("branch-" + device), 1,
          new Identity("permit-" + device), DIGEST, NodeRequirements.Time.POINT_EVENT_TIME_MS_V1);
    }

    void data(String id, long millis, long value) {
      var event = new EventRecord(new Identity(id),
          new OutputRecord("measurement", key, time(millis), new ObjectValue(Map.of("value",
              new DecimalValue(BigDecimal.valueOf(value).setScale(2)))), new Quality(Set.of("GOOD"), null, List.of()),
              new RecordChange.Append()), Map.of());
      assertTrue(input(Kind.DATA, id, null, CODEC.encode(event), null, null).outputs().isEmpty());
    }

    ExecutionFrame watermark() {
      return watermark(60_000, "w");
    }

    ExecutionFrame watermark(long millis, String id) {
      var target = time(millis);
      input(Kind.WATERMARK, id, target, null, target, null);
      control(Kind.WATERMARK_CALLBACK, id, target, null);
      var timer = new ManagedTimerService(state.timers()).nextDue(target).orElseThrow();
      var result = apply(ExecutionRound.timer(binding, ++sequence, state.head(), target, timer), null, null);
      control(Kind.PUBLISH_WATERMARK, id, target, null);
      return result;
    }

    ExecutionFrame finish() {
      var target = time(90_000);
      input(Kind.INPUT_END, "end", null, null, target, target);
      var frame = control(Kind.FINALIZE, "end", target, target);
      assertTrue(frame.progress().finalized());
      assertEquals(OutputKind.INPUT_END, frame.outputs().get(1).kind());
      assertTrue(new ManagedTimerService(state.timers()).nextDue(time(180_000)).isEmpty());
      return frame;
    }

    private ExecutionFrame input(Kind kind, String id, TimestampValue watermark, String payload,
        TimestampValue target, TimestampValue terminal) {
      long index = ++sequence;
      var position = new LanePosition(new Identity("p0"), 1, index, new Identity("lane"), index);
      var round = ExecutionRound.input(binding, index, state.head(), time(index),
          new Input(kind, position, new Identity(id), watermark, payload));
      return apply(round, target, terminal);
    }

    private ExecutionFrame control(Kind kind, String id, TimestampValue target, TimestampValue terminal) {
      return apply(ExecutionRound.control(binding, ++sequence, state.head(), target,
          new Control(kind, new Identity(id), target, terminal)), null, null);
    }

    private ExecutionFrame apply(ExecutionRound round, TimestampValue target, TimestampValue terminal) {
      var frame = runner.execute(binding, key, round, state, target, List.of(), terminal);
      state = state.apply(frame);
      return frame;
    }
  }
}
