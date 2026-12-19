package io.gewu.platform.verification;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;

final class PointContractExamples {
  static final JsonMapper JSON = JsonMapper.builder().build();

  private PointContractExamples() {}

  static String example(String name) throws IOException {
    return resource("/point-contracts/v1/" + name);
  }

  static String original(String name) throws IOException {
    return resource("/group-temperature/v1/" + name);
  }

  private static String resource(String path) throws IOException {
    try (var in = PointContractExamples.class.getResourceAsStream(path)) {
      return new String(Objects.requireNonNull(in, path).readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
