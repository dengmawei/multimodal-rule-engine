package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 规划 IPC 使用闭集标签，接收方不根据输入名称加载 Java 类。 */
final class PlanningValues {
  private PlanningValues() {}

  private static final Map<String,Class<? extends ValueType>> TYPES = Map.of(
      "primitive",ValueType.Primitive.class,"decimal",ValueType.DecimalType.class,
      "object",ValueType.ObjectType.class,"array",ValueType.ArrayType.class,"nullable",ValueType.NullableType.class);
  private static final Map<String,Class<? extends PublicValue>> VALUES = Map.ofEntries(
      Map.entry("boolean",PublicValue.BooleanValue.class),Map.entry("text",PublicValue.TextValue.class),
      Map.entry("int32",PublicValue.Int32Value.class),Map.entry("int64",PublicValue.Int64Value.class),
      Map.entry("decimal",PublicValue.DecimalValue.class),Map.entry("float64",PublicValue.Float64Value.class),
      Map.entry("timestamp",PublicValue.TimestampValue.class),Map.entry("object",PublicValue.ObjectValue.class),
      Map.entry("list",PublicValue.ListValue.class));

  static Object type(ValueType type) { return tagged(TYPES,type); }

  static Object value(PublicValue value) {
    if (value == PublicValue.NullValue.INSTANCE) return Map.of("kind","null","data",false);
    if (value instanceof PublicValue.BytesValue binary)
      return Map.of("kind","bytes","data",Base64.getEncoder().encodeToString(binary.value()));
    return tagged(VALUES,value);
  }

  private static Object tagged(Map<String,? extends Class<?>> kinds, Object value) {
    for (var entry : kinds.entrySet())
      if (entry.getValue().equals(value.getClass()))
        return Map.of("kind",entry.getKey(),"data",RecordWire.writePlain(value));
    throw new WireException("","unknown planning value");
  }

  static Object readType(JsonNode node, String pointer) {
    var type = TYPES.get(kind(node,pointer));
    if (type == null) throw new WireException(pointer,"unknown planning type");
    return RecordWire.readPlain(node.get("data"),type,pointer + "/data");
  }

  static Object readValue(JsonNode node, String pointer) {
    String tag = kind(node,pointer);
    JsonNode data = node.get("data");
    if (tag.equals("null") && data.isBoolean() && !data.booleanValue()) return PublicValue.NullValue.INSTANCE;
    if (tag.equals("bytes")) {
      String text = JsonSupport.string(data,pointer + "/data");
      byte[] bytes = Base64.getDecoder().decode(text);
      if (!Base64.getEncoder().encodeToString(bytes).equals(text))
        throw new WireException(pointer,"canonical base64 required");
      return new PublicValue.BytesValue(bytes);
    }
    var type = VALUES.get(tag);
    if (type == null) throw new WireException(pointer,"unknown planning value");
    return RecordWire.readPlain(data,type,pointer + "/data");
  }

  private static String kind(JsonNode node,String pointer) {
    var fields = Set.of("kind","data");
    JsonSupport.fields(node,pointer,fields,fields);
    return JsonSupport.string(node.get("kind"),pointer + "/kind");
  }
}
