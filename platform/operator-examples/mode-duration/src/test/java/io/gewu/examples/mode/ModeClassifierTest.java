package io.gewu.examples.mode;

import static io.gewu.examples.mode.ModeOperator.millis;
import static io.gewu.examples.mode.ModeOperator.timestamp;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ModeClassifierTest {
  private static final Identity DEVICE = new Identity("E1");
  private static final Identity CALENDAR_ID = new Identity("test-calendar");
  private static final PackageDigest PACKAGE = PackageDigest.ofBytes(new byte[] {1});

  @Test void sameTimeHighestRevisionWinsAndAtExpiryReplacementDoesNotEmitUnknown() {
    var runtime = new Host();
    var classifier = runtime.instance();
    var effects = new ArrayList<OutputRecord>();
    var output = capture(effects);
    classifier.onEvent(snapshot(10_000, 1, false, false), output);
    classifier.onEvent(snapshot(0, 2, false, false), output);
    classifier.onEvent(snapshot(10_000, 3, false, true), output);
    runtime.advance(classifier, 10_000, output);
    assertEquals(List.of("0:IDLE"), transitions(effects));

    classifier.close();
    classifier = runtime.instance();
    runtime.advance(classifier, 25_000, output);
    classifier.onEvent(snapshot(25_000, 4, true, true), output);
    runtime.advance(classifier, 60_000, output);
    assertEquals(List.of("0:IDLE", "10000:RUNNING", "25000:FAULT", "40000:UNKNOWN"), transitions(effects));
    assertEquals(List.of("1", "2", "3", "4"), effects.stream()
        .map(row -> ((RecordChange.Upsert) row.change()).revision().value()).toList());
  }

  @Test void missingSnapshotFieldMeansUnknownAndNoInitialBaselineIsInvented() {
    var runtime = new Host();
    var classifier = runtime.instance();
    var effects = new ArrayList<OutputRecord>();
    var output = capture(effects);
    runtime.advance(classifier, 10_000, output);
    assertTrue(effects.isEmpty());

    classifier.onEvent(snapshot(10_000, 1, false, true), output);
    classifier.onEvent(snapshot(20_000, 2, null, true), output);
    runtime.advance(classifier, 60_000, output);
    assertEquals(List.of("10000:RUNNING", "20000:UNKNOWN"), transitions(effects));
  }

  private static List<String> transitions(List<OutputRecord> outputs) {
    return outputs.stream().map(row -> millis(row.eventTime()) + ":" + ModeOperator.text(row.payload(), "mode")).toList();
  }

  private static InputEvent snapshot(long time, long revision, Boolean fault, boolean motor) {
    var now = timestamp(time);
    var payload = new ObjectValue(Map.of("effectiveTime", now, "fault",
        fault == null ? NullValue.INSTANCE : new BooleanValue(fault), "motorOn", new BooleanValue(motor)));
    return new InputEvent("in", new EventRecord(new Identity("snapshot-" + revision),
        new OutputRecord("equipmentStatus", new TextValue(DEVICE.value()), now, payload,
            new Quality(Set.of("GOOD"), null, List.of()),
            new RecordChange.Upsert(DEVICE, new Revision(Long.toString(revision)))), Map.of()));
  }

  private static OutputCollector capture(List<OutputRecord> effects) {
    return (port, value) -> { assertEquals("out", port); effects.add(value); };
  }

  private static final class Host implements OperatorContext, OperatorContext.CallbackView, StateAccess, TimerAccess {
    private record Address(StateDescriptor descriptor, PublicValue namespace) {}
    private final Map<Address, PublicValue> stored = new HashMap<>();
    private final ResolvedNode node;
    private final Map<Identity, ResourceSnapshot> resources;
    private TimerEvent scheduled;
    private long generation;
    private TimestampValue published;

    Host() {
      var calendar = new ObjectValue(Map.of("zoneId", new TextValue("Asia/Shanghai"), "periods",
          new ListValue(List.of(new ObjectValue(Map.of("periodId", new TextValue("minute"),
              "startMillis", new Int64Value(0), "endMillis", new Int64Value(60_000)))))));
      resources = Map.of(CALENDAR_ID, new ResourceSnapshot(CALENDAR_ID, ResourceSnapshot.Kind.CALENDAR,
          FixedCalendar.read(calendar).contentDigest(), calendar, Set.of("read")));
      var config = new ConfigView(new ObjectValue(Map.of("analysisStartMillis", new Int64Value(0),
          "analysisEndMillis", new Int64Value(60_000), "validityMillis", new Int64Value(15_000),
          "coverageDomain", new TextValue("mode"), "calendarId", new TextValue(CALENDAR_ID.value()))));
      var context = new ResolveContext(new Identity("classifier"), new Revision("1"), resources, Set.of())
          .withBinding(new ResolveContext.Binding(PACKAGE, "test.mode-classifier", PACKAGE));
      var input = new InputContracts(Map.of("in", List.of(new InputContracts.Binding(
          new Identity("input"), new Identity("source"), "out", ModeContracts.SNAPSHOT))));
      node = new ModeClassifier.Planner().resolve(context, config, input);
    }

    Operator instance() {
      var operator = new ModeClassifier.Factory().create(node, this);
      operator.open();
      return operator;
    }

    void advance(Operator operator, long watermark, OutputCollector output) {
      while (scheduled != null && millis(scheduled.dueTime()) <= watermark) {
        var taken = scheduled;
        scheduled = null;
        ((TimerAware) operator).onTimer(taken, output);
      }
      published = timestamp(watermark);
      ((WatermarkAware) operator).onWatermark(new WatermarkEvent(ModePlanner.PROFILE, published, false, null, null), output);
    }

    @Override public Identity nodeId() { return node.nodeId(); }
    @Override public Identity runScope() { return new Identity("scope"); }
    @Override public PackageDigest packageDigest() { return PACKAGE; }
    @Override public ConfigView config() { return node.canonicalConfig(); }
    @Override public StateAccess state() { return this; }
    @Override public TimerAccess timers() { return this; }
    @Override public Map<Identity, ResourceSnapshot> resources() { return resources; }
    @Override public void diagnose(Diagnostic diagnostic) { fail(diagnostic.message()); }
    @Override public CallbackView current() { return this; }
    @Override public PublicValue businessKey() { return new TextValue(DEVICE.value()); }
    @Override public Identity keyDomain() { return new Identity("devices"); }
    @Override public Kind kind() { return Kind.EVENT; }
    @Override public TimestampValue processingTime() { return timestamp(0); }
    @Override public TimestampValue watermark() { return published; }

    @Override public void register(Identity timer, TimestampValue when, PublicValue data) {
      scheduled = new TimerEvent(timer, when, ++generation, 1, data);
    }
    @Override public void cancel(Identity timer) { scheduled = null; }
    @Override public ValueState value(StateDescriptor descriptor) { return value(descriptor, null); }
    @Override public MapState map(StateDescriptor descriptor) { throw new UnsupportedOperationException(); }
    @Override public ListState list(StateDescriptor descriptor) { throw new UnsupportedOperationException(); }

    private ValueState value(StateDescriptor descriptor, PublicValue namespace) {
      var address = new Address(descriptor, namespace);
      return new ValueState() {
        @Override public FieldValue read() {
          var previous = stored.get(address);
          return previous == null ? FieldValue.missing() : FieldValue.of(previous);
        }
        @Override public void update(PublicValue value) { stored.put(address, value); }
        @Override public void clear() { stored.remove(address); }
        @Override public ValueState inNamespace(PublicValue name) { return value(descriptor, name); }
      };
    }
  }
}
