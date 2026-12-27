package io.gewu.examples.power;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.util.*;
import static io.gewu.examples.power.PowerPlanner.*;
import static io.gewu.examples.power.PackageTestSupport.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 只驱动 SDK 的候选工作集。用公开编码检查状态大小，显式区分输入、进度和恢复。 */
final class TestHost implements ManagedCallbacks.Host {
  static final Set<String> AVAILABLE = Set.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1", TOKEN);
  static final String CONFIG = """
      {"field":"power","direction":"IMPORT","periodMillis":1800000,"offsetMillis":0,"validForMillis":900000}
      """;
  static final PackageDigest DIGEST = PackageDigest.ofBytes(new byte[]{1});
  private final PublicValueJsonCodec codec = new PublicValueJsonCodec();
  final List<OutputRecord> results = new ArrayList<>();
  final List<Diagnostic> diagnostics = new ArrayList<>();
  final ResolvedNode node;
  final OperatorFactory factory;
  ManagedCallbacks callbacks;
  Operator operator;
  ManagedFrame frame;
  Long watermark;

  static Identity id(String name) { return new Identity(name); }

  static InputContracts inputs(EventContract contract) {
    return new InputContracts(Map.of("in", List.of(new InputContracts.Binding(id("edge"), id("input"), "out", contract))));
  }

  static TestHost host(String json) {
    var config = new ConfigurationJsonCodec().canonicalize(json);
    var context = new ResolveContext(id("node"), new Revision("1"), Map.of(), AVAILABLE,
        new ResolveContext.Binding(DIGEST, "gewu.industrial.power-integral", config.fingerprint()));
    var node = new PowerPlanner().resolve(context, new ConfigView(config.value()), inputs(input()));
    return new TestHost(node, new PowerIntegral.Factory());
  }

  TestHost(ResolvedNode node, OperatorFactory factory) {
    this.node = node;
    this.factory = factory;
    recover();
    frame = empty("P101");
  }

  ManagedFrame empty(String key) {
    return callbacks.empty(new BusinessKey(id("devices"), id(key)));
  }

  void recover() {
    if (operator != null) operator.close();
    if (frame != null) {
      // 只借用已核验的归属与登记元数据。积分状态及动作载荷从公有值重新解码。
      var states = new HashMap<ManagedFrame.Cell, PublicValue>();
      frame.states().forEach((cell, value) -> states.put(cell, codec.decodeTagged(codec.encodeTagged(value))));
      var timers = new HashMap<ManagedFrame.Slot, ManagedFrame.Registration>();
      frame.timers().forEach((slot, registration) -> timers.put(slot,
          new ManagedFrame.Registration(registration.action(), codec.decodeTagged(codec.encodeTagged(registration.payload())))));
      frame = new ManagedFrame(frame.owner(), states, timers, frame.lastGeneration());
    }
    var partition = new Partition(id("plant"), id("run"), id("v1"), id("stage"), id("p0"));
    callbacks = new ManagedCallbacks(partition, node, AVAILABLE, Map.of(), this);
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

  static InputEvent sample(long at, String value, String sample, String address, boolean measured) {
    var payload = Map.<String, PublicValue>of("field", text("power"), "measured", new BooleanValue(measured),
        "sampleId", text(sample), "value", value == null ? NullValue.INSTANCE : decimal(new BigDecimal(value)));
    var record = output("instantReading", text("P101"), at, payload, value == null ? "BAD" : "GOOD");
    return new InputEvent("in", new EventRecord(id(address), record, Map.of()));
  }

  void send(long at, String value) { send(sample(at, value, "s" + at, "event-" + at, true)); }

  void send(InputEvent input) {
    frame = callbacks.onEvent(frame, new ManagedCallbacks.Observation(999999999, watermark, null),
        operator, input, this::collect);
  }

  private void collect(String port, OutputRecord record) {
    assertEquals("out", port);
    var fields = node.outputContracts().get(port).fieldsFor(record.recordKind());
    assertEquals(fields.keySet(), record.payload().values().keySet());
    fields.forEach((name, field) -> encodedBytes(record.payload().values().get(name), field.type()));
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

  ObjectValue current() { return (ObjectValue) frame.states().values().iterator().next(); }

  ObjectValue result(int index) { return results.get(index).payload(); }

  void expect(int index, String confirmed, long covered, String reason) {
    var actual = result(index);
    assertEquals(covered, integer(actual, "coveredMillis"));
    assertEquals(reason == null ? NullValue.INSTANCE : text(reason), actual.values().get("reason"));
    var amount = decimal(new BigDecimal(confirmed));
    assertEquals(amount, actual.values().get("confirmed"));
    assertEquals(reason == null ? amount : NullValue.INSTANCE, actual.values().get("full"));
  }
}
