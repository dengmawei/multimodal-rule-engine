package io.gewu.examples.conditions;

import io.gewu.examples.conditions.Predicate.Outcome;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import static io.gewu.platform.contracts.EventContract.ChangeMode.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 每项独立从原输入取值，保留同值新修订和失效依据。没有候选计时或告警开关。 */
public final class NamedCondition extends ConditionPlan {
  private record Rule(String id, String requires, String validUntil, boolean availabilityOnly, boolean all, boolean negate,
      List<Predicate> terms) {
    Outcome evaluate(EventRecord event) {
      var values = event.payload().values();
      var flags = event.quality().flags();
      // 上游可明确报告“成员不齐”并把测量质量标为未知，此时仍可判断覆盖状态。
      if (flags.contains("BAD") || flags.contains("UNKNOWN") && !availabilityOnly)
        return Outcome.unknown("UNAVAILABLE");
      if (requires != null && !new BooleanValue(true).equals(values.get(requires)))
        return Outcome.unknown("REQUIREMENT/" + requires);
      if (validUntil != null) {
        if (!(values.get(validUntil) instanceof TimestampValue end)) return Outcome.unknown("MISSING/" + validUntil);
        if (!event.eventTime().instant().isBefore(end.instant())) return Outcome.unknown("EXPIRED/" + validUntil);
      }
      return combine(values);
    }

    /** 全部满足遇假、任一满足遇真即可确定结果，其余情况保留首个未知原因。 */
    Outcome combine(Map<String, PublicValue> values) {
      Outcome unknown = null;
      for (var term : terms) {
        var result = term.test(values);
        if (result.value().equals("UNKNOWN")) {
          if (unknown == null) unknown = result;
        } else if (result.value().equals("TRUE") != all) {
          return Outcome.known(all == negate);
        }
      }
      return unknown == null ? Outcome.known(all != negate) : unknown;
    }
  }

  private record Spec(List<PortContract.FieldRequirement> fields, Map<String, Rule> rules, List<String> exclusive) {}

  private static List<ObjectValue> rows(ObjectValue row, String key, String path) {
    if (row.values().get(key) instanceof ListValue list && !list.values().isEmpty() && list.values().size() <= 32
        && list.values().stream().allMatch(ObjectValue.class::isInstance))
      return list.values().stream().map(ObjectValue.class::cast).toList();
    throw new Invalid(path + "/" + key, "需要 1 至 32 个对象");
  }

  private static ValueType decimal(ObjectValue row, String path) {
    try {
      if (row.values().get("precision") instanceof DecimalValue p && row.values().get("scale") instanceof DecimalValue s)
        return new ValueType.DecimalType(p.value().intValueExact(), s.value().intValueExact());
    } catch (ArithmeticException | IllegalArgumentException invalid) {
      throw new Invalid(path, "十进制精度或小数位无效");
    }
    throw new Invalid(path, "缺少十进制精度和小数位");
  }

  private static Spec parse(ObjectValue config) {
    keys(config, "", "kind", "fields", "conditions", "exclusive");
    var fields = new LinkedHashMap<String, PortContract.FieldRequirement>();
    var availability = new HashSet<String>();
    for (var row : rows(config, "fields", "")) {
      String path = "/fields/" + fields.size();
      String name = id(row, "id", path);
      String type = text(row, "type", path);
      ValueType valueType = switch (type) {
        case "DECIMAL" -> decimal(row, path);
        case "AVAILABILITY" -> {
          availability.add(name);
          yield BOOLEAN;
        }
        case "FLOAT64", "INT32", "INT64", "BOOLEAN", "STRING", "TIMESTAMP" -> ValueType.Primitive.valueOf(type);
        default -> throw new Invalid(path + "/type", "不支持的字段类型");
      };
      String unit = null;
      if (valueType == BOOLEAN || valueType == STRING || valueType == TIMESTAMP) {
        keys(row, path, "id", "type");
      } else {
        if (valueType instanceof ValueType.DecimalType) keys(row, path, "id", "type", "precision", "scale", "unit");
        else keys(row, path, "id", "type", "unit");
        unit = text(row, "unit", path);
      }
      check(fields.put(name, new PortContract.FieldRequirement(name, valueType, true, unit)) == null,
          path + "/id", "重复字段");
    }

    var rules = new LinkedHashMap<String, Rule>();
    for (var row : rows(config, "conditions", "")) {
      String path = "/conditions/" + rules.size();
      keys(row, path, "id", "requires", "validUntil", "all", "any", "not");
      String name = id(row, "id", path);
      check(!rules.containsKey(name), path + "/id", "重复判断标识 " + name);
      String requires = optionalField(row, path, fields, "requires", BOOLEAN);
      String validUntil = optionalField(row, path, fields, "validUntil", TIMESTAMP);
      boolean all = row.values().containsKey("all");
      check(all != row.values().containsKey("any"), path, "必须选择全部或任一");
      var negate = row.values().getOrDefault("not", new BooleanValue(false));
      check(negate instanceof BooleanValue, path + "/not", "取反必须为布尔值");
      var terms = new ArrayList<Predicate>();
      String group = all ? "all" : "any";
      for (var term : rows(row, group, path))
        terms.add(Predicate.parse(term, path + "/" + group + "/" + terms.size(), fields));
      boolean availabilityOnly = terms.stream().allMatch(term -> availability.contains(term.field())
          && (term.other() == null || availability.contains(term.other())));
      rules.put(name, new Rule(name, requires, validUntil, availabilityOnly, all, ((BooleanValue) negate).value(), terms));
    }

    var pair = new ArrayList<String>();
    if (config.values().containsKey("exclusive")) {
      var value = config.values().get("exclusive");
      check(value instanceof ListValue list && list.values().size() == 2, "/exclusive", "需要两个互斥判断");
      for (var item : ((ListValue) value).values()) {
        check(item instanceof TextValue name && rules.containsKey(name.value()) && !pair.contains(name.value()),
            "/exclusive", "需要两个已声明且不同的判断");
        pair.add(((TextValue) item).value());
      }
      check(!overlap(rules.get(pair.get(0)), rules.get(pair.get(1)), fields),
          "/exclusive", "互斥条件存在重叠 " + pair);
    }
    return new Spec(List.copyOf(fields.values()), rules, pair);
  }

  private static String optionalField(ObjectValue row, String path, Map<String, PortContract.FieldRequirement> fields,
      String key, ValueType type) {
    if (!row.values().containsKey(key)) return null;
    var field = Predicate.reference(row, key, path, fields);
    check(field.type().equals(type), path + "/" + key, "数据前提类型不符");
    return field.path();
  }

  /** 同字段常量之间真值不变。只用字段可表示的端点或邻值作证，避免把整数间的空隙判成冲突。 */
  private static boolean overlap(Rule first, Rule second, Map<String, PortContract.FieldRequirement> fields) {
    var field = first.terms().get(0).field();
    var type = fields.get(field).type();
    var probes = new HashSet<PublicValue>();
    if (type == BOOLEAN) {
      probes.add(new BooleanValue(true));
      probes.add(new BooleanValue(false));
    }
    for (var rule : List.of(first, second)) {
      for (var term : rule.terms()) {
        if (!term.field().equals(field) || term.other() != null) return false;
        if (term.constant() instanceof DecimalValue n) addNeighbors(probes, type, n.value());
        else if (term.constant() instanceof ListValue list) probes.addAll(list.values());
        else if (term.constant() != null) probes.add(term.constant());
      }
    }
    if (type == STRING) {
      var other = new TextValue("");
      while (probes.contains(other)) other = new TextValue(other.value() + "_");
      probes.add(other);
    }
    for (var probe : probes) {
      var values = Map.of(field, probe);
      if (first.combine(values).value().equals("TRUE") && second.combine(values).value().equals("TRUE")) return true;
    }
    return false;
  }

  private static void addNeighbors(Set<PublicValue> probes, ValueType type, BigDecimal bound) {
    if (type == FLOAT64) {
      double n = bound.doubleValue();
      for (double v : new double[]{Math.nextDown(n), n, Math.nextUp(n), 0})
        if (Double.isFinite(v)) probes.add(new Float64Value(v));
      return;
    }
    int scale = type instanceof ValueType.DecimalType decimal ? decimal.scale() : 0;
    var floor = bound.setScale(scale, RoundingMode.FLOOR);
    for (var value : List.of(floor.subtract(floor.ulp()), floor, floor.add(floor.ulp()), BigDecimal.ZERO)) {
      if (type instanceof ValueType.DecimalType decimal) {
        if (value.precision() <= decimal.precision()) probes.add(new DecimalValue(value));
      } else if (type == INT32 && value.unscaledValue().bitLength() <= 31) {
        probes.add(new Int32Value(value.intValueExact()));
      } else if (type == INT64 && value.unscaledValue().bitLength() <= 63) {
        probes.add(new Int64Value(value.longValueExact()));
      }
    }
  }

  @Override public PortShape describePorts(ConfigView config) {
    var data = config.value();
    var spec = parse(data);
    var kind = kind(data);
    return new PortShape(List.of(port("in", kind, spec.fields(), Set.of(APPEND, UPSERT), false),
        port("out", kind, spec.fields(), Set.of(APPEND, UPSERT), false)));
  }

  @Override EventContract output(ObjectValue config, EventContract input) {
    var spec = parse(config);
    var fields = new LinkedHashMap<>(input.fields());
    for (var name : spec.rules().keySet()) {
      check(!fields.containsKey(RESULT + name) && !fields.containsKey(REASON + name),
          "/conditions", "判断字段冲突 " + name);
      fields.put(RESULT + name, stringField("condition.result"));
      fields.put(REASON + name, stringField("condition.reason"));
    }
    if (!spec.exclusive().isEmpty())
      check(fields.put("conditionConflict", stringField("同时成立的互斥判断")) == null, "/exclusive", "冲突字段已存在");
    return new EventContract(new Identity("named-condition"), input.recordKinds(), fields, input.keySemantics(),
        input.timeSemantics(), input.changeSemantics(), input.qualityCodes());
  }

  @Override public Operator create(ResolvedNode node, OperatorContext context) {
    var spec = parse(node.canonicalConfig().value());
    return (Callback) (input, output) -> {
      var event = input.event();
      if (!(event.change() instanceof RecordChange.Append || event.change() instanceof RecordChange.Upsert))
        throw new IllegalArgumentException("不支持删除或撤回");
      var fields = new LinkedHashMap<>(event.payload().values());
      for (var rule : spec.rules().values()) {
        var result = rule.evaluate(event);
        fields.put(RESULT + rule.id(), new TextValue(result.value()));
        fields.put(REASON + rule.id(), new TextValue(result.reason()));
      }

      // 双真不能由条件节点任选其一。沿完整流交由告警节点保持开关并中止候选。
      if (!spec.exclusive().isEmpty()) {
        boolean conflict = spec.exclusive().stream().allMatch(id -> new TextValue("TRUE").equals(fields.get(RESULT + id)));
        fields.put("conditionConflict", new TextValue(conflict ? String.join("/", spec.exclusive()) : ""));
        if (conflict) context.diagnose(new Diagnostic("CONDITION_CONFLICT", Diagnostic.Severity.WARNING,
            Diagnostic.Phase.CONTRACT, new Diagnostic.Location(null, "/exclusive", null),
            "互斥判断同时成立 " + spec.exclusive(), null, false, event.eventId()));
      }

      output.emit("out", new OutputRecord(event.recordKind(), event.entityKey(), event.eventTime(),
          new ObjectValue(fields), event.quality(), event.change()));
    };
  }
}
