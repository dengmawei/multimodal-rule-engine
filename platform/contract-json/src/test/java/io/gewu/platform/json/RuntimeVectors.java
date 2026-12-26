package io.gewu.platform.json;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import java.io.IOException;
import java.util.Objects;
import tools.jackson.databind.JsonNode;

final class RuntimeVectors {
  static final RuntimeJsonCodec WIRE = new RuntimeJsonCodec();
  static final SamplingEventJsonCodec SAMPLING = new SamplingEventJsonCodec();

  private RuntimeVectors() {}

  static String fixture(String path) throws IOException {
    try (var input = RuntimeVectors.class.getResourceAsStream("/runtime/" + path + ".json")) {
      return new String(Objects.requireNonNull(input, path).readAllBytes(), UTF_8);
    }
  }

  static JsonNode vector(String file) throws IOException { return JsonSupport.parse(fixture("v2/" + file)); }

  static <T extends RuntimeMessage> T roundTrip(JsonNode node, Class<T> type) {
    var value = WIRE.read(node.toString(), type);
    var encoded = WIRE.write(value);
    assertEquals(node, JsonSupport.parse(encoded));
    assertEquals(value, WIRE.read(encoded, type));
    return value;
  }

  static PackageDigest digest(String data) { return PackageDigest.ofBytes(data.getBytes(UTF_8)); }
}
