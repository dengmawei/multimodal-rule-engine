package io.gewu.examples.eventcount;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.examples.eventcount.Samples.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class EventCountTest implements ManagedCallbacks.Host {
  private static final Partition PARTITION = new Partition(new Identity("plant"), new Identity("run"),
      new Identity("release"), new Identity("stage"), new Identity("p0"));
  private final PublicValueJsonCodec codec = new PublicValueJsonCodec();
  private final List<Diagnostic> diagnostics = new ArrayList<>();
  private final List<OutputRecord> results = new ArrayList<>();
  private long width = HOUR;
  private Long progress;
  private ManagedCallbacks callbacks;
  private ManagedFrame frame;
  private Operator counter;
  private ResolvedNode node;

  @Override public long encodedBytes(PublicValue value, ValueType schema) {
    var encoded = schema == null ? codec.encodeTagged(value) : codec.encodeCanonical(value, schema);
    assertEquals(value, schema == null ? codec.decodeTagged(encoded) : codec.decodeStored(encoded, schema));
    return encoded.getBytes(UTF_8).length;
  }

  @Override public RuntimeWindow windowFor(long time, Identity branch) {
    long start = START + Math.floorDiv(time - START, width) * width;
    return new RuntimeWindow(2, branch, start, start + width, RuntimeWindow.Policy.STRICT,
        RuntimeWindow.ProgressSource.VERIFIED_MARKER, null, null);
  }

  @Override public void diagnose(Diagnostic diagnostic) { diagnostics.add(diagnostic); }

  private void start(String config) {
    open(resolve(config, input()), new EventCount());
  }

  private void open(ResolvedNode resolved, OperatorFactory factory) {
    node = resolved;
    callbacks = new ManagedCallbacks(PARTITION, node, node.requiredCapabilities(), Map.of(), this);
    counter = factory.create(node, callbacks.context());
    counter.open();
    if (frame == null) frame = callbacks.empty(new BusinessKey(new Identity("groups"), GROUP));
  }

  private void accept(InputEvent input) {
    frame = callbacks.onEvent(frame, new ManagedCallbacks.Observation(START, progress, null),
        counter, input, (p, v) -> fail("只允许最终发布"));
  }

  private void advance(long at) {
    var clock = new ManagedCallbacks.Observation(at, progress, at);
    while (true) {
      var due = frame.timers().values().stream().map(ManagedFrame.Registration::action)
          .filter(a -> a.dueMillis() <= at).min(Comparator.comparingLong(Action::dueMillis));
      if (due.isEmpty()) break;
      frame = callbacks.onTimer(frame, clock, (TimerAwareV2) counter, due.get(), (p, v) -> {
        assertEquals("out", p);
        CODEC.requireContract(new EventRecord(new Identity("check"), v, Map.of()), node.outputContracts().get(p));
        results.add(v);
      });
      assertSame(frame, callbacks.onTimer(frame, clock, (TimerAwareV2) counter, due.get(),
          (p, v) -> fail("重复唤醒")));
    }
    progress = at;
  }

  // 精确归档重开前，把状态值与定时载荷实际编码后再解码。分区接管测试另见 Worker 探针。
  private PublicValue roundTrip(PublicValue value) { return codec.decodeTagged(codec.encodeTagged(value)); }

  void replay(ResolvedNode resolved, OperatorFactory first, OperatorFactory replacement, String source,
              long period) throws Exception {
    width = period;
    open(resolved, first);
    int inputs = 0;
    for (var sample : samples(source)) {
      if (sample.input() == null) {
        advance(sample.at());
        assertEquals((sample.at() - START) / period, results.size());
        continue;
      }
      accept(sample.input());
      if (++inputs == 2) {
        counter.close();
        var values = new HashMap<ManagedFrame.Cell, PublicValue>();
        frame.states().forEach((key, value) -> values.put(key, roundTrip(value)));
        var timers = new HashMap<ManagedFrame.Slot, ManagedFrame.Registration>();
        frame.timers().forEach((slot, r) -> timers.put(slot, new ManagedFrame.Registration(r.action(), roundTrip(r.payload()))));
        frame = new ManagedFrame(frame.owner(), values, timers, frame.lastGeneration());
        open(resolved, replacement);
      }
    }
    assertEquals(10, inputs);
    assertTrue(diagnostics.isEmpty());
    if (period == HOUR) {
      compare(results.get(0), 0, 3600);
      compare(results.get(1), 3600, 7200);
    } else compare(results.get(0), 0, 7200);
    assertFalse(frame.states().isEmpty());
    advance(START + 3 * HOUR);
    assertTrue(frame.states().isEmpty());
    assertTrue(frame.timers().isEmpty());
    counter.close();
  }

  private InputEvent trigger(String id, String object) {
    return event("record-" + id, START, id, "episode", object, "TRIGGERED");
  }

  private void field(int index, String key, Object value) {
    var actual = results.get(index).payload().values().get(key);
    if (value instanceof Integer n) assertEquals(new Int64Value(n), actual, key);
    else if (value instanceof String s) assertEquals(new TextValue(s), actual, key);
    else assertEquals(value, actual, key);
  }

  @Test void sameInstantDifferentActionsScopesAndCollisionPairs() throws Exception {
    start(example());
    var first = trigger("Aa", "D1");
    accept(first);
    accept(trigger("BB", "D1"));
    accept(event("other", START, "R", "episode", "D1", "RECOVERED"));
    accept(change(first, "producerId", new TextValue("other")));
    accept(change(first, "scopeId", new TextValue("other")));
    advance(START + HOUR);
    field(0, "unique", 5);
    field(0, "triggers", 4);
    field(0, "recoveries", 1);
    field(0, "pumps", 1);
    field(0, "transitions", 5);
  }

  @Test void conflictRetainsFirstContributionAndCannotReopenFinalWindow() throws Exception {
    start(example());
    var first = trigger("E", "D1");
    accept(first);
    accept(trigger("E", "D2"));
    accept(change(first, "transition", new TextValue("RECOVERED")));
    accept(first);
    advance(START + HOUR);
    field(0, "triggers", 1);
    field(0, "pumps", 1);
    field(0, "conflicts", 2);
    field(0, "duplicates", 1);
    field(0, "recoveries", NullValue.INSTANCE);
    field(0, "triggersStatus", "IDENTITY_CONFLICT");
    assertEquals(Set.of("UNKNOWN"), results.get(0).quality().flags());
    assertThrows(IllegalArgumentException.class, () -> accept(first));
    accept(event("newTime", START + HOUR, "E", "episode", "D1", "TRIGGERED"));
    advance(START + 2 * HOUR);
    assertEquals(2, results.size());
    field(1, "unique", 0);
    field(1, "conflicts", 1);
    assertEquals(3, diagnostics.size());
    assertTrue(diagnostics.stream().allMatch(d -> d.code().equals("EVENT_ID_CONFLICT")
        && d.causeRef().endsWith("fleetE")));
    assertTrue(frame.states().isEmpty());
  }

  @Test void missingObjectAndUnknownConditionOnlyAffectTheirOwnItems() throws Exception {
    var config = example().replace("\"field\":\"transitions\"", "\"field\":\"transitions\",\"condition\":\"hot\"");
    var source = input();
    var fields = new TreeMap<>(source.fields());
    fields.put("condition_hot", new EventContract.Field(ValueType.Primitive.STRING, true, null, null));
    open(resolve(config, new EventContract(source.contractId(), source.recordKinds(), fields, source.keySemantics(),
        source.timeSemantics(), source.changeSemantics(), source.qualityCodes())), new EventCount());
    accept(change(trigger("E", null), "condition_hot", new TextValue("UNKNOWN")));
    advance(START + HOUR);
    field(0, "triggers", 1);
    field(0, "triggersStatus", "COMPLETE");
    field(0, "recoveries", 0);
    field(0, "pumps", NullValue.INSTANCE);
    field(0, "pumpsStatus", "MISSING_OBJECT");
    field(0, "transitionsStatus", "UNKNOWN_CONDITION");
    field(0, "transitions", NullValue.INSTANCE);
  }

  private void rejects(InputEvent input, String code) {
    var before = frame;
    assertEquals(code, assertThrows(IllegalStateException.class, () -> accept(input)).getMessage());
    assertSame(before, frame);
    assertTrue(results.isEmpty());
  }

  @Test void objectOverflowDoesNotConsumeInputOrDowngradeToEstimate() throws Exception {
    start(example().replace("\"maxObjects\":8", "\"maxObjects\":1"));
    accept(trigger("E1", "D1"));
    rejects(trigger("E2", "D2"), "EVENT_OBJECT_LIMIT");
    rejects(trigger("E2", "D2"), "EVENT_OBJECT_LIMIT");
    accept(trigger("E3", "D1"));
    advance(START + HOUR);
    field(0, "inputs", 2);
    field(0, "pumps", 1);
  }

  @Test void identityLimitSurvivesWindowBoundaryUntilExpiry() throws Exception {
    start(example().replace("\"maxEvents\":32", "\"maxEvents\":1"));
    accept(trigger("E1", "D1"));
    accept(trigger("E1", "D1"));
    rejects(trigger("E2", "D2"), "MANAGED_MAP_LIMIT");
    advance(START + HOUR);
    field(0, "unique", 1);
    results.clear();
    rejects(event("p", START + HOUR, "E2", "episode", "D2", "RECOVERED"), "MANAGED_MAP_LIMIT");
    advance(START + 2 * HOUR);
    assertTrue(frame.states().isEmpty());
    assertTrue(results.isEmpty());
    accept(event("p2", START + 2 * HOUR, "E2", "episode", "D2", "RECOVERED"));
    advance(START + 3 * HOUR);
    field(0, "recoveries", 1);
  }

  @Test void byteBudgetFailsBeforeEntryLimit() throws Exception {
    start(example());
    var error = assertThrows(IllegalStateException.class, () -> {
      for (int i = 0; i < 32; i++)
        accept(event("r" + i, START, "e".repeat(125) + i, "a".repeat(128), "o".repeat(128), "TRIGGERED"));
    });
    assertEquals("MANAGED_STATE_BYTES_EXCEEDED", error.getMessage());
    assertTrue(results.isEmpty());
  }

  @Test void rejectsUnsupportedConfigAndInput() throws Exception {
    for (var entry : Map.of("STRICT", "TIMELY", "FIXED", "SLIDING", "DISTINCT", "APPROXIMATE",
        "recoveries", "triggers", "pumps", "inputs", "maxEvents\":32", "maxEvents\":65").entrySet()) {
      var json = example().replace(entry.getKey(), entry.getValue());
      assertFalse(new EventCount().validateConfig(new ConfigView(new ConfigurationJsonCodec().canonicalize(json).value())).valid());
    }
    var source = input();
    var change = new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.UPSERT), List.of("groupId"), true);
    var upsert = new EventContract(source.contractId(), source.recordKinds(), source.fields(), source.keySemantics(),
        source.timeSemantics(), change, source.qualityCodes());
    assertEquals("/in", resolve(example(), upsert).diagnostics().get(0).location().jsonPointer());
    start(example());
    var first = trigger("E1", "D1");
    for (var field : List.of("eventId", "scopeId", "producerId", "groupId", "effectiveTime"))
      assertThrows(IllegalArgumentException.class, () -> accept(change(first, field, new TextValue(" "))));
    width = HOUR * 2;
    assertThrows(IllegalArgumentException.class, () -> accept(first));
    assertTrue(frame.states().isEmpty());
  }

  @Test void stableScopeAndGroupSurviveInterleavedKeysWithoutLeakingState() throws Exception {
    start(example());
    var first = trigger("E1", "D1");
    accept(first);
    var groupOne = frame;

    var other = new Identity("U02");
    frame = callbacks.empty(new BusinessKey(new Identity("groups"), other));
    assertThrows(IllegalArgumentException.class, () -> accept(first));
    var key = new TextValue(other.value());
    var source = change(first, "groupId", key).event();
    var output = new OutputRecord(source.recordKind(), key, source.eventTime(), source.payload(),
        source.quality(), source.change());
    accept(new InputEvent("in", new EventRecord(new Identity("other"), output, Map.of())));
    advance(START + HOUR);
    field(0, "groupId", "U02");
    field(0, "unique", 1);

    frame = groupOne;
    progress = null;
    accept(first);
    advance(START + HOUR);
    field(1, "groupId", "U01");
    field(1, "unique", 1);
    field(1, "duplicates", 1);
  }

  @Test void originalConflictEvidenceIsRetainedAndLateHistoryCannotReenterAfterCleanup() throws Exception {
    start(example());
    var first = trigger("E1", "D1");
    accept(first);
    accept(change(first, "episodeId", new TextValue("different")));
    var evidence = (ListValue) frame.states().get(new ManagedFrame.Cell(node.stateDescriptors().get(0), null));
    var pair = (ObjectValue) ((ObjectValue) evidence.values().get(0)).values().get("value");
    assertEquals(new TextValue("episode"), ((ObjectValue) pair.values().get("original")).values().get("episode"));
    assertEquals(new TextValue("different"), ((ObjectValue) pair.values().get("conflict")).values().get("episode"));
    advance(START + 2 * HOUR);
    assertTrue(frame.states().isEmpty());
    assertEquals("EVENT_BEHIND_PROGRESS", assertThrows(IllegalArgumentException.class,
        () -> accept(first)).getMessage());
    assertTrue(frame.states().isEmpty());
  }
}
