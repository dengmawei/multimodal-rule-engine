package io.gewu.examples.grid;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 网格业务时刻独立于传输发布时刻。每个缺失槽同样具有稳定业务身份。 */
final class GridRecords {
  static final EventContract.KeySemantics DEVICE = key("device");
  static final EventContract.KeySemantics GROUP = key("group");
  static final ValueType.DecimalType TEMPERATURE = new ValueType.DecimalType(18, 2);
  static final ValueType.DecimalType MEAN = new ValueType.DecimalType(24, 6);
  static final Set<String> SLOT_QUALITY = Set.of("GOOD", "SYNTHETIC", "UNKNOWN");

  private static final Map<String, EventContract.Field> SLOT_FIELDS = Map.of(
      "slotId", field(STRING), "gridId", field(STRING), "gridTime", field(TIMESTAMP),
      "deviceId", field(STRING), "value", field(new ValueType.NullableType(TEMPERATURE), "Cel"),
      "slotQuality", field(STRING), "anchorId", field(new ValueType.NullableType(STRING)),
      "anchorTime", field(new ValueType.NullableType(TIMESTAMP)), "reason", field(new ValueType.NullableType(STRING)));
  static final ValueType.ObjectType SLOT_VALUE = objectType(SLOT_FIELDS);
  static final ValueType.ObjectType MEMBER = new ValueType.ObjectType(Map.of(
      "slot", required(SLOT_VALUE), "publication", required(TIMESTAMP)));
  static final EventContract MEASUREMENT = contract("measurement", DEVICE, Set.of("GOOD", "BAD"),
      Map.of("value", field(new ValueType.NullableType(TEMPERATURE), "Cel")));
  static final EventContract SLOT = contract("grid-sampled-slot", DEVICE, Set.of("GOOD", "UNKNOWN"), SLOT_FIELDS);
  static final EventContract FILLED = contract("grid-filled-slot", DEVICE, SLOT_QUALITY, SLOT_FIELDS);
  static final EventContract RELATED = contract("grid-related-slot", GROUP, SLOT_QUALITY, with(SLOT_FIELDS, "groupId", field(STRING)));
  static final EventContract GROUP_POINT = contract("grid-group-point", GROUP, SLOT_QUALITY, Map.of(
      "resultId", field(STRING), "gridId", field(STRING), "gridTime", field(TIMESTAMP), "groupId", field(STRING),
      "members", field(new ValueType.ArrayType(SLOT_VALUE)), "membersComplete", field(BOOLEAN)));
  static final EventContract METRIC = contract("grid-temperature-metric", GROUP, SLOT_QUALITY, metricFields());

  private GridRecords() {}

  private static Map<String, EventContract.Field> metricFields() {
    var result = new HashMap<>(GROUP_POINT.fields());
    result.put("meanTemperature", field(new ValueType.NullableType(MEAN), "Cel"));
    result.put("syntheticMembers", field(INT32));
    result.put("expectedMembers", field(INT32));
    result.put("unavailableReason", field(new ValueType.NullableType(STRING)));
    return result;
  }

  private static EventContract.KeySemantics key(String name) {
    return new EventContract.KeySemantics(name, List.of("entityKey"), new Identity(name + "-key"));
  }

  private static EventContract contract(String kind, EventContract.KeySemantics key, Set<String> quality,
      Map<String, EventContract.Field> fields) {
    var businessTimes = fields.containsKey("gridTime") ? Map.of("grid", "gridTime") : Map.<String, String>of();
    return new EventContract(new Identity(kind), Set.of(kind), fields, key,
        new EventContract.TimeSemantics(EVENT_TIME, "eventTime", 1_000_000, businessTimes),
        new EventContract.ChangeSemantics(Set.of(APPEND), List.of(), false), quality);
  }

  private static EventContract.Field field(ValueType type) { return field(type, null); }

  private static EventContract.Field field(ValueType type, String unit) {
    return new EventContract.Field(type, true, unit, null);
  }

  private static Map<String, EventContract.Field> with(Map<String, EventContract.Field> fields, String name,
      EventContract.Field next) {
    var result = new HashMap<>(fields);
    result.put(name, next);
    return Map.copyOf(result);
  }

  static ValueType.FieldSpec required(ValueType type) { return new ValueType.FieldSpec(type, true); }

  private static ValueType.ObjectType objectType(Map<String, EventContract.Field> fields) {
    var result = new HashMap<String, ValueType.FieldSpec>();
    fields.forEach((name, field) -> result.put(name, required(field.type())));
    return new ValueType.ObjectType(result);
  }

  static String id(String namespace, String grid, String owner, long at) {
    var value = String.join("\n", namespace, grid, owner, Long.toString(at));
    return namespace + "-" + PackageDigest.ofBytes(value.getBytes(StandardCharsets.UTF_8)).value().substring(7);
  }

  static TimestampValue time(long millis) {
    var instant = Instant.ofEpochMilli(millis);
    return new TimestampValue(instant.getEpochSecond(), instant.getNano());
  }

  static long millis(TimestampValue value) {
    if (value.nanoAdjustment() % 1_000_000 != 0) throw new IllegalArgumentException("GRID_EVENT_TIME_NOT_MILLISECOND");
    return value.instant().toEpochMilli();
  }

  static String text(ObjectValue value, String field) {
    if (value.values().get(field) instanceof TextValue text) return text.value();
    throw new IllegalArgumentException("GRID_REQUIRED_TEXT_FIELD_MISSING");
  }

  static String key(PublicValue value) {
    if (value instanceof TextValue text) return new Identity(text.value()).value();
    throw new IllegalArgumentException("GRID_TEXT_KEY_REQUIRED");
  }

  static long checkSlot(GridDefinition grid, ObjectValue slot, TimestampValue publication) {
    long at = millis((TimestampValue) slot.values().get("gridTime"));
    String member = text(slot, "deviceId");
    if (!grid.id().equals(text(slot, "gridId")) || !grid.contains(at) || millis(publication) < at
        || !id("slot", grid.id(), member, at).equals(text(slot, "slotId"))) {
      throw new IllegalArgumentException("GRID_SLOT_IDENTITY_MISMATCH");
    }
    return at;
  }

  static OutputRecord output(EventContract contract, String key, TimestampValue at, Map<String, PublicValue> fields,
      String status, List<Identity> origins) {
    var quality = switch (status) {
      case "ORIGINAL" -> new Quality(Set.of("GOOD"), null, origins);
      case "HOLD" -> new Quality(Set.of("SYNTHETIC"), "HOLD", origins);
      case "MISSING" -> new Quality(Set.of("UNKNOWN"), null, origins);
      default -> throw new IllegalArgumentException("GRID_RECORD_QUALITY_UNSUPPORTED");
    };
    return new OutputRecord(contract.contractId().value(), new TextValue(key), at, new ObjectValue(fields), quality,
        new RecordChange.Append());
  }
}
