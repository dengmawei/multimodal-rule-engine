package io.gewu.platform.json;

import java.util.*;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

final class JsonSupport {
  static final int MAX_CHARS = 1_048_576;
  static final JsonMapper MAPPER = mapper(64);

  static JsonMapper mapper(int depth) {
    return JsonMapper.builder(
              JsonFactory.builder()
                  .streamReadConstraints(
                      StreamReadConstraints.builder()
                          .maxNestingDepth(depth)
                          .maxStringLength(MAX_CHARS)
                          .maxNumberLength(10000)
                          .build())
                  .build())
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  }

  private JsonSupport() {}

  static JsonNode parse(String json) {
    return parse(MAPPER,json);
  }

  static JsonNode parse(JsonMapper mapper,String json) {
    if (json == null || json.length() > MAX_CHARS)
      throw new WireException("", "JSON exceeds profile or is null");
    try {
      JsonNode n = mapper.readTree(json);
      if (n == null || n.isMissingNode()) throw new WireException("", "JSON value required");
      return n;
    } catch (WireException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new WireException("", "Malformed, duplicate, trailing or over-limit JSON");
    }
  }

  static String write(Object value) {
    String json = MAPPER.writeValueAsString(value);
    if (json.length() > MAX_CHARS) throw new WireException("", "JSON exceeds profile");
    return json;
  }

  static String child(String p, String name) {
    return p + "/" + name.replace("~", "~0").replace("/", "~1");
  }

  static String string(JsonNode n, String p) {
    if (n == null || !n.isString()) throw new WireException(p, "string required");
    return n.stringValue();
  }

  static int integer(JsonNode n, String p) {
    if (n == null || !n.isIntegralNumber() || !n.canConvertToInt())
      throw new WireException(p, "int32 required");
    return n.intValue();
  }

  static void fields(JsonNode n, String p, Set<String> allowed, Set<String> required) {
    if (n == null || !n.isObject()) throw new WireException(p, "object required");
    for (String name : n.propertyNames())
      if (!allowed.contains(name))
        throw new WireException(child(p, name), "unknown semantic field");
    for (String name : required)
      if (!n.has(name) || n.get(name).isNull())
        throw new WireException(child(p, name), "required field missing or null");
  }
}
