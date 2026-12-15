package io.gewu.platform.contracts;

import java.util.*;

/**
 * Explicit transport type declaration; not a replacement for EventContract or complete JSON Schema.
 */
public sealed interface ValueType
    permits ValueType.Primitive,
        ValueType.DecimalType,
        ValueType.ObjectType,
        ValueType.ArrayType,
        ValueType.NullableType {
  enum Primitive implements ValueType {
    BOOLEAN,
    STRING,
    INT32,
    INT64,
    FLOAT64,
    TIMESTAMP,
    BYTES
  }

  record DecimalType(int precision, int scale) implements ValueType {
    public DecimalType {
      if (precision < 1 || precision > 10000 || scale < 0 || scale > precision)
        throw new IllegalArgumentException("invalid decimal declaration");
    }
  }

  record FieldSpec(ValueType type, boolean required) {
    public FieldSpec {
      Checks.required(type, "field type");
    }
  }

  record ObjectType(Map<String, FieldSpec> fields) implements ValueType {
    public ObjectType {
      fields = Collections.unmodifiableMap(new LinkedHashMap<>(Checks.required(fields, "fields")));
      fields.forEach(
          (k, v) -> {
            Checks.required(k, "field");
            Checks.required(v, "spec");
          });
    }
  }

  record ArrayType(ValueType elementType) implements ValueType {
    public ArrayType {
      Checks.required(elementType, "elementType");
    }
  }

  record NullableType(ValueType type) implements ValueType {
    public NullableType {
      Checks.required(type, "type");
      if (type instanceof NullableType) throw new IllegalArgumentException("nested nullable type");
    }
  }
}
