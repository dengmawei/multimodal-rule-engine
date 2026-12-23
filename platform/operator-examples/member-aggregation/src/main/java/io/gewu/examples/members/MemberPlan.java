package io.gewu.examples.members;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PortContract.FieldRequirement;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 两个包共享集合列契约。每列按稳定字段 ID 选择，声明原单位，明细行保留成员身份。 */
abstract class MemberPlan implements OperatorPlanner, PortDescriber, OperatorFactory {
  static final Set<String> QUALITY = Set.of("ORIGINAL_VALID", "DERIVED");
  static final Set<EventContract.ChangeMode> APPEND = Set.of(EventContract.ChangeMode.APPEND);
  static final EventContract.KeySemantics GROUP = key("group");
  static final ValueType COLUMN = new ValueType.ArrayType(new ValueType.ObjectType(Map.of(
      "member", new ValueType.FieldSpec(STRING, true),
      "value", new ValueType.FieldSpec(new ValueType.NullableType(FLOAT64), true),
      "at", new ValueType.FieldSpec(new ValueType.NullableType(TIMESTAMP), true),
      "status", new ValueType.FieldSpec(STRING, true))));
  static final Set<String> RESERVED = Set.of("sampleGroup", "pointId", "fieldTimes", "fieldErrors", "changedRoles",
      "groupId", "member", "eventTime", "expectedCount", "participantCount", "snapshot", "ageMs");

  static EventContract.KeySemantics key(String kind) {
    return new EventContract.KeySemantics(kind, List.of("entityKey"), new Identity("text"));
  }

  static void check(boolean condition, String reason) {
    if (!condition) throw new IllegalArgumentException(reason);
  }

  static ObjectValue object(PublicValue value, String reason) {
    check(value instanceof ObjectValue, reason);
    return (ObjectValue) value;
  }

  static String text(ObjectValue row, String key) {
    var value = row.values().get(key);
    check(value instanceof TextValue t && !t.value().isBlank(), "TEXT_REQUIRED/" + key);
    return ((TextValue) value).value();
  }

  static String field(ObjectValue row, String key) {
    var id = text(row, key);
    check(id.matches("[A-Za-z][A-Za-z0-9_]{0,63}") && !RESERVED.contains(id), "FIELD_ID/" + id);
    return id;
  }

  static int positive(ObjectValue row, String key) {
    var value = row.values().get(key);
    check(value instanceof DecimalValue d && d.value().signum() > 0 && d.value().scale() <= 0
        && d.value().compareTo(java.math.BigDecimal.valueOf(Integer.MAX_VALUE)) <= 0, "INVALID_NUMBER/" + key);
    return ((DecimalValue) value).value().intValueExact();
  }

  static List<ObjectValue> rows(ObjectValue data, String key, int limit) {
    var value = data.values().get(key);
    check(value instanceof ListValue list && !list.values().isEmpty() && list.values().size() <= limit,
        "LIST_SIZE/" + key);
    return ((ListValue) value).values().stream().map(item -> object(item, "OBJECT_REQUIRED/" + key)).toList();
  }

  static PortContract port(String id, boolean input, String kind, List<FieldRequirement> fields) {
    return new PortContract(id, input ? PortContract.Direction.INPUT : PortContract.Direction.OUTPUT, id,
        input ? new PortContract.Cardinality(1, 1) : new PortContract.Cardinality(0, 256),
        new PortContract.EventRequirement(Set.of(kind), APPEND, EventContract.TimeDomain.EVENT_TIME,
            fields, QUALITY, false),
        input ? PortContract.OutputRule.NONE : PortContract.OutputRule.RESOLVED, null);
  }

  static PortContract collection(boolean input, Map<String, String> fields) {
    var columns = new ArrayList<FieldRequirement>();
    fields.forEach((id, unit) -> columns.add(new FieldRequirement(id, COLUMN, false, unit)));
    columns.add(new FieldRequirement("expectedCount", INT32, false));
    columns.add(new FieldRequirement("ageMs", INT32, false));
    columns.add(new FieldRequirement("snapshot", STRING, false));
    columns.add(new FieldRequirement("sampleGroup", STRING, false));
    return port("members", input, "COLLECTION", columns);
  }

  static Diagnostic diagnostic(String code, String message, boolean error) {
    return new Diagnostic(code, error ? Diagnostic.Severity.ERROR : Diagnostic.Severity.INFO,
        error ? Diagnostic.Phase.PLANNING : Diagnostic.Phase.CONTRACT,
        new Diagnostic.Location(null, "", null), message, null, false, null);
  }

  @Override public ValidationResult validateConfig(ConfigView config) {
    try {
      describePorts(config);
      return new ValidationResult(List.of());
    } catch (IllegalArgumentException invalid) {
      return new ValidationResult(List.of(diagnostic("MEMBER_CONFIG", invalid.getMessage(), true)));
    }
  }

  abstract List<StateDescriptor> bind(Identity node, ConfigView config, FrozenRelation.Roster roster,
      EventContract source, Map<String, String> meanings);

  /** 独立解析仍核对上游引用、结构、单位和键，不能凭同名字段跨节点接续。 */
  @Override public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var shape = describePorts(config);
    var in = shape.ports().get(0);
    var out = shape.ports().get(1);
    var caps = new HashSet<>(Set.of("PORT_DISCOVERY_V1", "SAMPLING_GROUP_V1"));
    var meanings = new HashMap<String, String>();
    var diagnostics = new ArrayList<Diagnostic>();
    List<StateDescriptor> states = List.of();
    Map<Identity, PackageDigest> dependencies = Map.of();
    try {
      var roster = FrozenRelation.require(config, context.resources());
      dependencies = Map.of(roster.resource().resourceId(), roster.resource().contentDigest());
      var edges = inputs.byPort().getOrDefault(in.portId(), List.of());
      check(inputs.byPort().size() == 1 && edges.size() == 1, "ONE_EDGE_REQUIRED");
      var edge = edges.get(0);
      check(edge.upstreamNodeId().value().equals(text(config.value(), "node"))
          && edge.upstreamPortId().equals(text(config.value(), "port")), "FIELD_ORIGIN");

      var source = edge.contract();
      check(source.recordKinds().equals(in.requirement().acceptedKinds())
          && source.changeSemantics().modes().equals(APPEND)
          && source.timeSemantics().domain() == EventContract.TimeDomain.EVENT_TIME, "EVENT_INCOMPATIBLE");
      for (var required : in.requirement().fields()) {
        var actual = source.fields().get(required.path());
        check(actual != null && actual.required() && (actual.type().equals(required.type())
            || required.nullable() && actual.type().equals(new ValueType.NullableType(required.type())))
            && Objects.equals(actual.unit(), required.unit()), "FIELD_CONTRACT/" + required.path());
      }
      states = bind(context.nodeId(), config, roster, source, meanings);
      if (!states.isEmpty()) caps.addAll(Set.of("KEYED_STATE_V1", "BOUNDED_MAP_STATE_V1"));
      check(context.availableCapabilities().containsAll(caps), "MEMBER_CAPABILITY_MISSING");
    } catch (IllegalArgumentException invalid) {
      diagnostics.add(diagnostic("MEMBER_BINDING", invalid.getMessage(), true));
    }

    var fields = new TreeMap<String, EventContract.Field>();
    for (var field : out.requirement().fields()) {
      var origin = context.nodeId().value() + "/" + out.portId() + "/" + field.path();
      fields.put(field.path(), new EventContract.Field(field.type(), true, field.unit(),
          meanings.getOrDefault(field.path(), origin)));
    }
    var contract = new EventContract(new Identity(out.portId()), out.requirement().acceptedKinds(), fields,
        GROUP, new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(APPEND, List.of(), false), QUALITY);
    var requirements = new NodeRequirements(new NodeRequirements.Partition(new Identity("group"), GROUP),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, new Identity("sampling"), false, false),
        new Identity("ordered"), NodeRequirements.AsyncMode.NONE, APPEND, new Identity("append"), new Identity("default"));
    var binding = context.binding();
    return new ResolvedNode(context.nodeId(), binding.operatorType(), binding.packageDigest(), config,
        binding.configFingerprint(), shape, Map.of(out.portId(), contract), states, requirements,
        dependencies, caps, diagnostics);
  }

  static String columnMeaning(FrozenRelation.Roster roster, String field, boolean additive) {
    return "members/" + roster.digest() + "/" + field + (additive ? "/additive" : "/ordinary");
  }

  static EventRecord input(OperatorContext context, SamplingGroup group, FrozenRelation.Roster roster,
      String port, String kind) {
    check(context.nodeId().equals(group.nodeId()) && group.businessKey().equals(context.current().businessKey())
        && roster.group().equals(group.businessKey().value()), "GROUP_OWNER");
    check(group.inputs().size() == 1 && port.equals(group.inputs().get(0).inputPortId()), "ONE_INPUT_REQUIRED");

    var event = group.inputs().get(0).event();
    check(event.recordKind().equals(kind) && event.change() instanceof RecordChange.Append
        && text(event.payload(), "sampleGroup").equals(group.groupId().value())
        && event.eventTime().instant().equals(java.time.Instant.ofEpochMilli(group.sampling().reports().get(0).timestampMillis())),
        "SAMPLE_MISMATCH");
    return event;
  }

  static OutputRecord output(String kind, SamplingGroup group, TimestampValue now, Map<String, PublicValue> values) {
    values.put("sampleGroup", new TextValue(group.groupId().value()));
    return new OutputRecord(kind, group.businessKey(), now, new ObjectValue(values),
        new Quality(Set.of("DERIVED"), null, List.of(group.groupId())), new RecordChange.Append());
  }

  static String status(PublicValue at, PublicValue value, TimestampValue now, int age) {
    if (at instanceof NullValue && value instanceof NullValue) return "MISSING";
    check(at instanceof TimestampValue && (value instanceof Float64Value || value instanceof NullValue),
        "INVALID_READING");
    var time = ((TimestampValue) at).instant();
    check(!time.isAfter(now.instant()), "FUTURE_FIELD");
    if (value instanceof NullValue) return "UNAVAILABLE";
    return now.instant().isBefore(time.plusMillis(age)) ? "VALID" : "EXPIRED";
  }
}
