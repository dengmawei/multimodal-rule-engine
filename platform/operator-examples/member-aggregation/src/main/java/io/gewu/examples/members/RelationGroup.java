package io.gewu.examples.members;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PortContract.FieldRequirement;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.time.Instant;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 宿主按冻结边换到组键，事件实体仍是原成员。关联独占最近值，按原时间重新判定有效性。 */
@SamplingEntry(packageId = "relation-group", packageVersion = "2.0.0", operatorType = "relation.group")
public final class RelationGroup extends MemberPlan {
  private static final ValueType TIMES = new ValueType.ArrayType(new ValueType.ObjectType(Map.of(
      "field", new ValueType.FieldSpec(STRING, true), "at", new ValueType.FieldSpec(TIMESTAMP, true))));
  private static final ValueType READING = new ValueType.ObjectType(Map.of(
      "value", new ValueType.FieldSpec(new ValueType.NullableType(FLOAT64), true),
      "at", new ValueType.FieldSpec(INT64, true)));

  private record Spec(String kind, int age, Map<String, String> fields) {
    static Spec parse(ConfigView config) {
      var data = config.value();
      for (var key : List.of("relation", "node", "port")) new Identity(text(data, key));
      String kind = text(data, "kind");
      check(Set.of("INPUT", "ROW").contains(kind), "MEMBER_INPUT_KIND");
      var fields = new TreeMap<String, String>();
      for (var row : rows(data, "fields", kind.equals("INPUT") ? 1 : 32)) {
        String id = field(row, "id");
        check(fields.put(id, text(row, "unit")) == null, "DUPLICATE_FIELD/" + id);
      }
      return new Spec(kind, positive(data, "ageMs"), Collections.unmodifiableMap(fields));
    }
  }

  @Override public PortShape describePorts(ConfigView config) {
    var spec = Spec.parse(config);
    var fields = new ArrayList<FieldRequirement>();
    spec.fields().forEach((id, unit) -> fields.add(new FieldRequirement(id, FLOAT64, true, unit)));
    fields.add(new FieldRequirement("sampleGroup", STRING, false));
    if (spec.kind().equals("INPUT")) fields.add(new FieldRequirement("pointId", STRING, false));
    else fields.add(new FieldRequirement("fieldTimes", TIMES, false));
    return new PortShape(List.of(port("member", true, spec.kind(), fields), collection(false, spec.fields())));
  }

  @Override List<StateDescriptor> bind(Identity node, ConfigView config, FrozenRelation.Roster roster,
      EventContract source, Map<String, String> meanings) {
    check(key("asset").equals(source.keySemantics()), "ASSET_KEY");
    var spec = Spec.parse(config);
    var values = new TreeMap<String, ValueType.FieldSpec>();
    for (var entry : spec.fields().entrySet()) {
      String id = entry.getKey();
      boolean direct = spec.kind().equals("INPUT");
      if (direct) roster.role(id, entry.getValue());
      meanings.put(id, columnMeaning(roster, id, direct && roster.additive(id)));
      values.put(id, new ValueType.FieldSpec(READING, true));
    }

    // 受管 MAP 的 JSON 上限为 16 KiB。键与字段是 ASCII 标识，预留符号、长整型时间和双精度数的预算。
    int perMember = 60 + values.keySet().stream().mapToInt(id -> id.length() + 72).sum();
    int bytes = 2 + roster.members().stream().mapToInt(id -> id.length() + perMember).sum();
    check(bytes <= 16_384, "MEMBER_STATE_BUDGET");
    values.put("eventTime", new ValueType.FieldSpec(INT64, true));
    return List.of(new StateDescriptor(node, "latest", StateDescriptor.Kind.MAP, GROUP,
        new ValueType.ObjectType(values), STRING, null, new Identity("public-value-json"), new Revision("1"),
        StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(16_384, roster.members().size())));
  }

  @Override public Association create(ResolvedNode node, OperatorContext context) {
    var spec = Spec.parse(node.canonicalConfig());
    var roster = FrozenRelation.load(node, context);
    ObjectValue points = null;
    if (spec.kind().equals("INPUT")) {
      var entry = spec.fields().entrySet().iterator().next();
      points = roster.role(entry.getKey(), entry.getValue());
    }
    return new Association(context, roster, spec, points, node.stateDescriptors().get(0));
  }

  public static final class Association implements SamplingGroupOperator {
    private final OperatorContext context;
    private final FrozenRelation.Roster roster;
    private final Spec spec;
    private final ObjectValue points;
    private final StateDescriptor descriptor;
    private StateAccess.MapState latest;

    private Association(OperatorContext context, FrozenRelation.Roster roster, Spec spec,
        ObjectValue points, StateDescriptor descriptor) {
      this.context = context;
      this.roster = roster;
      this.spec = spec;
      this.points = points;
      this.descriptor = descriptor;
    }

    public void open() { latest = context.state().map(descriptor); }
    public void close() { latest = null; }

    private Map<String, TimestampValue> times(EventRecord event, String member) {
      if (points != null) {
        check(text(points, member).equals(text(event.payload(), "pointId")), "MEMBER_POINT/" + member);
        return Map.of(spec.fields().keySet().iterator().next(), event.eventTime());
      }

      var times = new HashMap<String, TimestampValue>();
      for (var item : ((ListValue) event.payload().values().get("fieldTimes")).values()) {
        var pair = object(item, "FIELD_TIME");
        String id = text(pair, "field");
        check(times.put(id, (TimestampValue) pair.values().get("at")) == null, "DUPLICATE_TIME/" + id);
      }
      return times;
    }

    @Override public void onSamplingGroup(SamplingGroup group, OutputCollector output) {
      var event = input(context, group, roster, "member", spec.kind());
      check(event.entityKey() instanceof TextValue member && roster.members().contains(member.value()),
          "UNKNOWN_MEMBER");
      var member = (TextValue) event.entityKey();
      var now = event.eventTime();
      var times = times(event, member.value());
      var state = new HashMap<String, PublicValue>();
      for (var entry : latest.read(0, roster.members().size())) {
        var key = ((TextValue) entry.key()).value();
        check(roster.members().contains(key), "UNKNOWN_STATE_MEMBER");
        // 字段原时间可能早于本次判定时刻。不能回退判定时刻，让已经过期的成员重新有效。
        var observed = (Int64Value) ((ObjectValue) entry.value()).values().get("eventTime");
        if (observed.value() > now.instant().toEpochMilli()) {
          context.diagnose(diagnostic("LATE_GROUP", member.value(), false));
          return;
        }
        state.put(key, entry.value());
      }
      var previous = state.get(member.value());
      var updated = new TreeMap<String, PublicValue>();
      updated.put("eventTime", new Int64Value(now.instant().toEpochMilli()));
      boolean changed = false;
      for (String id : spec.fields().keySet()) {
        var original = times.get(id);
        check(original != null && !original.instant().isAfter(now.instant())
            && original.nanoAdjustment() % 1_000_000 == 0, "FIELD_TIME/" + id);
        var value = event.payload().values().get(id);
        check(value instanceof Float64Value || value instanceof NullValue, "FIELD_TYPE/" + id);
        long millis = original.instant().toEpochMilli();

        // 失效也保存时间边界，旧报不能复活贡献。同刻新报由宿主按原位置去重后按序替换。
        if (previous != null) {
          var prior = reading(previous, id);
          if (at(prior) > millis) {
            updated.put(id, prior);
            continue;
          }
        }
        changed = true;
        updated.put(id, new ObjectValue(Map.of("value", value, "at", new Int64Value(millis))));
      }
      if (!changed) {
        context.diagnose(diagnostic("LATE_MEMBER", member.value(), false));
        return;
      }

      var next = new ObjectValue(updated);
      latest.put(member, next);
      state.put(member.value(), next);

      var payload = new TreeMap<String, PublicValue>();
      for (String id : spec.fields().keySet()) {
        var column = new ArrayList<PublicValue>();
        for (String key : roster.members()) {
          PublicValue value = NullValue.INSTANCE;
          PublicValue time = NullValue.INSTANCE;
          if (state.containsKey(key)) {
            var current = reading(state.get(key), id);
            var instant = Instant.ofEpochMilli(at(current));
            time = new TimestampValue(instant.getEpochSecond(), instant.getNano());
            value = current.values().get("value");
          }
          column.add(new ObjectValue(Map.of("member", new TextValue(key), "value", value, "at", time,
              "status", new TextValue(status(time, value, now, spec.age())))));
        }
        payload.put(id, new ListValue(column));
      }
      payload.put("ageMs", new Int32Value(spec.age()));
      payload.put("expectedCount", new Int32Value(roster.members().size()));
      payload.put("snapshot", new TextValue(roster.digest()));
      output.emit("members", output("COLLECTION", group, now, payload));
    }

    private static ObjectValue reading(PublicValue row, String id) {
      return object(((ObjectValue) row).values().get(id), "STATE_FIELD/" + id);
    }

    private static long at(ObjectValue reading) {
      return ((Int64Value) reading.values().get("at")).value();
    }
  }
}
