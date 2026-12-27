package io.gewu.platform.workbench.graph.application;

import static io.gewu.platform.contracts.ValueType.Primitive.*;
import io.gewu.platform.contracts.*;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 入口适配器必须提供的契约。推导仅用于包规划，不能凭点值或字段名称宣称已有适配器和进度。 */
final class ScenarioInputs {
  private ScenarioInputs() {}

  static Map<String, EventContract> boundary(ScenarioForms.Kind kind, Map<String, JsonNode> configs) {
    return switch (kind) {
      case PRESSURE, REALTIME -> Map.of();
      case ALARM -> Map.of("condition", alarm());
      case WINDOW -> Map.of("window", window(configs.get("window")));
      case POWER -> Map.of("integral", reading(false));
      case METER -> Map.of("delta", reading(true));
    };
  }

  private static EventContract.Field field(ValueType type) {
    return new EventContract.Field(type, true, null, null);
  }

  private static EventContract alarm() {
    var kind = "group-temperature-snapshot";
    return new EventContract(new Identity(kind), Set.of(kind), Map.of(
        "groupId", field(STRING), "effectiveTime", field(TIMESTAMP), "membersComplete", field(BOOLEAN),
        "membersVersion", field(STRING), "validUntil", field(TIMESTAMP),
        "meanTemperature", new EventContract.Field(
            new ValueType.NullableType(new ValueType.DecimalType(24, 6)), true, "Cel", null)),
        new EventContract.KeySemantics("group", List.of("entityKey"), new Identity("group-key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000,
            Map.of("effective", "effectiveTime")),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.UPSERT), List.of("groupId"), true),
        Set.of("GOOD", "UNKNOWN"));
  }

  private static EventContract window(JsonNode config) {
    var fields = new TreeMap<String, EventContract.Field>();
    fields.put("sampleId", field(STRING));
    fields.put("value", new EventContract.Field(new ValueType.NullableType(new ValueType.DecimalType(30, 6)),
        true, "℃", "temperature"));
    if ("HELD".equals(config.path("window").path("metric").asString("")))
      fields.put("validUntil", new EventContract.Field(INT64, true, null, "exclusiveMillis"));
    return readings("windowReading", fields,
        new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key")));
  }

  private static EventContract reading(boolean meter) {
    var fields = new TreeMap<String, EventContract.Field>();
    var number = new ValueType.NullableType(IntervalCoverageContract.QUANTITY_TYPE);
    fields.put("sampleId", field(STRING));
    fields.put("field", field(STRING));
    fields.put("measured", field(BOOLEAN));
    fields.put("value", new EventContract.Field(number, true, meter ? "kWh" : "kW", meter ? "COUNTER" : "INSTANT"));
    if (meter) {
      fields.put("generation", field(new ValueType.NullableType(STRING)));
      fields.put("previousSample", field(new ValueType.NullableType(STRING)));
      fields.put("rollovers", field(new ValueType.NullableType(INT64)));
      fields.put("oldTerminal", field(number));
    }
    return readings(meter ? "counterReading" : "instantReading", fields,
        IntervalCoverageContract.contract().keySemantics());
  }

  private static EventContract readings(String kind, Map<String, EventContract.Field> fields,
                                        EventContract.KeySemantics key) {
    return new EventContract(new Identity(kind + "-v1"), Set.of(kind), fields, key,
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true),
        Set.of("GOOD", "BAD"));
  }
}
