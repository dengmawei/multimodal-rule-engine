package io.gewu.platform.json;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ObjectNode;

/** JSON 原生配置编码，供规划过程固定有效配置。 */
public final class ConfigurationJsonCodec {
  public static final int MAX_BYTES = 65_536;
  private static final int MAX_VALUES = 10_000;
  private static final int NUMBER_LIMIT = 256;
  private static final ObjectReader EXACT = JsonSupport.MAPPER.reader()
      .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

  public record Document(String json, PackageDigest fingerprint, PublicValue.ObjectValue value) {}

  /** 为 Schema 校验构造独立树，保持 Decimal 值，避免用另一组词法限制重读规范化 JSON。 */
  public ObjectNode schemaTree(Document document) {
    return JsonSupport.MAPPER.valueToTree(toJson(document.value()));
  }

  /** 按原生 JSON 语义还原已冻结的结构化资源，供领域编解码器复核内容与版本。 */
  public String resourceJson(PublicValue.ObjectValue value) {
    return JsonSupport.write(toJson(value));
  }

  public Document canonicalize(String json) {
    bytes(json);
    try {
      JsonNode raw = EXACT.readTree(json);
      if (raw == null || !raw.isObject()) throw new WireException("", "configuration object required");
      var value = (PublicValue.ObjectValue) read(raw, "", new Budget());
      String canonical = JsonSupport.write(toJson(value));
      return new Document(canonical, PackageDigest.ofBytes(bytes(canonical)), value);
    } catch (WireException invalid) {
      throw invalid;
    } catch (RuntimeException invalid) {
      throw new WireException("", "invalid or over-limit configuration JSON");
    }
  }

  private static byte[] bytes(String json) {
    if (json == null || json.length() > MAX_BYTES) throw new WireException("", "configuration byte limit");
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    if (bytes.length > MAX_BYTES) throw new WireException("", "configuration byte limit");
    return bytes;
  }

  private static PublicValue read(JsonNode raw, String pointer, Budget budget) {
    if (++budget.values > MAX_VALUES) throw new WireException(pointer, "configuration value limit");
    if (raw.isObject()) {
      var fields = new TreeMap<String, PublicValue>();
      for (var entry : raw.properties()) {
        String key = validText(entry.getKey(), pointer);
        fields.put(key, read(entry.getValue(), JsonSupport.child(pointer,key), budget));
      }
      return new PublicValue.ObjectValue(fields);
    }
    if (raw.isArray()) {
      var items = new ArrayList<PublicValue>();
      for (int i = 0; i < raw.size(); i++) items.add(read(raw.get(i), pointer + "/" + i, budget));
      return new PublicValue.ListValue(items);
    }
    if (raw.isNull()) return PublicValue.NullValue.INSTANCE;
    if (raw.isString()) return new PublicValue.TextValue(validText(raw.stringValue(), pointer));
    if (raw.isBoolean()) return new PublicValue.BooleanValue(raw.booleanValue());
    if (raw.isNumber()) {
      BigDecimal n = raw.decimalValue();
      if (n.precision() > NUMBER_LIMIT || Math.abs((long)n.scale()) > NUMBER_LIMIT)
        throw new WireException(pointer, "configuration number exceeds profile");
      // JSON 配置使用十进制原值。事件的 int64/float64 仍按事件声明编码。
      BigDecimal canonical = n.stripTrailingZeros();
      if (Math.abs((long)canonical.scale()) > NUMBER_LIMIT)
        throw new WireException(pointer, "canonical configuration number exceeds profile");
      return new PublicValue.DecimalValue(canonical);
    }
    throw new WireException(pointer, "unsupported configuration value");
  }

  private static String validText(String value, String pointer) {
    if (!StandardCharsets.UTF_8.newEncoder().canEncode(value))
      throw new WireException(pointer, "invalid Unicode in configuration");
    return value;
  }

  private static Object toJson(PublicValue value) {
    if (value instanceof PublicValue.ObjectValue object) {
      var fields = new LinkedHashMap<String,Object>();
      object.values().forEach((key,item) -> fields.put(key,toJson(item)));
      return fields;
    }
    if (value instanceof PublicValue.ListValue list) return list.values().stream().map(ConfigurationJsonCodec::toJson).toList();
    if (value instanceof PublicValue.NullValue) return null;
    if (value instanceof PublicValue.TextValue text) return text.value();
    if (value instanceof PublicValue.BooleanValue bool) return bool.value();
    return ((PublicValue.DecimalValue)value).value();
  }

  private static final class Budget { int values; }
}
