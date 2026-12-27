package io.gewu.examples.window;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static io.gewu.examples.window.WindowSpec.*;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 两个包共享边界契约。关联只接受同一份窗口参数、指标、时钟和单位，禁止混入最近值。 */
public abstract class WindowPlan implements OperatorPlanner, PortDescriber, OperatorFactory {
  static final ValueType.DecimalType NUMBER = new ValueType.DecimalType(30, 6);
  static final ValueType.DecimalType TOTAL = new ValueType.DecimalType(44, 6);
  static final ValueType.DecimalType MEAN = new ValueType.DecimalType(42, 18);
  static final ValueType.ObjectType SEGMENT = shape(Map.of(
      "id", STRING, "from", INT64, "to", INT64, "value", NUMBER));
  static final EventContract.KeySemantics DEVICE = new EventContract.KeySemantics(
      "device", List.of("entityKey"), new Identity("device-key"));
  static final EventContract.KeySemantics GROUP = new EventContract.KeySemantics(
      "group", List.of("entityKey"), new Identity("text"));
  final boolean group;

  WindowPlan(boolean group) { this.group = group; }

  abstract ValueType.ObjectType stateSchema(WindowSpec spec);
  void validate(ObjectValue config) {}
  Map<Identity, PackageDigest> dependencies(ObjectValue config, Map<Identity, ResourceSnapshot> resources) {
    return Map.of();
  }

  static ValueType.ObjectType shape(Map<String, ValueType> fields) {
    var result = new TreeMap<String, ValueType.FieldSpec>();
    fields.forEach((k, v) -> result.put(k, new ValueType.FieldSpec(v, true)));
    return new ValueType.ObjectType(result);
  }

  static ValueType optional(ValueType type) { return new ValueType.NullableType(type); }

  static ValueType.ObjectType resultSchema(boolean group) {
    var fields = new TreeMap<String, ValueType>();
    for (var key : List.of("object", "definition", "reason", "stage", "resultId")) fields.put(key, STRING);
    for (var key : List.of("start", "end", "asOf", "revision")) fields.put(key, INT64);
    fields.put("mean", optional(MEAN));
    if (group) {
      fields.put("members", new ValueType.ArrayType(resultSchema(false)));
      fields.put("relationDigest", STRING);
      fields.put("expected", INT64);
      fields.put("participating", INT64);
      fields.put("partialCoverage", INT64);
    } else {
      fields.put("count", INT64);
      fields.put("min", optional(NUMBER));
      fields.put("max", optional(NUMBER));
      fields.put("numerator", TOTAL);
      fields.put("denominator", INT64);
      fields.put("coveredMillis", optional(INT64));
      fields.put("requiredMillis", optional(INT64));
      fields.put("segments", new ValueType.ArrayType(SEGMENT));
    }
    return shape(fields);
  }

  static EventContract readings(WindowSpec spec) {
    return readings(spec.unit(), spec.field(), spec.held());
  }

  static EventContract readings(String unit, String field, boolean held) {
    var fields = new TreeMap<String, EventContract.Field>();
    fields.put("sampleId", new EventContract.Field(STRING, true, null, null));
    fields.put("value", new EventContract.Field(optional(NUMBER), true, unit, field));
    if (held) fields.put("validUntil", new EventContract.Field(INT64, true, null, "exclusiveMillis"));
    return contract("windowReading", fields, DEVICE, Set.of("GOOD", "BAD"), false);
  }

  static EventContract result(WindowSpec spec, boolean group) {
    var fields = new TreeMap<String, EventContract.Field>();
    resultSchema(group).fields().forEach((name, field) -> fields.put(name, new EventContract.Field(
        field.type(), true, Set.of("mean", "min", "max").contains(name) ? spec.unit() : null,
        name.equals("definition") ? spec.definition() : null)));
    return contract(group ? "windowGroup" : "windowMember", fields, group ? GROUP : DEVICE,
        Set.of("GOOD", "UNAVAILABLE"), true);
  }

  private static EventContract contract(String kind, Map<String, EventContract.Field> fields,
      EventContract.KeySemantics key, Set<String> quality, boolean revision) {
    var changes = revision
        ? new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.UPSERT), List.of("resultId"), true)
        : new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true);
    return new EventContract(new Identity(kind + "-v1"), Set.of(kind), fields, key,
        new EventContract.TimeSemantics(EVENT_TIME, "eventTime", 1_000_000, Map.of()), changes, quality);
  }

  private WindowSpec checked(ConfigView config) {
    var spec = read(config, group);
    validate(config.value());
    return spec;
  }

  @Override public ValidationResult validateConfig(ConfigView config) {
    try {
      checked(config);
      return new ValidationResult(List.of());
    } catch (IllegalArgumentException | ArithmeticException | ClassCastException invalid) {
      return new ValidationResult(List.of(new Diagnostic("INVALID_WINDOW_CONFIG", Diagnostic.Severity.ERROR,
          Diagnostic.Phase.PLANNING, new Diagnostic.Location(null, "", null),
          "检查固定窗口边界、统计口径、时钟和参与门槛。", null, false, null)));
    }
  }

  private static PortContract port(EventContract event, boolean input) {
    var fields = event.fields().entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
      var type = entry.getValue().type();
      return new PortContract.FieldRequirement(entry.getKey(),
          type instanceof ValueType.NullableType n ? n.type() : type,
          type instanceof ValueType.NullableType, entry.getValue().unit());
    }).toList();
    return new PortContract(input ? "in" : "out", input ? PortContract.Direction.INPUT : PortContract.Direction.OUTPUT,
        input ? "input" : "statistics", new PortContract.Cardinality(1, input ? 1 : 16),
        new PortContract.EventRequirement(event.recordKinds(), event.changeSemantics().modes(),
            EVENT_TIME, fields, event.qualityCodes(), false),
        input ? PortContract.OutputRule.NONE : PortContract.OutputRule.RESOLVED, null);
  }

  private EventContract input(WindowSpec spec) { return group ? result(spec, false) : readings(spec); }

  @Override public PortShape describePorts(ConfigView config) {
    var spec = checked(config);
    return new PortShape(List.of(port(input(spec), true), port(result(spec, group), false)));
  }

  @Override public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var spec = checked(config);
    var edges = inputs.byPort().getOrDefault("in", List.of());
    require(inputs.byPort().size() == 1 && edges.size() == 1 && input(spec).equals(edges.get(0).contract()),
        "WINDOW_INPUT_MISMATCH");

    var binding = context.binding();
    var out = result(spec, group);
    var state = new StateDescriptor(context.nodeId(), group ? "memberWindows" : "activeWindow",
        StateDescriptor.Kind.VALUE, out.keySemantics(), stateSchema(spec), null, null,
        new Identity("public-value-json"), new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(ManagedProfile.MAX_BYTES, 1));
    var demands = new NodeRequirements(
        new NodeRequirements.Partition(new Identity(group ? "group" : "devices"), out.keySemantics()),
        new NodeRequirements.Time(EVENT_TIME, group ? NodeRequirements.Time.STAGE_EXCHANGE_EVENT_TIME_MS_V1
            : NodeRequirements.Time.POINT_EVENT_TIME_MS_V1, false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, out.changeSemantics().modes(),
        new Identity("upsert"), new Identity("default"));
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(),
        config, binding.configFingerprint(), describePorts(config), Map.of("out", out), List.of(state),
        demands, dependencies(config.value(), context.resources()),
        Set.of("KEYED_STATE_V1", "PORT_DISCOVERY_V1", spec.capability()), List.of());
  }

  static PublicValue decimal(BigDecimal value) {
    return value == null ? NullValue.INSTANCE : new DecimalValue(value);
  }

  static PublicValue mean(BigDecimal numerator, long denominator) {
    return decimal(numerator.divide(BigDecimal.valueOf(denominator), MEAN.scale(), RoundingMode.HALF_UP));
  }

  /** 窗口身份不随过程截至、修订或宿主换代变化。 */
  static void emit(OperatorContext context, WindowSpec spec, long start, long asOf, long revision,
                   Map<String, PublicValue> fields, String kind, OutputCollector output) {
    var key = (TextValue) context.current().businessKey();
    long end = Math.addExact(start, spec.width());
    var identity = String.join("\n", context.runScope().value(), context.nodeId().value(),
        key.value(), spec.definition(), Long.toString(start));
    var id = new Identity(PackageDigest.ofBytes(identity.getBytes(StandardCharsets.UTF_8)).value());
    fields.put("resultId", new TextValue(id.value()));
    fields.put("object", key);
    fields.put("definition", new TextValue(spec.definition()));
    fields.put("start", new Int64Value(start));
    fields.put("end", new Int64Value(end));
    fields.put("asOf", new Int64Value(asOf));
    fields.put("stage", new TextValue(asOf == end ? "FINAL" : "UPDATE"));
    fields.put("revision", new Int64Value(revision));

    var quality = fields.get("mean") == NullValue.INSTANCE ? "UNAVAILABLE" : "GOOD";
    output.emit("out", new OutputRecord(kind, key,
        new TimestampValue(Math.floorDiv(asOf, 1000), Math.floorMod(asOf, 1000) * 1_000_000),
        new ObjectValue(fields), new Quality(Set.of(quality), null, List.of()),
        new RecordChange.Upsert(id, new Revision(Long.toString(revision)))));
  }
}
