package io.gewu.examples.grid;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.sdk.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class GridAlignmentTest {
  private static final long ORIGIN = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
  private static final PackageDigest DIGEST = PackageDigest.ofBytes(new byte[]{1});
  private static final Identity PROFILE = new Identity("grid-alignment-event-time-ms-v1");
  private static final Identity RELATION = new Identity("rel-a");
  private static final Map<Identity, ResourceSnapshot> RESOURCES = Map.of(RELATION,
      new ResourceSnapshot(RELATION, ResourceSnapshot.Kind.RELATION, DIGEST, new ObjectValue(Map.of(
          "groups", new ObjectValue(Map.of("G1", new ListValue(List.of(new TextValue("D1"), new TextValue("D2"))))))),
          Set.of("read")));

  @Test void fixedQaFixturePreservesGridTimesAnchorsAndSyntheticRatio() {
    var flow = new Flow(10_000, 40_000);
    flow.d1();
    flow.sample("d2-t20", "D2", 20_000, 24, "GOOD");
    flow.sample("d2-t0", "D2", 0, 20, "GOOD");
    flow.sample("d2-at-end", "D2", 40_000, 900, "GOOD");
    flow.complete(true);

    assertEquals(List.of("15", "16", "19", "20"), flow.means());
    assertEquals(List.of(0, 1, 0, 1), flow.syntheticCounts());
    assertEquals(List.of(0L, 10_000L, 20_000L, 30_000L), flow.gridTimes());
    assertEquals(List.of("ORIGINAL", "HOLD", "ORIGINAL", "HOLD"), flow.d2Statuses());
    assertEquals(List.of("d2-t0", "d2-t0", "d2-t20", "d2-t20"), flow.d2Anchors());
    assertEquals(8, flow.slots.size());

    var codec = new EventRecordJsonCodec();
    var taggedResult = new EventRecord(new Identity("captured"), flow.results.get(1), Map.of());
    codec.requireContract(taggedResult, GridRecords.METRIC);
    var wire = codec.encode(taggedResult);
    var decoded = codec.decode(wire);
    codec.requireContract(decoded, GridRecords.METRIC);
    assertEquals(wire, codec.encode(decoded));
  }

  @Test void absentMemberAndExpiredOriginalAnchorStayExplicitAfterRestart() {
    var flow = new Flow(10_000, 40_000);
    flow.d1();
    flow.sample("d2-t0", "D2", 0, 20, "GOOD");
    flow.sample("d2-off-grid", "D2", 5_000, 99, "GOOD");
    flow.sample("d2-bad-t20", "D2", 20_000, 900, "BAD");
    flow.advance("D2", 15_000);
    flow.restartStateful();
    flow.complete(false);
    assertEquals(Arrays.asList("15", "16", null, null), flow.means());
    assertEquals(List.of("ORIGINAL", "HOLD", "MISSING", "MISSING"), flow.d2Statuses());
    assertEquals("BAD_MEASUREMENT", field(flow.d2Slots().skip(2).findFirst().orElseThrow(), "reason"));

    var absent = new Flow(10_000, 40_000);
    absent.d1();
    absent.advance("D1", 40_000);
    assertTrue(absent.results.isEmpty());
    absent.complete(true);
    assertEquals(Arrays.asList(null, null, null, null), absent.means());
    assertEquals(Collections.nCopies(4, "MISSING"), absent.d2Statuses());
  }

  @Test void exactAnchorExpiryAndSameTimeDecisionAreDeterministic() {
    var flow = new Flow(5_000, 20_000);
    flow.sample("a", "D2", 0, 10, "GOOD");
    flow.sample("z", "D2", 0, 20, "GOOD");
    flow.sample("m", "D2", 0, 50, "GOOD");
    assertThrows(IllegalArgumentException.class, () -> flow.sample("z", "D2", 0, 21, "GOOD"));
    flow.complete(true);
    assertEquals(List.of("ORIGINAL", "HOLD", "HOLD", "MISSING"), flow.d2Statuses());
    assertEquals(Arrays.asList("z", "z", "z", null), flow.d2Anchors());
  }

  @Test void joinRejectsAnInputFromAnotherGridEvenWhenTheShapeIsTheSame() {
    var flow = new Flow(10_000, 40_000);
    flow.d1();
    flow.advance("D1", 1_000);
    var fields = new HashMap<>(flow.related.get(0).payload().values());
    fields.put("gridId", new TextValue("other-grid"));
    var original = flow.related.get(0);
    var wrong = new OutputRecord(original.recordKind(), original.entityKey(), original.eventTime(),
        new ObjectValue(fields), original.quality(), original.change());
    assertThrows(IllegalArgumentException.class, () -> flow.join.event("wrong-grid", wrong, (port, out) -> fail()));
  }

  @Test void terminalSlotBudgetSupportsMaximumLengthIdentities() {
    String device = "D" + "x".repeat(127);
    String gridId = "G" + "y".repeat(127);
    String sourceId = "S" + "z".repeat(127);
    var plan = new GridDefinition(gridId, ORIGIN, 1, ORIGIN, ORIGIN + 16);
    var codec = new EventRecordJsonCodec();
    int bytes = 0;
    for (long at = plan.start(); at < plan.end(); at = plan.following(at)) {
      var time = GridRecords.time(at);
      var fields = Map.<String, PublicValue>of("slotId", new TextValue(GridRecords.id("slot", gridId, device, at)),
          "gridId", new TextValue(gridId), "deviceId", new TextValue(device), "gridTime", time,
          "slotQuality", new TextValue("ORIGINAL"), "value", new DecimalValue(new BigDecimal("9999999999999999.99")),
          "anchorId", new TextValue(sourceId), "anchorTime", time, "reason", NullValue.INSTANCE);
      var emitted = GridRecords.output(GridRecords.SLOT, device, time, fields, "ORIGINAL", List.of(new Identity(sourceId)));
      var event = new EventRecord(new Identity("effect-" + "a".repeat(64)), emitted, Map.of("trigger", new Identity(sourceId)));
      codec.requireContract(event, GridRecords.SLOT);
      bytes += codec.encode(event).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }
    assertTrue(bytes < 32_768);
    assertThrows(IllegalArgumentException.class, () -> new GridDefinition(gridId, ORIGIN, 1, ORIGIN, ORIGIN + 17));
  }

  private static final class Flow {
    final RuntimeStage sample;
    final RuntimeStage fill;
    final RuntimeStage relation;
    final RuntimeStage join;
    final RuntimeStage metric;
    final List<OutputRecord> slots = new ArrayList<>();
    final List<OutputRecord> related = new ArrayList<>();
    final List<OutputRecord> results = new ArrayList<>();
    final long end;

    Flow(long step, long end) {
      this.end = end;
      var config = new ConfigView(new ObjectValue(Map.of("gridId", new TextValue("qa-grid"),
          "originMillis", new Int64Value(ORIGIN), "startMillis", new Int64Value(ORIGIN),
          "stepMillis", new Int64Value(step), "endMillis", new Int64Value(ORIGIN + end),
          "relationId", new TextValue(RELATION.value()))));
      sample = new RuntimeStage("sample", new GridSample.Planner(), new GridSample.Factory(), config, GridRecords.MEASUREMENT);
      fill = new RuntimeStage("fill", new GapFill.Planner(), new GapFill.Factory(), config, GridRecords.SLOT);
      relation = new RuntimeStage("relation", new GridRelation.Planner(), new GridRelation.Factory(), config, GridRecords.FILLED);
      join = new RuntimeStage("join", new AlignedJoin.Planner(), new AlignedJoin.Factory(), config, GridRecords.RELATED);
      metric = new RuntimeStage("metric", new GridMetric.Planner(), new GridMetric.Factory(), new ConfigView(new ObjectValue(Map.of())),
          GridRecords.GROUP_POINT);
    }

    void d1() {
      sample("d1-t0", "D1", 0, 10, "GOOD");
      sample("d1-t10", "D1", 10_000, 12, "GOOD");
      sample("d1-t20", "D1", 20_000, 14, "GOOD");
      sample("d1-t30", "D1", 30_000, 16, "GOOD");
    }

    void sample(String id, String device, long at, int value, String quality) {
      sample.event(id, new OutputRecord("measurement", new TextValue(device), time(at),
          new ObjectValue(Map.of("value", new DecimalValue(BigDecimal.valueOf(value).setScale(2)))),
          new Quality(Set.of(quality), null, List.of()), new RecordChange.Append()), (port, out) -> fail());
    }

    void advance(String device, long at) {
      sample.advance(device, at, false, end, this::slot);
    }

    void complete(boolean withWatermark) {
      if (withWatermark) {
        advance("D1", end);
        advance("D2", end);
      }
      sample.advance("D1", end + 1, true, end, this::slot);
      sample.advance("D2", end + 1, true, end, this::slot);
    }

    void restartStateful() {
      sample.restart();
      fill.restart();
      join.restart();
    }

    void slot(String port, OutputRecord slot) {
      fill.event(field(slot, "slotId"), slot, (fillPort, filled) -> {
        slots.add(filled);
        relation.event(field(filled, "slotId"), filled, (relationPort, routed) -> {
          related.add(routed);
          join.event(field(routed, "slotId"), routed, (joinPort, joined) ->
              metric.event(field(joined, "resultId"), joined, (metricPort, result) -> results.add(result)));
        });
      });
    }

    List<String> means() {
      return results.stream().map(record -> {
        var mean = record.payload().values().get("meanTemperature");
        return mean instanceof DecimalValue value ? value.value().stripTrailingZeros().toPlainString() : null;
      }).toList();
    }

    List<Integer> syntheticCounts() { return results.stream().map(record ->
        ((Int32Value) record.payload().values().get("syntheticMembers")).value()).toList(); }

    List<Long> gridTimes() { return results.stream().map(record ->
        ((TimestampValue) record.payload().values().get("gridTime")).instant().toEpochMilli() - ORIGIN).toList(); }

    List<String> d2Statuses() { return d2Slots().map(record -> field(record, "slotQuality")).toList(); }

    List<String> d2Anchors() { return d2Slots().map(record -> field(record, "anchorId")).toList(); }

    private java.util.stream.Stream<OutputRecord> d2Slots() {
      return slots.stream().filter(record -> record.entityKey().equals(new TextValue("D2")));
    }
  }

  private static final class RuntimeStage implements OperatorContext {
    private final OperatorFactory factory;
    private final ResolvedNode node;
    private final Map<Cell, PublicValue> cells = new HashMap<>();
    private final Map<PublicValue, TimestampValue> watermarks = new HashMap<>();
    private PublicValue key;
    private Kind kind;
    private Operator instance;

    RuntimeStage(String id, OperatorPlanner planner, OperatorFactory factory, ConfigView config, EventContract input) {
      this.factory = factory;
      var resolve = new ResolveContext(new Identity(id), new Revision("1"), RESOURCES, Set.of(),
          new ResolveContext.Binding(DIGEST, "test." + id, DIGEST));
      assertTrue(planner.validateConfig(config).diagnostics().isEmpty());
      var binding = new InputContracts.Binding(new Identity("edge"), new Identity("source"), "out", input);
      node = planner.resolve(resolve, config, new InputContracts(Map.of("in", List.of(binding))));
      restart();
    }

    void restart() {
      if (instance != null) instance.close();
      instance = factory.create(node, this);
      instance.open();
    }

    void event(String id, OutputRecord event, OutputCollector output) {
      key = event.entityKey();
      kind = Kind.EVENT;
      instance.onEvent(new InputEvent("in", new EventRecord(new Identity(id), event, Map.of())), output);
    }

    void advance(String member, long at, boolean end, long horizon, OutputCollector output) {
      key = new TextValue(member);
      kind = end ? Kind.INPUT_END : Kind.WATERMARK;
      var published = watermarks.get(key);
      ((WatermarkAware) instance).onWatermark(new WatermarkEvent(PROFILE, end ? published : time(at), end,
          end ? time(horizon) : null, end ? time(at) : null), output);
      if (!end) watermarks.put(key, time(at));
    }

    @Override public Identity nodeId() { return node.nodeId(); }
    @Override public Identity runScope() { return new Identity("scope"); }
    @Override public PackageDigest packageDigest() { return DIGEST; }
    @Override public ConfigView config() { return node.canonicalConfig(); }
    @Override public Map<Identity, ResourceSnapshot> resources() { return RESOURCES; }
    @Override public void diagnose(Diagnostic diagnostic) { fail(diagnostic.toString()); }

    @Override public CallbackView current() {
      return new CallbackView() {
        @Override public PublicValue businessKey() { return key; }
        @Override public Identity keyDomain() { return node.requirements().partition().keyDomain(); }
        @Override public Kind kind() { return kind; }
        @Override public TimestampValue processingTime() { return time(0); }
        @Override public TimestampValue watermark() { return watermarks.get(key); }
      };
    }

    @Override public StateAccess state() {
      return new StateAccess() {
        @Override public ValueState value(StateDescriptor descriptor) {
          assertTrue(node.stateDescriptors().contains(descriptor));
          return handle(descriptor, null);
        }
        @Override public MapState map(StateDescriptor descriptor) { throw new UnsupportedOperationException(); }
        @Override public ListState list(StateDescriptor descriptor) { throw new UnsupportedOperationException(); }
      };
    }

    private StateAccess.ValueState handle(StateDescriptor descriptor, PublicValue namespace) {
      var cell = new Cell(key, descriptor.stateName(), namespace);
      return new StateAccess.ValueState() {
        @Override public FieldValue read() {
          return cells.containsKey(cell) ? FieldValue.of(cells.get(cell)) : FieldValue.missing();
        }
        @Override public void update(PublicValue value) { cells.put(cell, value); }
        @Override public void clear() { cells.remove(cell); }
        @Override public StateAccess.ValueState inNamespace(PublicValue value) {
          assertNotNull(descriptor.namespaceSchema());
          return handle(descriptor, value);
        }
      };
    }

    private record Cell(PublicValue key, String name, PublicValue namespace) {}
  }

  private static String field(OutputRecord record, String key) {
    return record.payload().values().get(key) instanceof TextValue text ? text.value() : null;
  }

  private static TimestampValue time(long offset) {
    var instant = Instant.ofEpochMilli(ORIGIN + offset);
    return new TimestampValue(instant.getEpochSecond(), instant.getNano());
  }
}
