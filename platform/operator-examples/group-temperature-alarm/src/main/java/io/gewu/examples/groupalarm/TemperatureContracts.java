package io.gewu.examples.groupalarm;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.ValueType;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.ChangeMode.UPSERT;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 生产者与消费者共用字段契约，关系节点是设备键切换至机组键的唯一位置。 */
final class TemperatureContracts {
  static final EventContract.KeySemantics DEVICE =
      new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key"));
  static final EventContract.KeySemantics GROUP =
      new EventContract.KeySemantics("group", List.of("entityKey"), new Identity("group-key"));
  static final ValueType.DecimalType TEMPERATURE = new ValueType.DecimalType(18, 2);
  static final ValueType.DecimalType MEAN = new ValueType.DecimalType(24, 6);
  static final ValueType.ObjectType MEMBER = new ValueType.ObjectType(Map.of(
      "deviceId", required(STRING), "status", required(STRING),
      "sampleTime", required(new ValueType.NullableType(TIMESTAMP)),
      "temperature", required(new ValueType.NullableType(TEMPERATURE))));

  static final EventContract SOURCE = contract("measurement", DEVICE, APPEND, Set.of("GOOD", "BAD"),
      Map.of("value", field(new ValueType.NullableType(TEMPERATURE), "K")));
  static final EventContract GOOD_MEASUREMENT = contract("qualified-temperature", DEVICE, APPEND, Set.of("GOOD"),
      Map.of("value", field(TEMPERATURE, "K"), "sourceEventId", field(STRING, null)));
  static final EventContract CELSIUS = contract("celsius-temperature", DEVICE, APPEND, Set.of("GOOD"),
      Map.of("temperature", field(TEMPERATURE, "Cel"), "sourceEventId", field(STRING, null)));
  static final EventContract RELATED = contract("group-temperature-sample", GROUP, APPEND, Set.of("GOOD"),
      Map.of("groupId", field(STRING, null), "deviceId", field(STRING, null),
          "temperature", field(TEMPERATURE, "Cel"), "sourceEventId", field(STRING, null)));
  static final EventContract ERROR = contract("temperature-input-error", DEVICE, APPEND, Set.of("BAD"),
      Map.of("deviceId", field(STRING, null), "sourceEventId", field(STRING, null), "reason", field(STRING, null)));
  static final EventContract ASSOCIATION =
      contract("group-temperature-snapshot", GROUP, UPSERT, Set.of("GOOD", "UNKNOWN"), snapshotFields());
  static final EventContract CONDITION =
      contract("group-temperature-condition", GROUP, UPSERT, Set.of("GOOD", "UNKNOWN"), conditionFields());
  static final EventContract ALARM = contract("temperature-alarm", GROUP, APPEND, Set.of("GOOD"),
      Map.of("groupId", field(STRING, null), "episodeId", field(STRING, null), "eventId", field(STRING, null),
          "transition", field(STRING, null), "effectiveTime", field(TIMESTAMP, null), "triggeredAt", field(TIMESTAMP, null)));

  private TemperatureContracts() {}

  private static Map<String, EventContract.Field> snapshotFields() {
    return Map.of("groupId", field(STRING, null), "effectiveTime", field(TIMESTAMP, null),
        "members", field(new ValueType.ArrayType(MEMBER), null), "membersComplete", field(BOOLEAN, null),
        "meanTemperature", field(new ValueType.NullableType(MEAN), "Cel"));
  }

  private static Map<String, EventContract.Field> conditionFields() {
    var fields = new HashMap<>(snapshotFields());
    fields.put("condition", field(STRING, null));
    return fields;
  }

  private static EventContract contract(String kind, EventContract.KeySemantics keys, EventContract.ChangeMode change,
      Set<String> quality, Map<String, EventContract.Field> fields) {
    var businessTimes = fields.containsKey("effectiveTime") ? Map.of("effective", "effectiveTime") : Map.<String, String>of();
    return new EventContract(new Identity(kind), Set.of(kind), fields, keys,
        new EventContract.TimeSemantics(EVENT_TIME, "eventTime", 1_000_000, businessTimes),
        new EventContract.ChangeSemantics(Set.of(change), change == UPSERT ? List.of("groupId") : List.of(), true), quality);
  }

  static EventContract.Field field(ValueType type, String unit) {
    return new EventContract.Field(type, true, unit, null);
  }

  static ValueType.FieldSpec required(ValueType type) {
    return new ValueType.FieldSpec(type, true);
  }

  static ValueType.FieldSpec optional(ValueType type) {
    return new ValueType.FieldSpec(type, false);
  }
}
