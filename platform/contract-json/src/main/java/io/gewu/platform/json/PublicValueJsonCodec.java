package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.ValueType.*;
import java.math.*;
import java.util.*;
import tools.jackson.databind.JsonNode;

/**
 * Explicit declaration-driven transport. No inference of numeric strings, defaults, rounding, units
 * or references.
 */
public final class PublicValueJsonCodec {
  /** 定时器等平台材料用既有闭集类型标签保留精度与显式 null。 */
  public String encodeTagged(PublicValue value) {
    return JsonSupport.write(RecordWire.writeStable(Objects.requireNonNull(value)));
  }

  public PublicValue decodeTagged(String json) {
    var value = (PublicValue) PlanningValues.readValue(JsonSupport.parse(json), "");
    if (!encodeTagged(value).equals(json)) throw new WireException("", "tagged value is not canonical");
    return value;
  }

  public PublicValue decode(String json, ValueType type) {
    return read(JsonSupport.parse(json), Objects.requireNonNull(type), "", 0);
  }

  public String encode(PublicValue value, ValueType type) {
    return checkedWire(wire(Objects.requireNonNull(value), 0), value, type);
  }

  /** 持久事件时间状态按字段名递归排序，保证 Worker 与控制面生成相同的字节。 */
  public String encodeCanonical(PublicValue value, ValueType type) {
    return checkedWire(RecordWire.orderedJson(wire(Objects.requireNonNull(value), 0)), value, type);
  }

  /** 恢复已校验摘要的状态，只兼容旧编码的对象字段顺序，保留严格的数值和结构表示。 */
  public PublicValue decodeStored(String json, ValueType type) {
    JsonNode stored = JsonSupport.parse(json);
    var value = read(stored, Objects.requireNonNull(type), "", 0);
    if (!json.equals(JsonSupport.write(inStoredOrder(wire(value, 0), stored)))) {
      throw new WireException("", "stored value differs from declared wire representation");
    }
    return value;
  }

  private static Object inStoredOrder(Object encoded, JsonNode stored) {
    if (encoded instanceof Map<?, ?> fields) {
      var ordered = new LinkedHashMap<String, Object>();
      for (String key : stored.propertyNames()) {
        ordered.put(key, inStoredOrder(fields.get(key), stored.get(key)));
      }
      return ordered;
    }
    if (encoded instanceof List<?> elements) {
      var ordered = new ArrayList<>();
      for (int i = 0; i < elements.size(); i++) {
        ordered.add(inStoredOrder(elements.get(i), stored.get(i)));
      }
      return ordered;
    }
    return encoded;
  }

  private String checkedWire(Object wire, PublicValue value, ValueType type) {
    String encoded = JsonSupport.write(wire);
    PublicValue checked = decode(encoded, type);
    if (!checked.equals(value)) throw new WireException("", "value differs from declared type");
    return encoded;
  }

  private PublicValue read(JsonNode n, ValueType t, String p, int depth) {
    if (depth > 64) throw new WireException(p, "value nesting exceeds profile");
    if (t instanceof NullableType nt) {
      return n.isNull() ? NullValue.INSTANCE : read(n, nt.type(), p, depth + 1);
    }
    if (n.isNull()) throw new WireException(p, "null is not permitted");
    try {
      if (t instanceof Primitive primitive)
        return switch (primitive) {
          case BOOLEAN -> {
            if (!n.isBoolean()) throw new WireException(p, "boolean required");
            yield new BooleanValue(n.booleanValue());
          }
          case STRING -> new TextValue(JsonSupport.string(n, p));
          case INT32 -> new Int32Value(JsonSupport.integer(n, p));
          case INT64 -> new Int64Value(Long.parseLong(decimalInteger(n, p)));
          case FLOAT64 -> {
            if (!n.isNumber()) throw new WireException(p, "number required");
            yield new Float64Value(n.doubleValue());
          }
          case BYTES -> {
            String s = JsonSupport.string(n, p);
            byte[] b = Base64.getDecoder().decode(s);
            if (!Base64.getEncoder().encodeToString(b).equals(s))
              throw new WireException(p, "canonical base64 required");
            yield new BytesValue(b);
          }
          case TIMESTAMP -> {
            JsonSupport.fields(
                n,
                p,
                Set.of("epochSeconds", "nanoAdjustment"),
                Set.of("epochSeconds", "nanoAdjustment"));
            yield new TimestampValue(
                Long.parseLong(
                    decimalInteger(n.get("epochSeconds"), JsonSupport.child(p, "epochSeconds"))),
                JsonSupport.integer(
                    n.get("nanoAdjustment"), JsonSupport.child(p, "nanoAdjustment")));
          }
        };
      if (t instanceof DecimalType d) {
        String s = JsonSupport.string(n, p);
        // At most: sign + zero before decimal point + dot + precision digits.
        // Decimal is a JSON string, so Jackson's numeric-token limit does not protect this path.
        if (s.length() > d.precision() + 3) {
          throw new WireException(p, "WIRE_LIMIT", "decimal string exceeds declared digit budget");
        }
        if (!s.matches("-?(0|[1-9][0-9]*)([.][0-9]+)?"))
          throw new WireException(p, "plain canonical decimal string required");
        int dot = s.indexOf('.');
        int scale = dot < 0 ? 0 : s.length() - dot - 1;
        int significantDigits = 0;
        boolean nonZeroSeen = false;
        for (int i = s.charAt(0) == '-' ? 1 : 0; i < s.length(); i++) {
          char digit = s.charAt(i);
          if (digit == '.') continue;
          if (digit != '0') nonZeroSeen = true;
          if (nonZeroSeen) significantDigits++;
        }
        if (scale != d.scale() || significantDigits > d.precision()) {
          throw new WireException(p, "decimal precision/scale mismatch; no implicit rounding");
        }
        BigDecimal b = new BigDecimal(s);
        if ((s.startsWith("-") && b.signum() == 0)
            || b.precision() > d.precision()
            || b.scale() != d.scale())
          throw new WireException(p, "decimal precision/scale mismatch; no implicit rounding");
        return new DecimalValue(b);
      }
      if (t instanceof ArrayType a) {
        if (!n.isArray()) throw new WireException(p, "array required");
        List<PublicValue> values = new ArrayList<>();
        for (int i = 0; i < n.size(); i++)
          values.add(read(n.get(i), a.elementType(), p + "/" + i, depth + 1));
        return new ListValue(values);
      }
      if (t instanceof ObjectType o) {
        Set<String> required = new HashSet<>();
        o.fields()
            .forEach(
                (name, f) -> {
                  if (f.required()) required.add(name);
                });
        if (!n.isObject()) throw new WireException(p, "object required");
        for (String key : n.propertyNames())
          if (!o.fields().containsKey(key))
            throw new WireException(JsonSupport.child(p, key), "unknown field");
        Map<String, PublicValue> values = new LinkedHashMap<>();
        for (var f : o.fields().entrySet()) {
          String key = f.getKey();
          if (!n.has(key)) {
            if (required.contains(key))
              throw new WireException(JsonSupport.child(p, key), "required field missing");
            continue;
          }
          values.put(
              key, read(n.get(key), f.getValue().type(), JsonSupport.child(p, key), depth + 1));
        }
        return new ObjectValue(values);
      }
      throw new WireException(p, "unsupported type");
    } catch (WireException e) {
      throw e;
    } catch (IllegalArgumentException e) {
      throw new WireException(p, "value is outside declared representation/range");
    }
  }

  private String decimalInteger(JsonNode n, String p) {
    String s = JsonSupport.string(n, p);
    if (!s.matches("0|-?[1-9][0-9]*"))
      throw new WireException(p, "canonical integer string required");
    return s;
  }

  private Object wire(PublicValue v, int depth) {
    if (depth > 64) throw new WireException("", "value nesting exceeds profile");
    if (v == NullValue.INSTANCE) return null;
    if (v instanceof BooleanValue x) return x.value();
    if (v instanceof TextValue x) return x.value();
    if (v instanceof Int32Value x) return x.value();
    if (v instanceof Int64Value x) return Long.toString(x.value());
    if (v instanceof DecimalValue x) return x.value().toPlainString();
    if (v instanceof Float64Value x) return x.value();
    if (v instanceof BytesValue x) return Base64.getEncoder().encodeToString(x.value());
    if (v instanceof TimestampValue x)
      return Map.of(
          "epochSeconds", Long.toString(x.epochSeconds()), "nanoAdjustment", x.nanoAdjustment());
    if (v instanceof ListValue x) {
      List<Object> list = new ArrayList<>();
      for (var e : x.values()) list.add(wire(e, depth + 1));
      return list;
    }
    if (v instanceof ObjectValue x) {
      Map<String, Object> map = new LinkedHashMap<>();
      x.values().forEach((k, e) -> map.put(k, wire(e, depth + 1)));
      return map;
    }
    throw new WireException("", "unsupported public value");
  }
}
