package io.gewu.examples.change;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import java.math.BigDecimal;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 入口由映射层按原始实测时刻投递。sampleId 是测点内稳定的实测身份，不能用传输序号代替。 */
public final class Measurements {
  private Measurements() {}
  static final ValueType.DecimalType NUMBER = IntervalCoverageContract.QUANTITY_TYPE;
  static final ValueType OPTIONAL_NUMBER = new ValueType.NullableType(NUMBER);
  static final ValueType OPTIONAL_TEXT = new ValueType.NullableType(STRING);
  static final ValueType OPTIONAL_LONG = new ValueType.NullableType(INT64);
  static final EventContract.KeySemantics KEY = IntervalCoverageContract.contract().keySemantics();

  public static EventContract input(boolean counter, String unit) {
    var fields = new TreeMap<String, EventContract.Field>();
    fields.put("field", field(STRING));
    fields.put("measured", field(BOOLEAN));
    fields.put("sampleId", field(STRING));
    fields.put("value", new EventContract.Field(OPTIONAL_NUMBER, true, unit, counter ? "COUNTER" : "INSTANT"));
    if (counter) {
      fields.put("generation", field(OPTIONAL_TEXT));
      fields.put("previousSample", field(OPTIONAL_TEXT));
      fields.put("rollovers", field(OPTIONAL_LONG));
      fields.put("oldTerminal", field(OPTIONAL_NUMBER));
    }
    return contract(counter ? "counterReading" : "instantReading", fields, Set.of("GOOD", "BAD"));
  }

  static EventContract contract(String kind, Map<String, EventContract.Field> fields, Set<String> quality) {
    return new EventContract(new Identity(kind + "-v1"), Set.of(kind), fields, KEY,
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true), quality);
  }

  static EventContract.Field field(ValueType type) {
    return new EventContract.Field(type, true, null, null);
  }

  static TextValue text(String value) { return new TextValue(value); }

  static String string(ObjectValue object, String key) {
    if (object.values().get(key) instanceof TextValue text && !text.value().isBlank()) return text.value();
    throw new IllegalArgumentException("TEXT_REQUIRED_" + key);
  }

  static long millis(TimestampValue value) {
    if (value.nanoAdjustment() % 1_000_000 != 0) throw new IllegalArgumentException("MILLISECONDS_REQUIRED");
    return value.instant().toEpochMilli();
  }

  static TimestampValue stamp(long millis) {
    return new TimestampValue(Math.floorDiv(millis, 1000), Math.floorMod(millis, 1000) * 1_000_000);
  }

  static BigDecimal exact(BigDecimal number) {
    var result = number.setScale(NUMBER.scale());
    if (result.precision() > NUMBER.precision()) throw new IllegalArgumentException("DECIMAL_OVERFLOW");
    return result;
  }

  static PublicValue decimal(BigDecimal value) {
    return value == null ? NullValue.INSTANCE : new DecimalValue(exact(value));
  }

  static OutputRecord output(String kind, PublicValue key, long publication,
      Map<String, PublicValue> fields, String quality) {
    return new OutputRecord(kind, key, stamp(publication), new ObjectValue(fields),
        new Quality(Set.of(quality), null, List.of()), new RecordChange.Append());
  }
}
