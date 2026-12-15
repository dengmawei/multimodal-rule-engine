package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.plan.ExecutionRound.Input;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.plan.ExecutionRound.LanePosition;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/** Kafka 原生位点与托管入箱使用独立游标，提交责任归控制面持久接纳事务。 */
public final class KafkaIngress {
  private static final String PARTITION_PREFIX = "kafka-partition-";
  public static final int MAX_POLL_RECORDS = 64;
  public static final int MAX_SOURCE_KEYS = 10_000;

  private KafkaIngress() {}

  public static boolean ownsSource(String sourceId) {
    return sourceId.startsWith(PARTITION_PREFIX);
  }

  public record Partition(String clusterId, String topicId, String topic, int number) {
    public Partition {
      if (!kafkaId(clusterId) || !kafkaId(topicId) || topic == null || !topic.matches("[A-Za-z0-9._-]{1,249}")
          || ".".equals(topic) || "..".equals(topic) || number < 0) {
        throw new IllegalArgumentException("KAFKA_SOURCE_PARTITION_INVALID");
      }
    }

    public String sourceId() {
      return PARTITION_PREFIX + hash(identity());
    }

    public Identity deliveryId(long offset) {
      return new Identity("kafka-delivery-" + hash(identity() + "\n" + offset));
    }

    private String identity() {
      return String.join("\n", "kafka-input-v1", clusterId, topicId, Integer.toString(number));
    }

    private static boolean kafkaId(String value) {
      return value != null && value.matches("[A-Za-z0-9_-]{1,128}");
    }
  }

  public record Start(Partition partition, long offset) {
    public Start {
      Objects.requireNonNull(partition);
      if (offset < 0) throw new IllegalArgumentException("KAFKA_SOURCE_OFFSET_INVALID");
    }
  }

  public record Registration(Revision dependencies, List<Start> starts, InputProgress.AnalysisRange range,
      InputProgress.ContinuousPolicy continuous, int maxSourceKeys) {
    public Registration(Revision dependencies, List<Start> starts, InputProgress.AnalysisRange range,
        InputProgress.ContinuousPolicy continuous) {
      this(dependencies, starts, range, continuous, InputProgress.MAX_CONTINUOUS_KEYS);
    }

    public Registration {
      Objects.requireNonNull(dependencies);
      requireKeyLimit(continuous, maxSourceKeys);
      starts = List.copyOf(starts);
      if (starts.isEmpty() || starts.size() > InputProgress.MAX_PARTITIONS
          || starts.stream().map(start -> start.partition().sourceId()).distinct().count() != starts.size()) {
        throw new IllegalArgumentException("KAFKA_SOURCE_PARTITIONS_INVALID");
      }
    }

    public InputProgress.RegistrationRequest timeInput() {
      var partitions = starts.stream().map(start -> new InputProgress.Partition(start.partition().sourceId(), 1)).toList();
      return new InputProgress.RegistrationRequest(dependencies, partitions, range, continuous);
    }
  }

  public static void requireKeyLimit(InputProgress.ContinuousPolicy continuous, int maxSourceKeys) {
    if (maxSourceKeys < 1 || maxSourceKeys > MAX_SOURCE_KEYS
        || continuous == null && maxSourceKeys != InputProgress.MAX_CONTINUOUS_KEYS) {
      throw new IllegalArgumentException("KAFKA_SOURCE_KEY_LIMIT_INVALID");
    }
  }

  public record Body(Kind kind, TimestampValue watermark, String eventPayload) {
    public Body {
      Objects.requireNonNull(kind);
    }

    public static Body data(String eventPayload) {
      return new Body(Kind.DATA, null, eventPayload);
    }
  }

  public record Cursor(String operationId, Partition partition, String laneId, long startOffset,
      long nextOffset, long admitted, Integer leaderEpoch) {
    public Cursor {
      new Identity(operationId);
      Objects.requireNonNull(partition);
      new Identity(laneId);
      if (startOffset < 0 || nextOffset < startOffset || admitted < 0 || leaderEpoch != null && leaderEpoch < 0) {
        throw new IllegalArgumentException("KAFKA_SOURCE_CURSOR_INVALID");
      }
    }

    public static Cursor initial(String operationId, Partition partition, String laneId, long startOffset) {
      return new Cursor(operationId, partition, laneId, startOffset, startOffset, 0, null);
    }

    /**
     * candidate 是从 expectedNextOffset 开始按 broker 顺序取得的第一条待接管记录。
     * Kafka 原生 offset 可有空洞，平台 Lane 仍保持连续并保留稳定投递身份。
     */
    public Prepared prepare(Partition candidate, long expectedNextOffset, long offset, Integer epoch,
        Body body, Revision dependencies) {
      if (!partition.equals(candidate)) throw reject("KAFKA_SOURCE_PARTITION_CHANGED");
      if (offset < startOffset || offset == Long.MAX_VALUE || expectedNextOffset < startOffset
          || epoch != null && epoch < 0) throw reject("KAFKA_SOURCE_OFFSET_INVALID");

      // 数据库已覆盖该原生位置时，重启或响应丢失只查回原有责任。
      if (offset < nextOffset) return new Prepared(this, null);
      if (expectedNextOffset != nextOffset) throw reject("KAFKA_SOURCE_CURSOR_STALE");
      if (epoch != null && leaderEpoch != null && epoch < leaderEpoch) {
        throw reject("KAFKA_SOURCE_LEADER_EPOCH_REGRESSED");
      }

      long sequence = Math.incrementExact(admitted);
      var position = new LanePosition(new Identity(partition.sourceId()), 1, sequence, new Identity(laneId), sequence);
      var input = new Input(body.kind(), position, partition.deliveryId(offset), body.watermark(), body.eventPayload());
      var checkpoint = new Cursor(operationId, partition, laneId, startOffset, offset + 1, sequence,
          epoch == null ? leaderEpoch : epoch);
      return new Prepared(checkpoint, new InputProgress.Request(dependencies, input));
    }
  }

  public record Prepared(Cursor checkpoint, InputProgress.Request input) {}
  public record Accepted(Cursor checkpoint, InputProgress.Receipt receipt) {}
  public record PolledRecord(long offset, Integer leaderEpoch, Body body) {
    public PolledRecord { Objects.requireNonNull(body); }
  }
  public record AcceptedBatch(Cursor checkpoint, int admitted) {}

  /** 接管事务已被拒绝的位置。前缀仍须重新走完整事务，不能凭该位置确认 broker。 */
  public static final class BatchRejected extends RuntimeException {
    private final int prefixLength;
    private final RunStartException reason;

    public BatchRejected(int prefixLength, RunStartException reason) {
      super(reason);
      this.prefixLength = prefixLength;
      this.reason = reason;
    }

    public int prefixLength() { return prefixLength; }
    public RunStartException reason() { return reason; }
  }

  private static RunStartException reject(String reason) {
    return new RunStartException(reason, 409);
  }

  private static String hash(String value) {
    return PackageDigest.ofBytes(value.getBytes(StandardCharsets.UTF_8)).value().substring("sha256:".length());
  }
}
