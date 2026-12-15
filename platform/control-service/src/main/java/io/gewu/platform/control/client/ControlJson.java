package io.gewu.platform.control.client;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 控制协议保留端到端的字符串精度，拒绝重复字段、尾随内容和非文本身份。 */
public final class ControlJson {
  public static final int RESPONSE_LIMIT = 2_200_000;
  private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(24).maxStringLength(1_048_576).build())
          .build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

  private ControlJson() {}

  public static <T> T read(byte[] bytes, Class<T> type) {
    try {
      String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
      return JSON.readValue(text, type);
    } catch (java.nio.charset.CharacterCodingException invalid) {
      throw new IllegalArgumentException("CONTROL_INVALID_UTF8");
    }
  }

  public static String write(Object object) { return JSON.writeValueAsString(object); }

  public static JsonNode fields(byte[] bytes, String... names) {
    var node = read(bytes, JsonNode.class);
    if (!node.isObject() || node.size()!=names.length) throw new IllegalArgumentException("CONTROL_INVALID_MESSAGE_SHAPE");
    for (String name : names) text(node, name);
    return node;
  }

  public static String text(JsonNode object, String name) {
    var value = object.path(name);
    if (!value.isTextual()) throw new IllegalArgumentException("CONTROL_INVALID_MESSAGE_FIELD");
    return value.asText();
  }
}
