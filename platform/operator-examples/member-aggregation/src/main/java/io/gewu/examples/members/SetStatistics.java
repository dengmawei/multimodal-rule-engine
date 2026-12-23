package io.gewu.examples.members;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PortContract.FieldRequirement;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 无状态全量统计。一次只选一个成员字段，所有指标共享同一批有效成员和同一参与条件。 */
@SamplingEntry(packageId = "set-statistics", packageVersion = "2.0.0", operatorType = "collection.statistics")
public final class SetStatistics extends MemberPlan {
  private enum Method { MEAN, MIN, MAX, COUNT, SUM }

  private record Spec(String field, String unit, Map<Method, String> methods, int minimum, BigDecimal percent) {
    static Spec parse(ConfigView config) {
      var data = config.value();
      new Identity(text(data, "relation"));
      new Identity(text(data, "node"));
      check(text(data, "port").equals("members"), "COLLECTION_PORT");
      var methods = new EnumMap<Method, String>(Method.class);
      for (var row : rows(data, "metrics", 5)) {
        var id = MemberPlan.field(row, "id");
        check(!methods.containsValue(id), "DUPLICATE_FIELD/" + id);
        String name = text(row, "method");
        check(methods.put(Method.valueOf(name), id) == null, "DUPLICATE_METHOD/" + name);
      }

      var policy = data.values().containsKey("policy") ? text(data, "policy") : "ALL";
      check(Set.of("ALL", "MIN_COUNT", "COVERAGE").contains(policy), "UNKNOWN_POLICY");
      check(policy.equals("MIN_COUNT") == data.values().containsKey("minimum")
          && policy.equals("COVERAGE") == data.values().containsKey("percent"), "POLICY_ARGUMENTS");
      int minimum = policy.equals("MIN_COUNT") ? positive(data, "minimum") : 0;
      BigDecimal percent = null;
      if (policy.equals("COVERAGE")) {
        var threshold = data.values().get("percent");
        check(threshold instanceof DecimalValue n && n.value().signum() > 0
            && n.value().compareTo(BigDecimal.valueOf(100)) <= 0, "INVALID_COVERAGE");
        percent = ((DecimalValue) threshold).value();
      }
      return new Spec(MemberPlan.field(data, "field"), text(data, "unit"), Map.copyOf(methods), minimum, percent);
    }

    boolean accepts(int count, int expected) {
      if (count == 0) return false;
      if (percent != null)
        return BigDecimal.valueOf(count * 100L).compareTo(percent.multiply(BigDecimal.valueOf(expected))) >= 0;
      return count >= (minimum == 0 ? expected : minimum);
    }

    boolean sum() { return methods.containsKey(Method.SUM); }
  }

  @Override public PortShape describePorts(ConfigView config) {
    var spec = Spec.parse(config);
    var fields = new ArrayList<FieldRequirement>();
    fields.add(new FieldRequirement("sampleGroup", STRING, false));
    fields.add(new FieldRequirement("expectedCount", INT32, false));
    fields.add(new FieldRequirement("participantCount", INT32, false));
    for (var method : Method.values()) {
      var id = spec.methods().get(method);
      if (id != null) fields.add(method == Method.COUNT ? new FieldRequirement(id, INT32, false)
          : new FieldRequirement(id, FLOAT64, false, spec.unit()));
    }
    return new PortShape(List.of(collection(true, Map.of(spec.field(), spec.unit())), port("row", false, "ROW", fields)));
  }

  @Override List<StateDescriptor> bind(Identity node, ConfigView config, FrozenRelation.Roster roster,
      EventContract source, Map<String, String> meanings) {
    var spec = Spec.parse(config);
    check(GROUP.equals(source.keySemantics()), "GROUP_KEY");
    check(spec.minimum() <= roster.members().size(), "IMPOSSIBLE_MINIMUM");
    String meaning = source.fields().get(spec.field()).meaning();
    boolean additive = columnMeaning(roster, spec.field(), true).equals(meaning);
    check(additive || columnMeaning(roster, spec.field(), false).equals(meaning), "COLLECTION_ORIGIN");
    check(!spec.sum() || additive && roster.additive(spec.field()), "SUM_FORBIDDEN/" + spec.field());
    return List.of();
  }

  @Override public Aggregate create(ResolvedNode node, OperatorContext context) {
    var roster = FrozenRelation.load(node, context);
    var spec = Spec.parse(node.canonicalConfig());
    check(!spec.sum() || roster.additive(spec.field()), "SUM_FORBIDDEN/" + spec.field());
    return new Aggregate(context, roster, spec);
  }

  public record Aggregate(OperatorContext context, FrozenRelation.Roster roster, Spec spec)
      implements SamplingGroupOperator {
    public void open() {}
    public void close() {}

    @Override public void onSamplingGroup(SamplingGroup group, OutputCollector output) {
      var event = input(context, group, roster, "members", "COLLECTION");
      var payload = event.payload();
      int expected = roster.members().size();
      check(event.entityKey().equals(group.businessKey()) && text(payload, "snapshot").equals(roster.digest()),
          "COLLECTION_OWNER");
      check(new Int32Value(expected).equals(payload.values().get("expectedCount")), "EXPECTED_COUNT_CHANGED");
      int age = ((Int32Value) payload.values().get("ageMs")).value();
      var column = ((ListValue) payload.values().get(spec.field())).values();
      check(age > 0 && column.size() == expected, "INCOMPLETE_COLLECTION");

      // 缺报与过期必须有占位行。重复成员、未知成员或时效标志冲突属于交接失败，不能改用较小分母。
      var seen = new HashSet<String>();
      var missing = new TreeMap<String, String>();
      var sum = BigDecimal.ZERO;
      double min = Double.POSITIVE_INFINITY;
      double max = Double.NEGATIVE_INFINITY;
      for (var item : column) {
        var row = object(item, "MEMBER_ROW");
        String member = text(row, "member");
        check(roster.members().contains(member) && seen.add(member), "INVALID_MEMBER/" + member);
        var value = row.values().get("value");
        String status = status(row.values().get("at"), value, event.eventTime(), age);
        check(status.equals(text(row, "status")), "INVALID_STATUS/" + member);
        if (!status.equals("VALID")) {
          missing.put(member, status);
          continue;
        }
        double number = ((Float64Value) value).value();
        sum = sum.add(BigDecimal.valueOf(number));
        min = Math.min(min, number);
        max = Math.max(max, number);
      }

      int count = expected - missing.size();
      if (!spec.accepts(count, expected)) {
        context.diagnose(diagnostic("WAITING_MEMBERS", count + "/" + expected + " " + missing, false));
        return;
      }

      var fields = new TreeMap<String, PublicValue>();
      fields.put("expectedCount", new Int32Value(expected));
      fields.put("participantCount", new Int32Value(count));
      for (var metric : spec.methods().entrySet()) {
        PublicValue result = switch (metric.getKey()) {
          case COUNT -> new Int32Value(count);
          case MIN -> new Float64Value(min);
          case MAX -> new Float64Value(max);
          case SUM -> new Float64Value(sum.doubleValue());
          case MEAN -> new Float64Value(sum.divide(BigDecimal.valueOf(count), MathContext.DECIMAL128).doubleValue());
        };
        fields.put(metric.getValue(), result);
      }
      output.emit("row", output("ROW", group, event.eventTime(), fields));
    }
  }
}
