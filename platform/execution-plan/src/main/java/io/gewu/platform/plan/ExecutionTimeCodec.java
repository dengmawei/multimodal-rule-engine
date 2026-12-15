package io.gewu.platform.plan;

import java.nio.charset.StandardCharsets;

/** 时间轮次采用独立线格式。先校验规范字节，再交给持久化与执行层判断责任。 */
public final class ExecutionTimeCodec {
  private ExecutionTimeCodec() {}

  public static String writeRound(ExecutionRound round) {
    return write(round);
  }

  public static ExecutionRound readRound(String payload) {
    return read(payload, ExecutionRound.class);
  }

  public static String writeFrame(ExecutionFrame frame) {
    return write(frame);
  }

  public static ExecutionFrame readFrame(String payload) {
    return read(payload, ExecutionFrame.class);
  }

  static byte[] frameBytes(ExecutionFrame frame) {
    return bytes(writeFrame(frame));
  }

  private static String write(Object value) {
    String payload = WorkerPreparationCodec.write(java.util.Objects.requireNonNull(value));
    bytes(payload);
    return payload;
  }

  private static <T> T read(String payload, Class<T> type) {
    T value = WorkerPreparationCodec.read(bytes(payload), type);
    if (!write(value).equals(payload)) {
      throw new IllegalArgumentException("EXECUTION_TIME_PAYLOAD_NOT_CANONICAL");
    }
    return value;
  }

  private static byte[] bytes(String payload) {
    if (payload == null || payload.length() > WorkerPreparationCodec.MAX_BYTES
        || !StandardCharsets.UTF_8.newEncoder().canEncode(payload)) {
      throw new IllegalArgumentException("EXECUTION_TIME_PAYLOAD_LIMIT");
    }
    byte[] result = payload.getBytes(StandardCharsets.UTF_8);
    if (result.length > WorkerPreparationCodec.MAX_BYTES) {
      throw new IllegalArgumentException("EXECUTION_TIME_PAYLOAD_LIMIT");
    }
    return result;
  }
}
