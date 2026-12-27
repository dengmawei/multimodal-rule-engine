package io.gewu.examples.members;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 仅持有精确和、人数和交接游标。明细及过期判定归关联节点所有。 */
@SamplingEntry(packageId = "set-statistics", packageVersion = "3.0.0", operatorType = "collection.statistics")
public final class IncrementalStatistics extends MemberChanges {
  @Override public PortShape describePorts(ConfigView config) {
    var out = new SetStatistics().describePorts(config).ports().get(1);
    for (var metric : rows(config.value(), "metrics", 5))
      check(Set.of("MEAN", "COUNT").contains(text(metric, "method")), "INCREMENTAL_METHOD");
    return new PortShape(List.of(changes(true, text(config.value(), "unit")), out));
  }

  @Override List<StateDescriptor> bind(Identity node, ConfigView config, FrozenRelation.Roster roster,
      EventContract source, Map<String, String> meanings) {
    check(GROUP.equals(source.keySemantics()), "GROUP_KEY");
    check(origin(roster, field(config.value(), "field")).equals(source.fields().get("changes").meaning()),
        "CHANGES_ORIGIN");
    check(minimum(config) <= roster.members().size(), "IMPOSSIBLE_MINIMUM");
    // 以十进制文本保存累计值。双精度跨数量级相减后仍须能恢复极小贡献。
    return List.of(map(node, "totals", Map.of("sum", STRING, "count", INT32, "sample", STRING), 1536, 1));
  }

  private static int minimum(ConfigView config) {
    return config.value().field("minimum").present() ? positive(config.value(), "minimum") : 0;
  }

  @Override public Aggregate create(ResolvedNode node, OperatorContext context) {
    var config = node.canonicalConfig();
    describePorts(config);
    var roster = FrozenRelation.load(node, context);
    var percent = config.value().field("percent");
    int required = minimum(config);
    if (percent.present()) {
      required = ((DecimalValue) percent.value()).value().multiply(BigDecimal.valueOf(roster.members().size()))
          .movePointLeft(2).setScale(0, RoundingMode.CEILING).intValueExact();
    }
    return new Aggregate(context, roster, required == 0 ? roster.members().size() : required,
        rows(config.value(), "metrics", 2), node.stateDescriptors().get(0));
  }

  public static final class Aggregate implements SamplingGroupOperator {
    private final OperatorContext context;
    private final FrozenRelation.Roster roster;
    private final int required;
    private final List<ObjectValue> metrics;
    private final StateDescriptor descriptor;
    private StateAccess.MapState totals;

    private Aggregate(OperatorContext context, FrozenRelation.Roster roster, int required,
        List<ObjectValue> metrics, StateDescriptor descriptor) {
      this.context = context;
      this.roster = roster;
      this.required = required;
      this.metrics = metrics;
      this.descriptor = descriptor;
    }

    public void open() { totals = context.state().map(descriptor); }
    public void close() { totals = null; }

    @Override public void onSamplingGroup(SamplingGroup group, OutputCollector output) {
      var event = input(context, group, roster, "members", "COLLECTION");
      var payload = event.payload();
      int expected = roster.members().size();
      check(event.entityKey().equals(group.businessKey()) && text(payload, "snapshot").equals(roster.digest()),
          "COLLECTION_OWNER");
      check(new Int32Value(expected).equals(payload.field("expectedCount").value()), "EXPECTED_COUNT_CHANGED");

      // 不允许只恢复一个节点或跳过无输出轮次。原位置重读由宿主在进入两节点前拦截。
      var previous = read(totals, group.businessKey());
      check(text(payload, "previous").equals(previous == null ? "initial" : text(previous, "sample")),
          "CHANGES_DISCONTINUITY");
      int count = previous == null ? 0 : ((Int32Value) previous.field("count").value()).value();
      var sum = previous == null ? BigDecimal.ZERO : new BigDecimal(text(previous, "sum"));
      var changes = ((ListValue) payload.field("changes").value()).values();
      check(!changes.isEmpty() && changes.size() <= expected, "CHANGES_SIZE");
      var seen = new HashSet<String>();
      for (var change : changes) {
        var row = object(change, "MEMBER_CHANGE");
        String member = text(row, "member");
        check(roster.members().contains(member) && seen.add(member), "INVALID_MEMBER/" + member);
        var before = row.field("before").value();
        var after = row.field("after").value();
        if (before instanceof Float64Value value) {
          sum = sum.subtract(BigDecimal.valueOf(value.value()));
          count--;
        } else check(before instanceof NullValue, "INVALID_BEFORE");
        if (after instanceof Float64Value value) {
          sum = sum.add(BigDecimal.valueOf(value.value()));
          count++;
        } else check(after instanceof NullValue, "INVALID_AFTER");
      }
      check(count >= 0 && count <= expected && (count != 0 || sum.signum() == 0)
          && new Int32Value(count).equals(payload.field("participantCount").value()), "CHANGES_COUNT");

      totals.put(group.businessKey(), new ObjectValue(Map.of("sum", new TextValue(sum.toString()),
          "count", new Int32Value(count), "sample", new TextValue(group.groupId().value()))));
      if (count < required) {
        context.diagnose(diagnostic("WAITING_MEMBERS", count + "/" + expected + " " + text(payload, "missing"), false));
        return;
      }

      var fields = new TreeMap<String, PublicValue>();
      fields.put("expectedCount", new Int32Value(expected));
      fields.put("participantCount", new Int32Value(count));
      for (var metric : metrics) {
        fields.put(field(metric, "id"), text(metric, "method").equals("COUNT") ? new Int32Value(count)
            : new Float64Value(sum.divide(BigDecimal.valueOf(count), MathContext.DECIMAL128).doubleValue()));
      }
      output.emit("row", output("ROW", group, event.eventTime(), fields));
    }
  }
}
