package io.gewu.examples.members;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 单列关联。所有跨回调数据都在组键的受管状态里，宿主可整轮丢弃候选。 */
@SamplingEntry(packageId = "relation-group", packageVersion = "3.0.0", operatorType = "relation.group")
public final class IncrementalRelation extends MemberChanges {
  private static ObjectValue column(ConfigView config) {
    return rows(config.value(), "fields", 1).get(0);
  }

  @Override public PortShape describePorts(ConfigView config) {
    var input = new RelationGroup().describePorts(config).ports().get(0);
    return new PortShape(List.of(input, changes(false, text(column(config), "unit"))));
  }

  @Override List<StateDescriptor> bind(Identity node, ConfigView config, FrozenRelation.Roster roster,
      EventContract source, Map<String, String> meanings) {
    check(key("asset").equals(source.keySemantics()), "ASSET_KEY");
    var column = column(config);
    var id = field(column, "id");
    if (text(config.value(), "kind").equals("INPUT")) roster.role(id, text(column, "unit"));
    meanings.put("changes", origin(roster, id));

    // ASCII 成员名、JSON 结构、最长有限双精度和毫秒数。另为判定边界保留独立空间。
    int bytes = 2 + roster.members().stream().mapToInt(member -> member.length() + 96).sum();
    check(bytes <= 15_872, "MEMBER_STATE_BUDGET");
    return List.of(
        map(node, "latest", Map.of("value", NUMBER, "at", INT64), bytes, roster.members().size()),
        map(node, "boundary", Map.of("observed", INT64, "oldest", INT64, "complete", BOOLEAN,
            "sample", STRING), 512, 1));
  }

  @Override public Association create(ResolvedNode node, OperatorContext context) {
    var config = node.canonicalConfig();
    var roster = FrozenRelation.load(node, context);
    var column = column(config);
    var id = field(column, "id");
    String kind = text(config.value(), "kind");
    var points = kind.equals("INPUT") ? roster.role(id, text(column, "unit")) : null;
    return new Association(context, roster, kind, id, points, positive(config.value(), "ageMs"),
        node.stateDescriptors());
  }

  public static final class Association implements SamplingGroupOperator {
    private final OperatorContext context;
    private final FrozenRelation.Roster roster;
    private final String kind;
    private final String field;
    private final ObjectValue points;
    private final int age;
    private final List<StateDescriptor> descriptors;
    private StateAccess.MapState latest;
    private StateAccess.MapState boundary;

    private Association(OperatorContext context, FrozenRelation.Roster roster, String kind, String field,
        ObjectValue points, int age, List<StateDescriptor> descriptors) {
      this.context = context;
      this.roster = roster;
      this.kind = kind;
      this.field = field;
      this.points = points;
      this.age = age;
      this.descriptors = descriptors;
    }

    public void open() {
      latest = context.state().map(descriptors.get(0));
      boundary = context.state().map(descriptors.get(1));
    }

    public void close() {
      latest = null;
      boundary = null;
    }

    private long original(EventRecord event, String member) {
      if (points != null) {
        check(text(points, member).equals(text(event.payload(), "pointId")), "MEMBER_POINT/" + member);
        return event.eventTime().instant().toEpochMilli();
      }
      var times = new HashMap<String, TimestampValue>();
      for (var item : ((ListValue) event.payload().field("fieldTimes").value()).values()) {
        var pair = object(item, "FIELD_TIME");
        var id = text(pair, "field");
        check(times.put(id, (TimestampValue) pair.field("at").value()) == null, "DUPLICATE_TIME/" + id);
      }
      var time = times.get(field);
      check(time != null && !time.instant().isAfter(event.eventTime().instant())
          && time.nanoAdjustment() % 1_000_000 == 0, "FIELD_TIME/" + field);
      return time.instant().toEpochMilli();
    }

    private boolean valid(long at, long now) {
      return at > Long.MAX_VALUE - age || now < at + age;
    }

    private PublicValue contribution(ObjectValue row, long now) {
      return row != null && valid(millis(row, "at"), now) ? row.field("value").value() : NullValue.INSTANCE;
    }

    private ObjectValue change(TextValue member, PublicValue before, PublicValue after) {
      return new ObjectValue(Map.of("member", member, "before", before, "after", after));
    }

    @Override public void onSamplingGroup(SamplingGroup group, OutputCollector output) {
      var event = input(context, group, roster, "member", kind);
      check(event.entityKey() instanceof TextValue key && roster.members().contains(key.value()), "UNKNOWN_MEMBER");
      var member = (TextValue) event.entityKey();
      long now = event.eventTime().instant().toEpochMilli();
      long at = original(event, member.value());
      var last = read(boundary, group.businessKey());
      long observed = last == null ? now : millis(last, "observed");
      if (now < observed) {
        context.diagnose(diagnostic("LATE_GROUP", member.value(), false));
        return;
      }
      var prior = read(latest, member);
      if (prior != null && millis(prior, "at") > at) {
        context.diagnose(diagnostic("LATE_MEMBER", member.value(), false));
        return;
      }

      var value = event.payload().values().get(field);
      check(value instanceof Float64Value || value instanceof NullValue, "FIELD_TYPE/" + field);
      var next = new ObjectValue(Map.of("value", value, "at", new Int64Value(at)));
      var after = contribution(next, now);
      var changes = new ArrayList<PublicValue>();
      changes.add(change(member, contribution(prior, observed), after));
      var missing = new TreeMap<String, String>();

      // 齐员且尚未到最早截止，只需替换一个贡献。刷新最早成员可以留下保守下界，
      // 到界后重新读取最新版本，再判断是否扣除，避免旧截止误删已续期的成员。
      long oldest = at;
      if (last != null && ((BooleanValue) last.field("complete").value()).value()
          && valid(millis(last, "oldest"), now) && after instanceof Float64Value) {
        check(prior != null, "INCOMPLETE_MEMBER_STATE");
        oldest = Math.min(at, millis(last, "oldest"));
      } else {
        var current = new HashMap<String, ObjectValue>();
        for (var entry : latest.read(0, roster.members().size())) {
          String key = ((TextValue) entry.key()).value();
          check(roster.members().contains(key) && last != null, "UNKNOWN_STATE_MEMBER");
          current.put(key, object(entry.value(), "MEMBER_STATE"));
        }
        current.put(member.value(), next);
        for (String key : roster.members()) {
          var row = current.get(key);
          if (row == null) missing.put(key, "MISSING");
          else if (row.field("value").value() instanceof NullValue) missing.put(key, "UNAVAILABLE");
          else if (valid(millis(row, "at"), now)) oldest = Math.min(oldest, millis(row, "at"));
          else {
            missing.put(key, "EXPIRED");
            if (!key.equals(member.value()) && valid(millis(row, "at"), observed))
              changes.add(change(new TextValue(key), row.field("value").value(), NullValue.INSTANCE));
          }
        }
      }

      latest.put(member, next);
      boundary.put(group.businessKey(), new ObjectValue(Map.of(
          "observed", new Int64Value(now), "oldest", new Int64Value(oldest),
          "complete", new BooleanValue(missing.isEmpty()), "sample", new TextValue(group.groupId().value()))));

      var payload = new TreeMap<String, PublicValue>();
      payload.put("changes", new ListValue(changes));
      payload.put("missing", new TextValue(missing.toString()));
      payload.put("expectedCount", new Int32Value(roster.members().size()));
      payload.put("participantCount", new Int32Value(roster.members().size() - missing.size()));
      payload.put("snapshot", new TextValue(roster.digest()));
      payload.put("previous", new TextValue(last == null ? "initial" : text(last, "sample")));
      output.emit("members", output("COLLECTION", group, event.eventTime(), payload));
    }
  }
}
