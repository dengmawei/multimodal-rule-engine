package io.gewu.examples.change;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.util.*;
import static io.gewu.examples.change.Measurements.*;
import static io.gewu.examples.change.PackageTestSupport.*;
import static io.gewu.platform.contracts.IntervalCoverageContract.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 只驱动 SDK 的候选工作集。用公开编码检查状态大小，显式区分输入、进度和恢复。 */
final class TestHost implements ManagedCallbacks.Host {
  static final Set<String> AVAILABLE = Set.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1", TOKEN);
  static final Identity SCOPE = id("workshop");
  static final AssetResourceRef REF = new AssetResourceRef(id("plant"), AssetResourceRef.Kind.METERING_SCOPE,
      SCOPE, new Revision("1"));
  static final String TIME = """
      {"field":"temperature","unit":"℃","maxGapMillis":120000}
      """;
  static final String METER = """
      {"field":"reading","unit":"kWh","maxGapMillis":86400000,"spaceId":"plant","scopeId":"workshop",
       "scopeVersion":"1","direction":"IMPORT","multiplierOwner":"SOURCE",
       "continuity":"DECLARED_NO_WRAP","modulus":"NONE"}
      """;
  static final String PAIR = METER.replace("DECLARED_NO_WRAP", "SOURCE_PAIR").replace("NONE", "1000");
  static final PackageDigest DIGEST = PackageDigest.ofBytes(new byte[]{1});
  private final PublicValueJsonCodec codec = new PublicValueJsonCodec();
  final List<OutputRecord> results = new ArrayList<>();
  final List<Diagnostic> diagnostics = new ArrayList<>();
  final ResolvedNode node;
  final OperatorFactory factory;
  final Map<Identity, ResourceSnapshot> resources;
  final boolean counter;
  String device;
  ManagedCallbacks callbacks;
  Operator operator;
  ManagedFrame frame;
  Long watermark;

  static Identity id(String name) { return new Identity(name); }

  static Map<Identity, ResourceSnapshot> resources(String json) {
    var codec = new MeteringResourceJsonCodec();
    var scope = codec.readScope(json, REF, new AssetResourceRef.ReadScope(REF.spaceId(), Set.of(REF)));
    var body = codec.writeScope(scope);
    return Map.of(SCOPE, new ResourceSnapshot(SCOPE, ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
        PackageDigest.ofBytes(body.getBytes(UTF_8)), new ConfigurationJsonCodec().canonicalize(body).value(),
        Set.of("read")));
  }

  static Map<Identity, ResourceSnapshot> scope(String owner, String factor) {
    var points = List.of("P101", "M01").stream().map(key -> new MeteringScope.Point(id(key),
        MeteringScope.Direction.IMPORT, "kWh", MeteringScope.MultiplierOwner.valueOf(owner),
        new BigDecimal(factor), Set.of(id(key)), true, Set.of())).toList();
    return resources(new MeteringResourceJsonCodec().writeScope(
        new MeteringScope(REF, 0, 2_000_000_000_000L, points)));
  }

  static InputContracts inputs(EventContract contract) {
    return new InputContracts(Map.of("in", List.of(new InputContracts.Binding(id("edge"), id("input"), "out", contract))));
  }

  static ResolvedNode resolve(boolean meter, String json, Map<Identity, ResourceSnapshot> resources) {
    var config = new ConfigurationJsonCodec().canonicalize(json);
    var planner = meter ? new MeterDelta.Planner() : new TimeChange.Planner();
    var context = new ResolveContext(id("node"), new Revision("1"), resources, AVAILABLE,
        new ResolveContext.Binding(DIGEST, "test.change", config.fingerprint()));
    return planner.resolve(context, new ConfigView(config.value()), inputs(input(meter, meter ? "kWh" : "℃")));
  }

  static TestHost meter(String config) {
    var resources = scope("SOURCE", "10");
    return new TestHost(resolve(true, config, resources), new MeterDelta.Factory(), resources, "P101");
  }

  static TestHost instant() {
    return new TestHost(resolve(false, TIME, Map.of()), new TimeChange.Factory(), Map.of(), "P101");
  }

  TestHost(ResolvedNode node, OperatorFactory factory, Map<Identity, ResourceSnapshot> resources, String device) {
    this.node = node;
    this.factory = factory;
    this.resources = resources;
    this.device = device;
    counter = matches(node.outputContracts().get("out"));
    recover();
    frame = empty(device);
  }

  ManagedFrame empty(String key) {
    return callbacks.empty(new BusinessKey(id("devices"), id(key)));
  }

  void recover() {
    if (operator != null) operator.close();
    if (frame != null) {
      // 只借用已核验的归属与登记元数据。基准、未封闭读数及动作载荷从公有值重新解码。
      var states = new HashMap<ManagedFrame.Cell, PublicValue>();
      frame.states().forEach((cell, value) -> states.put(cell, codec.decodeTagged(codec.encodeTagged(value))));
      var timers = new HashMap<ManagedFrame.Slot, ManagedFrame.Registration>();
      frame.timers().forEach((slot, registration) -> timers.put(slot,
          new ManagedFrame.Registration(registration.action(), codec.decodeTagged(codec.encodeTagged(registration.payload())))));
      frame = new ManagedFrame(frame.owner(), states, timers, frame.lastGeneration());
    }
    var partition = new Partition(id("plant"), id("run"), id("v1"), id("stage"), id("p0"));
    callbacks = new ManagedCallbacks(partition, node, AVAILABLE, resources, this);
    operator = factory.create(node, callbacks.context());
    operator.open();
  }

  @Override public long encodedBytes(PublicValue value, ValueType schema) {
    String encoded = schema == null ? codec.encodeTagged(value) : codec.encodeCanonical(value, schema);
    assertEquals(value, schema == null ? codec.decodeTagged(encoded) : codec.decodeStored(encoded, schema));
    return encoded.getBytes(UTF_8).length;
  }

  @Override public RuntimeWindow windowFor(long eventMillis, Identity branch) { throw new AssertionError(); }
  @Override public void diagnose(Diagnostic diagnostic) { diagnostics.add(diagnostic); }

  InputEvent sample(long at, String value, String generation, String previous, Long wraps, String terminal) {
    var fields = new HashMap<String, PublicValue>();
    fields.put("field", text(counter ? "reading" : "temperature"));
    fields.put("sampleId", text("s" + at));
    fields.put("measured", new BooleanValue(true));
    fields.put("value", value == null ? NullValue.INSTANCE : decimal(new BigDecimal(value)));
    if (counter) {
      fields.put("generation", generation == null ? NullValue.INSTANCE : text(generation));
      fields.put("previousSample", previous == null ? NullValue.INSTANCE : text(previous));
      fields.put("rollovers", wraps == null ? NullValue.INSTANCE : new Int64Value(wraps));
      fields.put("oldTerminal", terminal == null ? NullValue.INSTANCE : decimal(new BigDecimal(terminal)));
    }
    var record = output(counter ? "counterReading" : "instantReading", text(device), at,
        fields, value == null ? "BAD" : "GOOD");
    return new InputEvent("in", new EventRecord(id("event-" + at), record, Map.of()));
  }

  void send(long at, String value) { send(sample(at, value, null, null, null, null)); }

  void send(InputEvent input) {
    frame = callbacks.onEvent(frame, new ManagedCallbacks.Observation(999999999, watermark, null),
        operator, input, this::collect);
  }

  private void collect(String port, OutputRecord record) {
    assertEquals("out", port);
    var fields = node.outputContracts().get(port).fieldsFor(record.recordKind());
    assertEquals(fields.keySet(), record.payload().values().keySet());
    fields.forEach((name, field) -> encodedBytes(record.payload().values().get(name), field.type()));
    if (counter) read(new EventRecord(id("out"), record, Map.of()));
    results.add(record);
  }

  void advance(long target) {
    var clock = new ManagedCallbacks.Observation(999999999, watermark, target);
    while (!frame.timers().isEmpty()) {
      var action = frame.timers().values().iterator().next().action();
      var next = callbacks.onTimer(frame, clock, (TimerAwareV2) operator, action, this::collect);
      if (next == frame) break;
      frame = next;
    }
    watermark = target;
  }

  List<QuantityInterval> intervals() {
    return results.stream().filter(r -> r.recordKind().equals(QUANTITY_INTERVAL))
        .map(r -> (QuantityInterval) read(new EventRecord(id("out"), r, Map.of()))).toList();
  }

  void assertAmounts(String... expected) {
    assertEquals(Arrays.asList(expected), intervals().stream()
        .map(q -> q.quantity() == null ? q.reason() : q.quantity().stripTrailingZeros().toPlainString()).toList());
    assertEquals(2 * expected.length, results.size());
    assertEquals(intervals().size(), intervals().stream().map(QuantityInterval::intervalId).distinct().count());
    if (expected.length == 0) return;
    var prefix = new Prefix(intervals().get(0).start(), intervals().get(expected.length - 1).end());
    for (int i = 0; i < results.size(); i++) {
      prefix = prefix.accept(read(new EventRecord(id("out"), results.get(i), Map.of())));
      if (i % 2 == 1) assertEquals(prefix.explainedThrough(), prefix.closedThrough());
    }
    assertEquals(prefix.horizon(), prefix.closedThrough());
  }
}
