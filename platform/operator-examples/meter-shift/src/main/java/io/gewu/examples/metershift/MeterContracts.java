package io.gewu.examples.metershift;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract;
import io.gewu.platform.contracts.ValueType;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 表计输入和班次报告共用设备键。区间联合类型由公共契约声明。 */
final class MeterContracts {
  static final EventContract.KeySemantics DEVICE = IntervalCoverageContract.contract().keySemantics();
  static final String READ_KIND = "meterReading";
  static final String CHECKED_KIND = "checkedMeterReading";
  static final String ERROR_KIND = "meterInputError";
  static final String REPORT_KIND = "periodQuantityReport";
  static final ValueType.DecimalType READING = new ValueType.DecimalType(24, 6);
  static final ValueType.DecimalType QUANTITY = IntervalCoverageContract.QUANTITY_TYPE;
  static final ValueType.ObjectType RANGE = new ValueType.ObjectType(Map.of(
      "start", required(TIMESTAMP), "end", required(TIMESTAMP), "reason", required(STRING)));
  static final ValueType.ObjectType UNALLOCATED = new ValueType.ObjectType(Map.of(
      "intervalId", required(STRING), "start", required(TIMESTAMP), "end", required(TIMESTAMP),
      "quantity", required(QUANTITY)));
  static final EventContract SOURCE = contract(READ_KIND, Set.of("GOOD", "BAD"),
      Map.of("value", field(new ValueType.NullableType(READING), "kWh"), "generation", field(STRING, null),
          "rollovers", field(new ValueType.NullableType(INT32), null)), Map.of());
  static final EventContract CHECKED = contract(CHECKED_KIND, Set.of("GOOD", "BAD"),
      Map.of("value", field(new ValueType.NullableType(READING), "kWh"), "generation", field(STRING, null),
          "rollovers", field(new ValueType.NullableType(INT32), null), "sourceEventId", field(STRING, null),
          "invalidReason", field(new ValueType.NullableType(STRING), null)), Map.of());
  static final EventContract ERROR = contract(ERROR_KIND, Set.of("BAD"),
      Map.of("sourceEventId", field(STRING, null), "reason", field(STRING, null)), Map.of());
  static final EventContract REPORT = contract(REPORT_KIND, Set.of("GOOD", "PARTIAL"),
      Map.ofEntries(Map.entry("periodId", field(STRING, null)), Map.entry("coverageDomain", field(STRING, null)),
          Map.entry("unit", field(STRING, null)), Map.entry("start", field(TIMESTAMP, null)), Map.entry("end", field(TIMESTAMP, null)),
          Map.entry("closedThrough", field(TIMESTAMP, null)), Map.entry("knownQuantity", field(QUANTITY, null)),
          Map.entry("unknownMillis", field(INT64, "ms")), Map.entry("unknownRanges", field(new ValueType.ArrayType(RANGE), null)),
          Map.entry("outsideReport", field(new ValueType.ArrayType(RANGE), null)),
          Map.entry("unallocated", field(new ValueType.ArrayType(UNALLOCATED), null)),
          Map.entry("totalQuantity", field(new ValueType.NullableType(QUANTITY), null)),
          Map.entry("completeness", field(STRING, null))), Map.of("periodStart", "start", "periodEnd", "end"));

  private MeterContracts() {}

  private static EventContract contract(String kind, Set<String> quality, Map<String, EventContract.Field> fields,
      Map<String, String> times) {
    return new EventContract(new Identity(kind), Set.of(kind), fields, DEVICE,
        new EventContract.TimeSemantics(EVENT_TIME, "eventTime", 1_000_000, times),
        new EventContract.ChangeSemantics(Set.of(APPEND), List.of(), true), quality);
  }

  private static EventContract.Field field(ValueType type, String unit) {
    return new EventContract.Field(type, true, unit, null);
  }

  static ValueType.FieldSpec required(ValueType type) {
    return new ValueType.FieldSpec(type, true);
  }
}
