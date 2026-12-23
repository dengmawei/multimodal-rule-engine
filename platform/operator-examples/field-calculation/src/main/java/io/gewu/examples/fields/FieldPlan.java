package io.gewu.examples.fields;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 发现阶段固定引用和类型。解析时还要核对上游、冻结依赖与实际授权，不能靠同名字段接续。 */
abstract class FieldPlan implements OperatorPlanner, PortDescriber, OperatorFactory {
  static final Set<String> QUALITY = Set.of("ORIGINAL_VALID", "DERIVED");
  static final Set<EventContract.ChangeMode> APPEND = Set.of(EventContract.ChangeMode.APPEND);
  static final EventContract.KeySemantics KEY =
      new EventContract.KeySemantics("asset", List.of("entityKey"), new Identity("text"));
  static final ValueType STRINGS = new ValueType.ArrayType(STRING);
  static final ValueType TIMES = new ValueType.ArrayType(new ValueType.ObjectType(Map.of(
      "field", new ValueType.FieldSpec(STRING, true), "at", new ValueType.FieldSpec(TIMESTAMP, true))));
  static final Set<String> RESERVED = Set.of("sampleGroup", "changedRoles", "fieldTimes", "fieldErrors", "pointId");

  static void check(boolean condition, String reason) {
    if (!condition) throw new IllegalArgumentException(reason);
  }

  static String text(ObjectValue object, String name) {
    var value = object.values().get(name);
    check(value instanceof TextValue t && !t.value().isBlank(), "TEXT_REQUIRED/" + name);
    return ((TextValue) value).value();
  }

  static String fieldId(ObjectValue object) {
    String id = text(object, "id");
    check(id.matches("[A-Za-z][A-Za-z0-9_]{0,63}") && !RESERVED.contains(id), "FIELD_ID/" + id);
    return id;
  }

  static List<ObjectValue> rows(ObjectValue object, String name) {
    var value = object.values().get(name);
    check(value instanceof ListValue, "ARRAY_REQUIRED/" + name);
    var list = ((ListValue) value).values();
    check(!list.isEmpty() && list.size() <= 32, "FIELD_COUNT/" + name);
    return list.stream().map(item -> {
      check(item instanceof ObjectValue, "OBJECT_REQUIRED/" + name);
      return (ObjectValue) item;
    }).toList();
  }

  static Map<String, String> fields(ObjectValue object, String name) {
    var result = new LinkedHashMap<String, String>();
    for (var row : rows(object, name)) {
      String id = fieldId(row);
      check(result.put(id, text(row, "unit")) == null, "DUPLICATE_FIELD/" + id);
    }
    return result;
  }

  static PortContract.FieldRequirement number(String id, String unit, boolean nullable) {
    return new PortContract.FieldRequirement(id, FLOAT64, nullable, unit);
  }

  static PortContract port(String id, boolean input, String kind, List<PortContract.FieldRequirement> fields) {
    check(Set.of("INPUT", "ROW").contains(kind), "RECORD_KIND/" + id);
    return new PortContract(id, input ? PortContract.Direction.INPUT : PortContract.Direction.OUTPUT, id,
        input ? new PortContract.Cardinality(1, 1) : new PortContract.Cardinality(0, 256),
        new PortContract.EventRequirement(Set.of(kind), APPEND, EventContract.TimeDomain.EVENT_TIME,
            fields, QUALITY, false),
        input ? PortContract.OutputRule.NONE : PortContract.OutputRule.RESOLVED, null);
  }

  static PortContract row(List<PortContract.FieldRequirement> fields) {
    fields.add(new PortContract.FieldRequirement("sampleGroup", STRING, false));
    fields.add(new PortContract.FieldRequirement("fieldTimes", TIMES, false));
    fields.add(new PortContract.FieldRequirement("changedRoles", STRINGS, false));
    fields.add(new PortContract.FieldRequirement("fieldErrors", STRINGS, false));
    return port("row", false, "ROW", fields);
  }

  static ObjectValue fieldTime(String id, TimestampValue time) {
    return new ObjectValue(Map.of("field", new TextValue(id), "at", time));
  }

  static TimestampValue original(EventRecord event, String field) {
    if (event.recordKind().equals("INPUT")) return event.eventTime();
    var times = (ListValue) event.payload().values().get("fieldTimes");
    for (var item : times.values()) {
      var pair = (ObjectValue) item;
      if (text(pair, "field").equals(field)) return (TimestampValue) pair.values().get("at");
    }
    throw new IllegalArgumentException("MISSING_FIELD_TIME/" + field);
  }

  static void requireGroup(OperatorContext context, SamplingGroup group) {
    check(group.nodeId().equals(context.nodeId()) && group.businessKey().equals(context.current().businessKey()),
        "SAMPLING_OWNER_MISMATCH");
    for (var input : group.inputs()) {
      var event = input.event();
      check(event.entityKey().equals(group.businessKey())
          && event.eventTime().instant().equals(java.time.Instant.ofEpochMilli(group.sampling().reports().get(0).timestampMillis()))
          && text(event.payload(), "sampleGroup").equals(group.groupId().value()), "SAMPLE_MISMATCH");
    }
  }

  static void requireEdge(InputContracts inputs, String id, ObjectValue ref) {
    var edges = inputs.byPort().getOrDefault(id, List.of());
    check(edges.size() == 1, "INPUT_EDGE/" + id);
    var binding = edges.get(0);
    check(binding.upstreamNodeId().value().equals(text(ref, "node"))
        && binding.upstreamPortId().equals(text(ref, "port")), "FIELD_ORIGIN/" + id);
    check(KEY.equals(binding.contract().keySemantics()), "ASSET_KEY/" + id);
  }

  static Diagnostic diagnostic(String code, String message, Diagnostic.Phase phase) {
    return new Diagnostic(code, phase == Diagnostic.Phase.PLANNING ? Diagnostic.Severity.ERROR : Diagnostic.Severity.INFO,
        phase, new Diagnostic.Location(null, "", null), message, null, false, null);
  }

  abstract ResolvedNode bind(ResolveContext context, ConfigView config, InputContracts inputs);

  @Override public final ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    try {
      return bind(context, config, inputs);
    } catch (IllegalArgumentException rejected) {
      // 隔离进程会隐藏插件异常。保留已发现的形状并返回错误诊断，宿主拒绝该节点且能定位资产和公式。
      var error = diagnostic("FIELD_BINDING", rejected.getMessage(), Diagnostic.Phase.PLANNING);
      return plan(context, config, List.of(), null, false, Map.of(), List.of(error));
    }
  }

  @Override public ValidationResult validateConfig(ConfigView config) {
    try {
      describePorts(config);
      return new ValidationResult(List.of());
    } catch (IllegalArgumentException invalid) {
      return new ValidationResult(List.of(diagnostic("FIELD_CONFIG", invalid.getMessage(), Diagnostic.Phase.PLANNING)));
    }
  }

  /** UTF-8 文本键及事件毫秒时间由计划统一声明。状态预算是每个对象的上限。 */
  ResolvedNode plan(ResolveContext context, ConfigView config, List<StateDescriptor> states,
      ResourceSnapshot snapshot, boolean periodic, Map<String, EventContract.Field> inherited) {
    return plan(context, config, states, snapshot, periodic, inherited, List.of());
  }

  private ResolvedNode plan(ResolveContext context, ConfigView config, List<StateDescriptor> states,
      ResourceSnapshot snapshot, boolean periodic, Map<String, EventContract.Field> inherited,
      List<Diagnostic> diagnostics) {
    var binding = context.binding();
    var shape = describePorts(config);
    var outputs = new TreeMap<String, EventContract>();
    for (var port : shape.ports()) {
      if (port.direction() != PortContract.Direction.OUTPUT) continue;
      var fields = new TreeMap<String, EventContract.Field>();
      for (var field : port.requirement().fields()) {
        ValueType type = field.nullable() ? new ValueType.NullableType(field.type()) : field.type();
        fields.put(field.path(), inherited.getOrDefault(field.path(), new EventContract.Field(type, true,
            field.unit(), context.nodeId().value() + "/" + port.portId() + "/" + field.path())));
      }
      outputs.put(port.portId(), new EventContract(new Identity(port.portId()), port.requirement().acceptedKinds(),
          fields, KEY, new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
          new EventContract.ChangeSemantics(APPEND, List.of(), false), QUALITY));
    }

    var caps = new HashSet<>(Set.of("PORT_DISCOVERY_V1", "SAMPLING_GROUP_V1"));
    if (!states.isEmpty()) caps.addAll(Set.of("KEYED_STATE_V1", "BOUNDED_MAP_STATE_V1"));
    if (periodic) caps.add("EVENT_TIME_TIMER_V1");
    check(context.availableCapabilities().containsAll(caps), "FIELD_CAPABILITY_MISSING");
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("asset"), KEY),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, new Identity("sampling"), false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, APPEND,
        new Identity("append"), new Identity("default"));

    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), shape, outputs, states, requirements,
        snapshot == null ? Map.of() : Map.of(snapshot.resourceId(), snapshot.contentDigest()), caps, diagnostics);
  }
}
