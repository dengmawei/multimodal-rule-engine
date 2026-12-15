package io.gewu.examples.mode;

import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.ChangeMode.UPSERT;
import static io.gewu.platform.contracts.ValueType.Primitive.BOOLEAN;
import static io.gewu.platform.contracts.ValueType.Primitive.INT64;
import static io.gewu.platform.contracts.ValueType.Primitive.STRING;
import static io.gewu.platform.contracts.ValueType.Primitive.TIMESTAMP;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract;
import io.gewu.platform.contracts.ValueType;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class ModeContracts {
  static final EventContract.KeySemantics DEVICE = IntervalCoverageContract.modeContract().keySemantics();
  static final ValueType SCALE_8_RATIO = new ValueType.DecimalType(9, 8);
  static final EventContract SNAPSHOT = contract("equipmentStatus", UPSERT,
      Map.of("effectiveTime", field(TIMESTAMP), "fault", field(new ValueType.NullableType(BOOLEAN)),
          "motorOn", field(new ValueType.NullableType(BOOLEAN))), Set.of("GOOD", "UNKNOWN", "BAD"));
  static final EventContract CHANGE = contract("modeChange", UPSERT,
      Map.of("effectiveTime", field(TIMESTAMP), "mode", field(STRING)), Set.of("GOOD", "UNKNOWN"));
  static final EventContract REPORT = contract("periodModeReport", APPEND, Map.ofEntries(
      Map.entry("periodId", field(STRING)), Map.entry("coverageDomain", field(STRING)),
      Map.entry("start", field(TIMESTAMP)), Map.entry("end", field(TIMESTAMP)),
      Map.entry("closedThrough", field(TIMESTAMP)), Map.entry("idleMillis", field(INT64)),
      Map.entry("runningMillis", field(INT64)), Map.entry("faultMillis", field(INT64)),
      Map.entry("unknownMillis", field(INT64)), Map.entry("validMillis", field(INT64)),
      Map.entry("totalMillis", field(INT64)), Map.entry("validRatio", field(SCALE_8_RATIO)),
      Map.entry("runningRatio", field(SCALE_8_RATIO)), Map.entry("completeness", field(STRING))),
      Set.of("GOOD", "PARTIAL"));

  private ModeContracts() {}

  private static EventContract contract(String kind, EventContract.ChangeMode change,
      Map<String, EventContract.Field> fields, Set<String> qualities) {
    boolean update = change == UPSERT;
    return new EventContract(new Identity(kind + "-v1"), Set.of(kind), fields, DEVICE,
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000,
            update ? Map.of("effectiveTime", "effectiveTime") : Map.of("periodStart", "start", "periodEnd", "end")),
        new EventContract.ChangeSemantics(Set.of(change), update ? List.of("entityKey") : List.of(), true), qualities);
  }

  private static EventContract.Field field(ValueType type) {
    return new EventContract.Field(type, true, null, null);
  }

  static ValueType.FieldSpec required(ValueType type) {
    return new ValueType.FieldSpec(type, true);
  }
}
