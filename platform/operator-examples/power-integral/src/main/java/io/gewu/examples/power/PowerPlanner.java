package io.gewu.examples.power;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.util.*;
import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 冻结功率字段、方向、固定对齐方式与有效期。只接受按原采样毫秒重排的追加流。 */
public final class PowerPlanner implements OperatorPlanner, PortDescriber {
  private static final ManagedProfile PROFILE = new ManagedProfile(
      ManagedProfile.Entry.EVENT, ManagedProfile.Clocks.EVENT_TIME, Set.of(ManagedProfile.Storage.VALUE));
  private static final EventContract.KeySemantics KEY = IntervalCoverageContract.contract().keySemantics();
  static final ValueType.DecimalType NUMBER = new ValueType.DecimalType(30, 6);
  // 单窗不超过 86400000 毫秒，原值 30 位乘 8 位时长，可精确保存所有片段之和。
  private static final ValueType.DecimalType AREA = new ValueType.DecimalType(38, 6);
  private static final ValueType OPTIONAL_NUMBER = new ValueType.NullableType(NUMBER);
  private static final ValueType OPTIONAL_TEXT = new ValueType.NullableType(STRING);

  record Settings(String field, String direction, long period, long offset, long ttl) {
    static Settings read(ObjectValue config) {
      if (!config.values().keySet().equals(Set.of("field", "direction", "periodMillis", "offsetMillis", "validForMillis")))
        throw new IllegalArgumentException("POWER_FIELDS");

      var field = new Identity(string(config, "field")).value();
      var direction = string(config, "direction");
      long period = integer(config, "periodMillis");
      long offset = integer(config, "offsetMillis");
      long ttl = integer(config, "validForMillis");
      if (field.length() > 128 || !Set.of("IMPORT", "EXPORT", "NET").contains(direction)
          || period < 1 || period > 86_400_000 || offset < 0 || offset >= period
          || ttl < 1 || ttl > 86_400_000)
        throw new IllegalArgumentException("POWER_SETTINGS");
      return new Settings(field, direction, period, offset, ttl);
    }

    long start(long at) {
      return Math.subtractExact(at, Math.floorMod(Math.floorMod(at, period) - offset, period));
    }

    String kind() { return "NET".equals(direction) ? "netPowerIntegral" : "powerIntegral"; }
  }

  static long integer(ObjectValue config, String key) {
    var value = config.values().get(key);
    if (value instanceof DecimalValue d) return d.value().longValueExact();
    if (value instanceof Int64Value n) return n.value();
    if (value instanceof Int32Value n) return n.value();
    throw new IllegalArgumentException("INTEGER_REQUIRED_" + key);
  }

  public static EventContract input() {
    return contract("instantReading", Map.of(
        "field", field(STRING), "measured", field(BOOLEAN), "sampleId", field(STRING),
        "value", new EventContract.Field(OPTIONAL_NUMBER, true, "kW", "INSTANT")), Set.of("GOOD", "BAD"));
  }

  private static EventContract result(Settings settings) {
    return contract(settings.kind(), Map.ofEntries(
        Map.entry("field", field(STRING)), Map.entry("direction", field(STRING)),
        Map.entry("start", field(TIMESTAMP)), Map.entry("end", field(TIMESTAMP)),
        Map.entry("sampleId", field(STRING)), Map.entry("sampleTime", field(TIMESTAMP)),
        Map.entry("validUntil", field(TIMESTAMP)), Map.entry("coveredMillis", field(INT64)),
        Map.entry("missingMillis", field(INT64)), Map.entry("reason", field(OPTIONAL_TEXT)),
        Map.entry("area", new EventContract.Field(AREA, true, "kW*ms", null)),
        Map.entry("confirmed", new EventContract.Field(NUMBER, true, "kWh", "CONFIRMED_" + settings.direction())),
        Map.entry("full", new EventContract.Field(OPTIONAL_NUMBER, true, "kWh", "FULL_" + settings.direction()))),
        Set.of("GOOD", "UNKNOWN"));
  }

  private static StateDescriptor state(Identity node) {
    var fields = new TreeMap<String, ValueType.FieldSpec>();
    for (String name : List.of("start", "through", "covered", "sampleTime", "validUntil"))
      fields.put(name, new ValueType.FieldSpec(INT64, true));
    fields.put("sampleId", new ValueType.FieldSpec(STRING, true));
    fields.put("power", new ValueType.FieldSpec(OPTIONAL_NUMBER, true));
    fields.put("area", new ValueType.FieldSpec(AREA, true));
    fields.put("reason", new ValueType.FieldSpec(OPTIONAL_TEXT, true));
    fields.put("conflict", new ValueType.FieldSpec(BOOLEAN, true));
    return new StateDescriptor(node, "integral", StateDescriptor.Kind.VALUE, KEY,
        new ValueType.ObjectType(fields), null, null, new Identity("public-value-json"),
        new Revision("1"), StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(2048, 1));
  }

  @Override public ValidationResult validateConfig(ConfigView config) {
    try {
      Settings.read(config.value());
      return new ValidationResult(List.of());
    } catch (IllegalArgumentException | ArithmeticException invalid) {
      return new ValidationResult(List.of(new Diagnostic("POWER_CONFIG_INVALID", Diagnostic.Severity.ERROR,
          Diagnostic.Phase.PLANNING, new Diagnostic.Location(null, "", null),
          "检查功率字段、方向、窗口、偏移与有效期。", null, false, null)));
    }
  }

  private static PortContract port(boolean input, EventContract contract) {
    var fields = contract.fields().entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
      var type = entry.getValue().type();
      return new PortContract.FieldRequirement(entry.getKey(),
          type instanceof ValueType.NullableType optional ? optional.type() : type,
          type instanceof ValueType.NullableType, entry.getValue().unit());
    }).toList();
    return new PortContract(input ? "in" : "out",
        input ? PortContract.Direction.INPUT : PortContract.Direction.OUTPUT,
        input ? "input" : "output", new PortContract.Cardinality(1, input ? 1 : 16),
        new PortContract.EventRequirement(contract.recordKinds(), Set.of(APPEND), EVENT_TIME,
            fields, contract.qualityCodes(), false),
        input ? PortContract.OutputRule.NONE : PortContract.OutputRule.RESOLVED, null);
  }

  @Override public PortShape describePorts(ConfigView config) {
    return new PortShape(List.of(port(true, input()), port(false, result(Settings.read(config.value())))));
  }

  @Override public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var settings = Settings.read(config.value());
    var edges = inputs.byPort().getOrDefault("in", List.of());
    if (inputs.byPort().size() != 1 || edges.size() != 1
        || !input().equals(edges.get(0).contract()))
      throw new IllegalArgumentException("INSTANT_POWER_REQUIRED");

    var binding = context.binding();
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("devices"), KEY),
        new NodeRequirements.Time(EVENT_TIME, NodeRequirements.Time.POINT_EVENT_TIME_MS_V1, false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, Set.of(APPEND),
        new Identity("append"), new Identity("default"));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(),
        config, binding.configFingerprint(), describePorts(config), Map.of("out", result(settings)),
        List.of(state(context.nodeId())), requirements,
        Map.of(),
        Set.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1", PROFILE.capability()), List.of());
  }

  static EventContract contract(String kind, Map<String, EventContract.Field> fields, Set<String> quality) {
    return new EventContract(new Identity(kind + "-v1"), Set.of(kind), fields, KEY,
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true), quality);
  }

  static EventContract.Field field(ValueType type) {
    return new EventContract.Field(type, true, null, null);
  }

  static TextValue text(String value) { return new TextValue(value); }

  static String string(ObjectValue object, String key) {
    if (object.values().get(key) instanceof TextValue text && !text.value().isBlank()) return text.value();
    throw new IllegalArgumentException("TEXT_REQUIRED_" + key);
  }

  static long millis(TimestampValue value) {
    if (value.nanoAdjustment() % 1_000_000 != 0) throw new IllegalArgumentException("MILLISECONDS_REQUIRED");
    return value.instant().toEpochMilli();
  }

  static TimestampValue stamp(long millis) {
    return new TimestampValue(Math.floorDiv(millis, 1000), Math.floorMod(millis, 1000) * 1_000_000);
  }

  static BigDecimal exact(BigDecimal number) {
    var result = number.setScale(NUMBER.scale());
    if (result.precision() > NUMBER.precision()) throw new IllegalArgumentException("DECIMAL_OVERFLOW");
    return result;
  }

  static PublicValue decimal(BigDecimal value) {
    return value == null ? NullValue.INSTANCE : new DecimalValue(exact(value));
  }

  static OutputRecord output(String kind, PublicValue key, long publication,
      Map<String, PublicValue> fields, String quality) {
    return new OutputRecord(kind, key, stamp(publication), new ObjectValue(fields),
        new Quality(Set.of(quality), null, List.of()), new RecordChange.Append());
  }
}
