package io.gewu.platform.contracts;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/**
 * Framework-free immutable value tree. Wire interpretation always requires a declared ValueType.
 */
public sealed interface PublicValue
    permits PublicValue.BooleanValue,
        PublicValue.TextValue,
        PublicValue.Int32Value,
        PublicValue.Int64Value,
        PublicValue.DecimalValue,
        PublicValue.Float64Value,
        PublicValue.TimestampValue,
        PublicValue.BytesValue,
        PublicValue.ObjectValue,
        PublicValue.ListValue,
        PublicValue.NullValue {
  record BooleanValue(boolean value) implements PublicValue {}

  record TextValue(String value) implements PublicValue {
    public TextValue {
      Checks.required(value, "text value");
    }
  }

  record Int32Value(int value) implements PublicValue {}

  record Int64Value(long value) implements PublicValue {}

  record DecimalValue(BigDecimal value) implements PublicValue {
    public DecimalValue {
      Checks.required(value, "decimal value");
      if (value.precision() > 10000 || Math.abs((long) value.scale()) > 10000)
        throw new IllegalArgumentException("decimal exceeds profile");
    }
  }

  record Float64Value(double value) implements PublicValue {
    public Float64Value {
      if (!Double.isFinite(value)) throw new IllegalArgumentException("float64 must be finite");
    }
  }

  record TimestampValue(long epochSeconds, int nanoAdjustment) implements PublicValue {
    public TimestampValue {
      if (nanoAdjustment < 0 || nanoAdjustment > 999999999)
        throw new IllegalArgumentException("invalid nanos");
      try {
        Instant.ofEpochSecond(epochSeconds, nanoAdjustment);
      } catch (java.time.DateTimeException e) {
        throw new IllegalArgumentException("timestamp out of range", e);
      }
    }

    public Instant instant() {
      return Instant.ofEpochSecond(epochSeconds, nanoAdjustment);
    }
  }

  final class BytesValue implements PublicValue {
    private final byte[] value;

    public BytesValue(byte[] value) {
      this.value = Checks.required(value, "bytes").clone();
    }

    public byte[] value() {
      return value.clone();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof BytesValue b && Arrays.equals(value, b.value);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(value);
    }
  }

  record ObjectValue(Map<String, PublicValue> values) implements PublicValue {
    public ObjectValue {
      Checks.required(values, "object");
      values.forEach(
          (k, v) -> {
            Checks.required(k, "field name");
            Checks.required(v, "field value; use NullValue");
          });
      values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    public FieldValue field(String name) {
      return values.containsKey(name) ? FieldValue.of(values.get(name)) : FieldValue.missing();
    }
  }

  record ListValue(List<PublicValue> values) implements PublicValue {
    public ListValue {
      values = List.copyOf(Checks.required(values, "list"));
    }
  }

  enum NullValue implements PublicValue {
    INSTANCE
  }
}
