package io.gewu.examples.conditions;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import java.math.BigDecimal;
import java.util.*;
import static io.gewu.examples.conditions.ConditionPlan.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 右值只允许冻结字面量或同一输入契约中的字段，不能引用本节点其他判断。 */
record Predicate(String field, String op, String other, PublicValue constant) {
  record Outcome(String value, String reason) {
    static Outcome known(boolean result) { return new Outcome(result ? "TRUE" : "FALSE", ""); }
    static Outcome unknown(String reason) { return new Outcome("UNKNOWN", reason); }
  }

  static Predicate parse(ObjectValue row, String path, Map<String, PortContract.FieldRequirement> fields) {
    var left = reference(row, "field", path, fields);
    var op = text(row, "op", path);
    if (op.equals("AVAILABLE")) {
      keys(row, path, "field", "op");
      return new Predicate(left.path(), op, null, null);
    }

    boolean numeric = left.type() instanceof ValueType.DecimalType || left.type() == FLOAT64
        || left.type() == INT32 || left.type() == INT64;
    check(numeric ? Set.of("GT", "GE", "LT", "LE", "EQ", "NE").contains(op)
        : (left.type() == STRING || left.type() == BOOLEAN) && Set.of("EQ", "NE", "IN").contains(op),
        path + "/op", "比较方式与字段类型不符");
    if (row.values().containsKey("other")) {
      keys(row, path, "field", "op", "other");
      var right = reference(row, "other", path, fields);
      check(!op.equals("IN") && left.type().equals(right.type()), path + "/other", "左右字段类型不符");
      check(Objects.equals(left.unit(), right.unit()), path + "/other", "左右字段单位不符");
      return new Predicate(left.path(), op, right.path(), null);
    }

    keys(row, path, "field", "op", "value", "unit");
    var value = row.values().get("value");
    if (numeric) {
      check(value instanceof DecimalValue, path + "/value", "需要数值常量");
      check(left.unit().equals(text(row, "unit", path)), path + "/unit", "常量与 " + left.path() + " 单位不符");
    } else {
      check(!row.values().containsKey("unit"), path + "/unit", "非数值无需单位");
      if (op.equals("IN")) {
        check(value instanceof ListValue list && !list.values().isEmpty() && list.values().size() <= 32
            && list.values().stream().allMatch(v -> compatible(left.type(), v)), path + "/value", "需要同类型非空集合");
      } else {
        check(compatible(left.type(), value), path + "/value", "常量类型不符");
      }
    }
    return new Predicate(left.path(), op, null, value);
  }

  private static boolean compatible(ValueType type, PublicValue value) {
    return type == STRING ? value instanceof TextValue : value instanceof BooleanValue;
  }

  static PortContract.FieldRequirement reference(ObjectValue row, String key, String path,
      Map<String, PortContract.FieldRequirement> fields) {
    var name = text(row, key, path);
    var field = fields.get(name);
    check(field != null, path + "/" + key, "未声明的上游字段 " + name);
    return field;
  }

  Outcome test(Map<String, PublicValue> values) {
    var left = values.get(field);
    boolean missing = left == null || left instanceof NullValue;
    if (op.equals("AVAILABLE")) return Outcome.known(!missing);
    if (missing) return Outcome.unknown("MISSING/" + field);

    var right = other == null ? constant : values.get(other);
    if (right == null || right instanceof NullValue) return Outcome.unknown("MISSING/" + other);
    if (right instanceof ListValue list) return Outcome.known(list.values().contains(left));
    if (left instanceof TextValue || left instanceof BooleanValue)
      return Outcome.known(left.equals(right) == op.equals("EQ"));

    int order = number(left).compareTo(number(right));
    return Outcome.known(switch (op) {
      case "GT" -> order > 0;
      case "GE" -> order >= 0;
      case "LT" -> order < 0;
      case "LE" -> order <= 0;
      case "EQ" -> order == 0;
      case "NE" -> order != 0;
      default -> throw new IllegalArgumentException("无效比较方式");
    });
  }

  private static BigDecimal number(PublicValue value) {
    if (value instanceof DecimalValue n) return n.value();
    if (value instanceof Float64Value n) return BigDecimal.valueOf(n.value());
    if (value instanceof Int32Value n) return BigDecimal.valueOf(n.value());
    if (value instanceof Int64Value n) return BigDecimal.valueOf(n.value());
    throw new IllegalArgumentException("需要数值输入");
  }
}
