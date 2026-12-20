package io.gewu.examples.temperature;

import static io.gewu.platform.contracts.EventContract.ChangeMode.APPEND;
import static io.gewu.platform.contracts.EventContract.TimeDomain.EVENT_TIME;
import static io.gewu.platform.contracts.PortContract.Direction.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PortContract.*;
import io.gewu.platform.sdk.PortShape;
import java.util.*;

/** 四个算子的冻结声明。集合元素保留各自的泵、业务点、时间及原始位置，同温度也不能合并。 */
final class TemperaturePorts {
  private TemperaturePorts() {}

  static final EventContract.KeySemantics GROUP =
      new EventContract.KeySemantics("group", List.of("groupId"), new Identity("group-key"));
  static final EventContract.KeySemantics ASSET =
      new EventContract.KeySemantics("asset", List.of("entityKey"), new Identity("asset-key"));

  static final ValueType.ObjectType MEMBER = new ValueType.ObjectType(Map.of(
      "assetId", required(STRING), "businessPointId", required(STRING), "sampleTime", required(TIMESTAMP),
      "temperature", required(FLOAT64), "partition", required(INT32), "position", required(INT64),
      "subItem", required(STRING)));

  private static final EventContract READING = event("reading", ASSET, Map.of(
      "groupId", field(STRING), "assetId", field(STRING), "businessPointId", field(STRING),
      "partition", field(INT32), "position", field(INT64), "subItem", field(STRING),
      "temperature", celsius(FLOAT64)));
  private static final EventContract COLLECTION = event("complete-set", GROUP, Map.of(
      "groupId", field(STRING), "members", celsius(new ValueType.ArrayType(MEMBER))));
  private static final EventContract MEAN = event("group-mean", GROUP, Map.of(
      "groupId", field(STRING), "mean", celsius(FLOAT64), "memberCount", field(INT32)));

  static final Map<String, PortShape> PORTS = Map.of(
      "input", new PortShape(List.of(port("reading", OUTPUT, READING))),
      "associate", new PortShape(List.of(port("sample", INPUT, READING), port("members", OUTPUT, COLLECTION))),
      "mean", new PortShape(List.of(port("collection", INPUT, COLLECTION), port("average", OUTPUT, MEAN))),
      "output", new PortShape(List.of(port("result", INPUT, MEAN))));
  static final Map<String, Map<String, EventContract>> OUTPUTS = Map.of(
      "input", Map.of("reading", READING), "associate", Map.of("members", COLLECTION),
      "mean", Map.of("average", MEAN), "output", Map.of());

  private static ValueType.FieldSpec required(ValueType type) {
    return new ValueType.FieldSpec(type, true);
  }

  private static EventContract.Field field(ValueType type) {
    return new EventContract.Field(type, true, null, null);
  }

  private static EventContract.Field celsius(ValueType type) {
    return new EventContract.Field(type, true, "℃", "驱动端温度");
  }

  private static EventContract event(String kind, EventContract.KeySemantics key, Map<String, EventContract.Field> fields) {
    return new EventContract(new Identity(kind + "-v1"), Set.of(kind), fields, key,
        new EventContract.TimeSemantics(EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(APPEND), List.of(), false), Set.of("UNKNOWN"));
  }

  private static PortContract port(String id, Direction direction, EventContract event) {
    var fields = new TreeMap<>(event.fields()).entrySet().stream().map(e ->
        new FieldRequirement(e.getKey(), e.getValue().type(), false, e.getValue().unit())).toList();
    var requirement = new EventRequirement(event.recordKinds(), Set.of(APPEND), EVENT_TIME,
        fields, event.qualityCodes(), false);
    return new PortContract(id, direction, event.contractId().value(), new Cardinality(1, 1), requirement,
        direction == INPUT ? OutputRule.NONE : OutputRule.FIXED, null);
  }
}
