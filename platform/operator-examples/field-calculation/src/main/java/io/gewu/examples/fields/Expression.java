package io.gewu.examples.fields;

import java.math.*;
import java.util.*;
import static io.gewu.examples.fields.FieldPlan.check;

/** 有界四则语法。仅允许稳定字段、$属性、十进制常量和括号，不求值任意脚本。 */
final class Expression {
  interface Evaluation {
    BigDecimal evaluate(Map<String, BigDecimal> operands);
  }

  record Term(String unit, Evaluation value) {}
  private final Map<String, String> units;
  private final String expression;
  private final Set<String> references = new TreeSet<>();
  private int index;
  final Term root;

  Expression(String expression, Map<String, String> units) {
    check(expression.length() <= 256, "EXPRESSION_LENGTH");
    this.expression = expression;
    this.units = units;
    root = sum();
    check(peek() == 0, "EXPRESSION_SYNTAX/" + index);
    check(references.stream().anyMatch(ref -> !ref.startsWith("$")), "LIVE_FIELD_REQUIRED");
  }

  Set<String> references() { return Set.copyOf(references); }

  private char peek() {
    while (index < expression.length() && Character.isWhitespace(expression.charAt(index))) index++;
    return index == expression.length() ? 0 : expression.charAt(index);
  }

  private Term sum() {
    var result = product();
    while (peek() == '+' || peek() == '-') result = binary(result, expression.charAt(index++), product());
    return result;
  }

  private Term product() {
    var result = operand();
    while (peek() == '*' || peek() == '/') result = binary(result, expression.charAt(index++), operand());
    return result;
  }

  private Term operand() {
    char c = peek();
    if (c == '(') {
      index++;
      var inner = sum();
      check(peek() == ')', "MISSING_PAREN/" + index);
      index++;
      return inner;
    }
    if (c == '-') {
      index++;
      return binary(new Term("1", values -> BigDecimal.ONE.negate()), '*', operand());
    }
    int start = index;
    if (Character.isDigit(c)) {
      while (index < expression.length() && (Character.isDigit(expression.charAt(index))
          || expression.charAt(index) == '.')) index++;
      var constant = new BigDecimal(expression.substring(start, index));
      return new Term("1", values -> constant);
    }

    if (c == '$') index++;
    while (index < expression.length() && (Character.isLetterOrDigit(expression.charAt(index))
        || expression.charAt(index) == '_')) index++;
    String name = expression.substring(start, index);
    check(units.containsKey(name), "UNKNOWN_OPERAND/" + name);
    references.add(name);
    return new Term(units.get(name), values -> values.get(name));
  }

  private static Term binary(Term left, char op, Term right) {
    String a = left.unit(), b = right.unit();
    String unit;
    if (op == '+' || op == '-') {
      check(a.equals(b), "INCOMPATIBLE_UNITS/" + a + "/" + b);
      unit = a;
    } else if (op == '/' && a.equals(b)) unit = "1";
    else if (b.equals("1")) unit = a;
    else if (op == '*' && a.equals("1")) unit = b;
    else throw new IllegalArgumentException("UNSUPPORTED_UNIT/" + a + op + b);

    // 预览没有实时值，仍遍历左右子树，逐资产拒绝可静态判定的零分母。
    return new Term(unit, values -> {
      var x = left.value().evaluate(values);
      var y = right.value().evaluate(values);
      if (op == '/' && y != null && y.signum() == 0) throw new ArithmeticException("DIVIDE_BY_ZERO");
      if (x == null || y == null) return null;
      return switch (op) {
        case '+' -> x.add(y, MathContext.DECIMAL128);
        case '-' -> x.subtract(y, MathContext.DECIMAL128);
        case '*' -> x.multiply(y, MathContext.DECIMAL128);
        case '/' -> x.divide(y, MathContext.DECIMAL128);
        default -> throw new IllegalStateException();
      };
    });
  }
}
