package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 首批维表查询只接纳由文本字段组成的封闭对象。未实现的 JSON Schema 断言在准备时拒绝。 */
final class AsyncValueSchema {
  private record TextField(int min, int max) {}
  private final Map<String,TextField> fields = new HashMap<>();
  private final Set<String> required = new HashSet<>();

  AsyncValueSchema(byte[] bytes) {
    var schema = WorkerPreparationCodec.read(bytes,JsonNode.class);
    check(schema != null && schema.isObject()
        && Set.of("$schema","title","description","type","required","properties","additionalProperties").containsAll(schema.propertyNames())
        && "object".equals(schema.path("type").asString(""))
        && schema.path("additionalProperties").isBoolean() && !schema.path("additionalProperties").booleanValue()
        && schema.path("properties").isObject() && schema.path("properties").size() <= 32 && schema.path("required").isArray());
    if (schema.has("$schema"))
      check("https://json-schema.org/draft/2020-12/schema".equals(schema.get("$schema").asString("")));
    schema.get("properties").properties().forEach(entry -> {
      var field = entry.getValue();
      check(field.isObject() && Set.of("type","title","description","minLength","maxLength").containsAll(field.propertyNames())
          && "string".equals(field.path("type").asString("")));
      int min = length(field,"minLength",0);
      int max = length(field,"maxLength",Integer.MAX_VALUE);
      check(min <= max);
      fields.put(entry.getKey(),new TextField(min,max));
    });
    for (var key : schema.get("required")) check(key.isString() && fields.containsKey(key.stringValue()) && required.add(key.stringValue()));
  }

  void validate(PublicValue value) {
    if (!(value instanceof PublicValue.ObjectValue obj) || !obj.values().keySet().containsAll(required)
        || !fields.keySet().containsAll(obj.values().keySet())) throw invalid();
    obj.values().forEach((name,v) -> {
      if (!(v instanceof PublicValue.TextValue s)) throw invalid();
      int length = s.value().codePointCount(0,s.value().length());
      var bounds = fields.get(name);
      if (length < bounds.min() || length > bounds.max()) throw invalid();
    });
  }

  private static int length(JsonNode field,String key,int defaultValue) {
    if (!field.has(key)) return defaultValue;
    var number = field.get(key);
    check(number.isIntegralNumber() && number.canConvertToInt() && number.intValue() >= 0);
    return number.intValue();
  }
  private static IllegalArgumentException invalid() { return new IllegalArgumentException("ASYNC_VALUE_SCHEMA_MISMATCH"); }
  private static void check(boolean valid) {
    if (!valid) throw new IllegalArgumentException("ASYNC_SCHEMA_UNSUPPORTED");
  }
}
