package io.gewu.platform.verification;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.ConnectException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 只写本次试验的匿名计数和单调时钟。保留最后成功读取的前缀，不从异常消息复制 URL、凭据或业务正文。 */
final class LegacyWindowBaseline {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final int DRAIN_SECONDS = 90;
  private final Path file;
  private final int rate;
  final int devices;
  private final long setup = System.nanoTime();
  private final KafkaRunFixture.SendProgress send = new KafkaRunFixture.SendProgress();
  private String phase = "SETUP";

  LegacyWindowBaseline(Path file, int devices, int rate) throws IOException {
    this.file = file;
    this.devices = devices;
    this.rate = rate;
    if (devices != 8 && devices != PeriodKafkaSustainedVerifier.CAPACITY_WINDOW_KEYS) {
      throw new IllegalArgumentException("只接受小样本或首窗历史负载");
    }
    Files.createFile(file);
    write(Map.of("event", phase, "utc", Instant.now().toString(), "devices", devices,
        "scheduledPerSecond", rate, "drainSeconds", DRAIN_SECONDS));
  }

  void publish(KafkaRunFixture kafka, List<KafkaRunFixture.Input> inputs) throws Exception {
    phase = "PUBLISH";
    var sent = kafka.sendAtRate(inputs, rate, send);
    assertEquals(Map.of(0, devices + 1L), sent.offsets());
    phase = "OBSERVE";
    write(Map.of("event", "PUBLISHED", "readyMs", millis(send.started - setup),
        "submitUs", micros(send.submitted - send.started), "brokerUs", micros(send.acknowledged - send.started),
        "sent", send.sent, "verified", send.verified, "bytes", kafka.publishedBytes(),
        "minDataBytes", send.minDataBytes, "maxDataBytes", send.maxDataBytes, "watermarkBytes", send.tailBytes));
  }

  /** 位置与帧的单位不同。水位线接管后，定时器帧可能先于整个位置结算产生效果。 */
  record Sample(long startMs, long endMs, long groupOffset, long admitted, long settled,
      long outside, long unsettled, long retained, boolean full, long keys,
      int batchCalls, int candidates, int singleData, long batchUs, long committed, long confirmed,
      long produced, long captured, long released, int puts, long applied, long acknowledged,
      long unknown, int lookups) {
    boolean caughtUp(int devices) {
      long total = devices + 1L;
      assertEquals(total - admitted, outside);
      assertEquals(admitted - settled, unsettled);
      assertTrue(groupOffset >= -1 && groupOffset <= admitted && admitted <= total);
      assertTrue(settled <= admitted && retained >= unsettled
          && retained <= PeriodKafkaSustainedVerifier.CAPACITY_WINDOW_RETENTION);
      assertTrue(confirmed <= committed && released <= captured && captured <= produced && produced <= devices);
      assertTrue(acknowledged <= applied && applied <= devices && keys <= devices);
      if (admitted < total) assertEquals(0, produced, "未接管水位线时不应产生首窗结果");
      return groupOffset == total && settled == total && keys == devices && committed == confirmed
          && committed > 0 && produced == devices && captured == devices
          && applied == devices && acknowledged == devices && unknown == 0;
    }
  }

  boolean sample(long start, long offset, JsonNode retention, JsonNode delivery,
      PeriodWorkerReplyFixture worker, ReceiptTargetFixture target) throws Exception {
    var input = retention.path("input");
    var effects = retention.path("effects");
    var units = retention.path("units");
    if (!units.isArray() || !input.path("backpressured").isBoolean()) {
      throw new MissingObservation("执行前沿或背压状态");
    }
    long committed = 0, confirmed = 0;
    for (var unit : units) {
      committed += count(unit, "committed");
      confirmed += count(unit, "confirmed");
    }
    long admitted = count(input, "admitted");
    long settled = count(input, "settled");
    long applied = target.appliedEffects();
    int puts = target.puts().size();
    int lookups = target.queries().size();
    var sample = new Sample(start, elapsedMillis(), offset, admitted, settled,
        send.verified - admitted, admitted - settled, count(input, "retained"),
        input.required("backpressured").asBoolean(), count(input, "admittedKeys"),
        worker.dataBatchReplies(), worker.dataBatchFrames(), worker.singleDataReplies(), worker.batchMicros(),
        committed, confirmed, count(effects, "produced"), count(effects, "captured"), count(effects, "released"),
        puts, applied, count(delivery, "acknowledged"), count(delivery, "unknown"), lookups);
    write(sample);
    return sample.caughtUp(devices) && withinDeadline();
  }

  static long count(JsonNode source, String field) {
    var node = source.path(field);
    if (!node.isIntegralNumber() || !node.canConvertToLong() || node.asLong() < 0) {
      throw new MissingObservation(field);
    }
    return node.asLong();
  }

  private static final class MissingObservation extends IllegalArgumentException {
    MissingObservation(String field) { super("缺少观测 " + field); }
  }

  long elapsedMillis() { return millis(System.nanoTime() - send.started); }
  boolean withinDeadline() {
    return System.nanoTime() - send.acknowledged <= TimeUnit.SECONDS.toNanos(DRAIN_SECONDS);
  }

  AssertionError timeout() {
    phase = "DRAIN_TIMEOUT";
    return new AssertionError("broker 全部确认后 90 秒内未观测到首窗追平");
  }

  void checking() { phase = "CHECK_WINDOWS"; }
  void stopping() { phase = "STOP"; }

  void complete() throws IOException {
    assertEquals("STOP", phase);
    write(Map.of("event", "VERIFIED", "endMs", elapsedMillis(), "checkedWindows", devices));
  }

  void failed(Throwable failure) throws IOException {
    String reason = failure instanceof MissingObservation ? "MISSING_OBSERVATION"
        : failure.getClass().getSimpleName();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ConnectException || cause instanceof java.sql.SQLException sql
          && sql.getSQLState() != null && sql.getSQLState().startsWith("08")) {
        reason = "CONNECTION_FAILED";
        break;
      }
    }
    write(Map.of("event", "FAILED", "phase", phase, "reason", reason, "sent", send.sent,
        "verified", send.verified, "elapsedMs", millis(System.nanoTime() - setup)));
  }

  private static long millis(long nanos) { return TimeUnit.NANOSECONDS.toMillis(nanos); }
  private static long micros(long nanos) { return TimeUnit.NANOSECONDS.toMicros(nanos); }

  private void write(Object row) throws IOException {
    Files.writeString(file, JSON.writeValueAsString(row) + "\n", StandardOpenOption.APPEND);
  }
}
