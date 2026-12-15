package io.gewu.platform.plan;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

public final class WorkerPreparationCodec {
  public static final int MAX_BYTES = 2_200_000;
  private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32).maxStringLength(1_048_576).build())
          .build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

  private WorkerPreparationCodec() {}

  public static <T> T read(byte[] bytes, Class<T> type) {
    if (bytes.length>MAX_BYTES) throw new IllegalArgumentException("WORKER_REQUEST_LIMIT");
    try {
      return JSON.readValue(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(),type);
    } catch (java.nio.charset.CharacterCodingException invalid) {
      throw new IllegalArgumentException("WORKER_INVALID_UTF8");
    }
  }

  public static String write(Object value) { return JSON.writeValueAsString(value); }
}
