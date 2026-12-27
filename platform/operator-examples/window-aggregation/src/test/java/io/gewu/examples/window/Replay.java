package io.gewu.examples.window;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import static io.gewu.examples.window.Packages.*;
import static io.gewu.examples.window.WindowSpec.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 隔离回调仅模拟已排序事件和已接管的截止。状态、动作代次、编码和作用域由实际 SDK 校验。 */
final class Replay implements ManagedCallbacks.Host {
  static final Path DATA = Path.of("../../build-support/local-integration/pump-samples/v2");
  static final Path EXPECTED = Path.of("../../docs/pump-samples/v2");
  static final Identity RELATION = id("unit-members");
  static final PackageDigest DIGEST = PackageDigest.ofBytes("fixture".getBytes(UTF_8));
  static final RuntimeCommit.Partition PART = new RuntimeCommit.Partition(id("space"), id("run"), id("v2"),
      id("window"), id("p0"));
  static Identity id(String s) { return new Identity(s); }
  static Map<Identity, ResourceSnapshot> roster(String... devices) {
    var members = new TreeMap<String, PublicValue>();
    for (String device : devices) members.put(device, new Int32Value(1));
    var snapshot = new ResourceSnapshot(RELATION, ResourceSnapshot.Kind.RELATION,
        PackageDigest.ofBytes(String.join(",", devices).getBytes(UTF_8)),
        new ObjectValue(Map.of("group", new TextValue("U01"), "members", new ObjectValue(members))), Set.of("readMembers"));
    return Map.of(RELATION, snapshot);
  }

  static final Map<Identity, ResourceSnapshot> REL = roster("P101", "P102");

  static InputContracts inputs(EventContract input) {
    return new InputContracts(Map.of("in", List.of(new InputContracts.Binding(id("edge"), id("source"), "out", input))));
  }

  static ConfigView config(String extra, boolean group) {
    String json = """
        {"field":"temperature","window":{"timeSource":"SAMPLE","alignment":"FIXED","startMillis":"0",
          "endMillis":"10000","metric":"HELD","unit":"℃"},"observedFromMillis":0,"policy":"TIMELY"}
        """;
    var raw = new ConfigurationJsonCodec().canonicalize(json).value();
    var fields = new TreeMap<>(raw.values());
    if (group) fields.put("relation", new TextValue(RELATION.value()));
    fields.putAll(new ConfigurationJsonCodec().canonicalize("{" + extra + "}").value().values());
    return new ConfigView(new ObjectValue(fields));
  }

  static ResolvedNode resolve(ConfigView config, WindowPlan planner, Map<Identity, ResourceSnapshot> resources) {
    var context = new ResolveContext(id(planner.group ? "associate" : "aggregate"), new Revision("1"), resources,
        CAPS, new ResolveContext.Binding(DIGEST, "gewu.test.window", DIGEST));
    var spec = read(config, planner.group);
    return planner.resolve(context, config, inputs(planner.group ? WindowPlan.result(spec, false) : WindowPlan.readings(spec)));
  }

  final List<OutputRecord> results = new ArrayList<>();
  final ResolvedNode node;
  final OperatorFactory factory;
  final Map<Identity, ResourceSnapshot> resources;
  final String key;
  ManagedCallbacks callbacks;
  ManagedFrame frame;
  Operator operator;

  Replay(String extra, String key) {
    this(resolve(config(extra, false), new WindowStatistics(), Map.of()), new WindowStatistics(), Map.of(), key);
  }

  static Replay group(String extra) {
    return new Replay(resolve(config(extra, true), new SameWindow(), REL), new SameWindow(), REL, "U01");
  }

  Replay(ResolvedNode node, OperatorFactory factory, Map<Identity, ResourceSnapshot> resources, String key) {
    this.node = node;
    this.factory = factory;
    this.resources = resources;
    this.key = key;
    recover();
    frame = callbacks.empty(new RuntimeCommit.BusinessKey(node.requirements().partition().keyDomain(), id(key)));
  }

  void recover() {
    if (operator != null) operator.close();
    callbacks = new ManagedCallbacks(PART, node, CAPS, resources, this);
    operator = factory.create(node, callbacks.context());
    operator.open();
  }

  static OutputRecord reading(String key, String sample, long at, Integer value, Long until) {
    var fields = new TreeMap<String, PublicValue>();
    fields.put("sampleId", new TextValue(sample));
    fields.put("value", value == null ? NullValue.INSTANCE : new DecimalValue(BigDecimal.valueOf(value).setScale(6)));
    if (until != null) fields.put("validUntil", new Int64Value(until));
    return new OutputRecord("windowReading", new TextValue(key),
        new TimestampValue(Math.floorDiv(at, 1000), Math.floorMod(at, 1000) * 1000000),
        new ObjectValue(fields), new Quality(Set.of(value == null ? "BAD" : "GOOD"), null, List.of()),
        new RecordChange.Append());
  }

  void sample(String sample, long at, Integer value, long until) {
    send(reading(key, sample, at, value, read(node.canonicalConfig(), false).held() ? until : null));
  }

  void send(OutputRecord record) {
    var input = new InputEvent("in", new EventRecord(id("delivery"), record, Map.of()));
    frame = callbacks.onEvent(frame, new ManagedCallbacks.Observation(0, null, null), operator, input, this::collect);
  }

  void advance(long millis) {
    var time = new ManagedCallbacks.Observation(millis, null, millis);
    while (!frame.timers().isEmpty()) {
      var action = frame.timers().values().iterator().next().action();
      if (action.dueMillis() > millis) break;
      frame = callbacks.onTimer(frame, time, (TimerAwareV2) operator, action, this::collect);
    }
  }

  private void collect(String port, OutputRecord record) {
    new EventRecordJsonCodec().requireContract(new EventRecord(id("output"), record, Map.of()),
        node.outputContracts().get(port));
    results.add(record);
  }

  static void assertMean(OutputRecord record, String expected) {
    var value = record.payload().values().get("mean");
    if (expected == null) assertSame(NullValue.INSTANCE, value);
    else assertEquals(new BigDecimal(expected).setScale(18), ((DecimalValue) value).value());
  }

  @Override public long encodedBytes(PublicValue value, ValueType schema) {
    var codec = new PublicValueJsonCodec();
    return (schema == null ? codec.encodeTagged(value) : codec.encodeCanonical(value, schema)).getBytes(UTF_8).length;
  }

  @Override public RuntimeWindow windowFor(long time, Identity key) { throw new AssertionError(); }
  @Override public void diagnose(Diagnostic diagnostic) { fail(diagnostic.message()); }
}
