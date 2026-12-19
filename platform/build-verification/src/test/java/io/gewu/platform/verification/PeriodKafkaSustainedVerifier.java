package io.gewu.platform.verification;

import static io.gewu.platform.verification.PeriodApplicationsIT.event;
import static io.gewu.platform.verification.PeriodApplicationsIT.stamp;
import static io.gewu.platform.verification.PeriodApplicationsIT.time;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.PublicValue.DecimalValue;
import io.gewu.platform.contracts.PublicValue.Int64Value;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.json.AppendEventJsonCodec;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;

/** 只从真实 Kafka 提供持续输入。保管回收沿用正式运维接口，断言来自 Lane、原生位点和真实目标。 */
final class PeriodKafkaSustainedVerifier {
  static final int SEGMENT = 16;
  static final int CAPACITY = 48;
  static final int RATE_RETENTION = 512;
  static final int EXPANDED_KEYS = 129;
  static final int CAPACITY_WINDOW_KEYS = 10_000;
  static final int CAPACITY_WINDOW_RETENTION = 4096;
  private static final int WINDOWS = 17;
  private static final int POSITIONS = WINDOWS * SEGMENT;
  private static final long MINUTE = 60_000L;

  private final PeriodDeliveryVerifier.HttpCall http;
  private final String base;
  private final String user;
  private final String execution;
  private final String runId;
  private final String scope;
  private final Map<String, Object> facts;
  private final KafkaRunFixture kafka;
  private final ReceiptTargetFixture target;
  private final PeriodDeliveryVerifier.Restart control;

  PeriodKafkaSustainedVerifier(PeriodDeliveryVerifier.HttpCall http, String base, String user,
      Map<String, Object> facts, KafkaRunFixture kafka, ReceiptTargetFixture target,
      PeriodDeliveryVerifier.Restart control) {
    this.http = http;
    this.base = base;
    this.user = user;
    this.execution = base + "/time-input/execution";
    this.runId = (String) facts.get("runId");
    this.scope = (String) facts.get("runScope");
    this.facts = facts;
    this.kafka = kafka;
    this.target = target;
    this.control = control;
  }

  void verify() throws Exception {
    var boot = get(base + "/time-input");
    String lane = boot.at("/lanes/0/laneId").asText();
    assertFalse(lane.isBlank());
    // 先固定 broker 上的整批连续材料。启动后首次拉取会跨保管上限，重现部分接管场景。
    long published = System.nanoTime();
    assertEquals(Map.of(0, (long) POSITIONS), kafka.sendBatch(windowInputs()));
    facts.put("published", Map.of("positions", POSITIONS, "bytes", kafka.publishedBytes(),
        "burstMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - published)));
    long started = System.nanoTime();
    assertEquals("RUNNING", post(execution + "/activate", null).at("/gate/mode").asText());

    var observations = new ArrayList<Observation>();
    facts.put("sustainedObservations", observations);
    var pressure = waitForSettled(CAPACITY, started, observations, Duration.ofMinutes(2));
    assertEquals(CAPACITY, pressure.retained());
    assertTrue(pressure.backpressured());
    var brokerAtPressure = kafka.position(runId);
    assertEquals(POSITIONS, brokerAtPressure.end());
    assertEquals(POSITIONS - CAPACITY, brokerAtPressure.end() - pressure.admitted());
    facts.put("pressureBeforeRestart", pressure);
    facts.put("brokerAtPressure", brokerAtPressure);
    assertEquals(CAPACITY, pressure.kafkaCommitted(),
        "触及保管上限时，只确认已持久接管前缀。前缀确认不应依赖重启");

    facts.put("restartAtPressure", control.restart());
    var after = waitForSettled(CAPACITY, started, observations, Duration.ofMinutes(2));
    assertEquals(CAPACITY, after.kafkaCommitted());
    assertEquals(CAPACITY, after.retained());
    assertEquals(scope, get(base).required("runScope").asText());
    facts.put("pressureAfterRestart", after);

    var reclaims = new ArrayList<Map<String, Long>>();
    facts.put("sustainedCompactions", reclaims);
    for (int segment = 1; segment <= WINDOWS; segment++) {
      long frontier = Math.min(POSITIONS, CAPACITY + (segment - 1L) * SEGMENT);
      waitForSettled(frontier, started, observations, Duration.ofMinutes(2));
      var compact = post(execution + "/retention/compact",
          Map.of("laneId", lane, "segment", segment, "releaseCapturedOutputs", false));
      long through = compact.required("sourceReclaimedThrough").asLong();
      assertEquals(segment * (long) SEGMENT, through);
      reclaims.add(Map.of("segment", (long) segment, "sourceReclaimedThrough", through,
          "framesReclaimed", compact.required("framesReclaimed").asLong()));
    }

    var settled = waitForSettled(POSITIONS, started, observations, Duration.ofMinutes(2));
    facts.put("sustainedFinal", settled);
    assertEquals(POSITIONS, settled.kafkaCommitted());
    assertEquals(0, settled.retained());
    assertEquals(WINDOWS, settled.acknowledged());
    assertEquals(WINDOWS, target.appliedEffects());
    verifyTargets();
    facts.put("sustainedStop", stop());
    System.out.printf("WP17_SUSTAINED_KAFKA_PASS scope=%s positions=%d windows=%d%n", scope, POSITIONS, WINDOWS);
  }

  void verifyAutomaticCompaction() throws Exception {
    String retention = execution + "/retention";
    assertEquals(Map.of(0, (long) POSITIONS), kafka.sendBatch(windowInputs()));
    var observations = new ArrayList<Observation>();
    facts.put("automaticCompactionObservations", observations);
    long started = System.nanoTime();

    target.holdFirstReceipt();
    try {
      assertEquals("RUNNING", post(execution + "/activate", null).at("/gate/mode").asText());
      var pressure = waitForSettled(CAPACITY, 0, CAPACITY, started, observations, Duration.ofSeconds(60));
      assertEquals(CAPACITY, pressure.admitted());
      assertEquals(CAPACITY, pressure.kafkaCommitted());
      assertEquals(0, get(retention).at("/input/lanes/0/releasedThrough").asLong());
      assertTrue(target.firstReceiptHeld());
      assertEquals(1, get(execution + "/delivery").required("unknown").asLong());
      facts.put("automaticCompactionPressure", pressure);

      facts.put("automaticCompactionRestart", control.restart());
      var recovered = waitForSettled(CAPACITY, 0, CAPACITY, started, observations, Duration.ofSeconds(30));
      assertEquals(CAPACITY, recovered.admitted());
      assertEquals(CAPACITY, recovered.kafkaCommitted());
      assertEquals(0, get(retention).at("/input/lanes/0/releasedThrough").asLong());
      assertEquals(scope, get(base).required("runScope").asText());
      assertEquals(1, target.appliedEffects(), "未知的队首在重启后仍阻止后继实际写入");
      facts.put("automaticCompactionPressureAfterRestart", recovered);
    } finally {
      target.releaseFirstReceipt();
    }

    var resumed = waitForSettled(CAPACITY + 1, CAPACITY / SEGMENT, CAPACITY, started, observations,
        Duration.ofSeconds(Integer.getInteger("wp17.kafka-auto-compact-timeout-seconds", 300)));
    long firstRelease = get(retention).at("/input/lanes/0/releasedThrough").asLong();
    assertTrue(firstRelease >= SEGMENT, "只有释放受保护的持久前缀后，原 Kafka 消费组才可继续接管");
    facts.put("automaticCompactionAfterFirstRelease", Map.of("source", resumed, "releasedThrough", firstRelease));
    facts.put("automaticCompactionRestartAfterRelease", control.restart());
    assertEquals(scope, get(base).required("runScope").asText());
    assertTrue(get(retention).at("/input/lanes/0/releasedThrough").asLong() >= firstRelease);

    var settled = waitForSettled(POSITIONS, WINDOWS, CAPACITY, started, observations,
        Duration.ofSeconds(Integer.getInteger("wp17.kafka-auto-compact-timeout-seconds", 300)));
    long reclaimed = get(retention).at("/input/lanes/0/releasedThrough").asLong();
    assertTrue(reclaimed >= POSITIONS - CAPACITY && reclaimed % SEGMENT == 0);
    assertEquals(POSITIONS - reclaimed, settled.retained());
    assertEquals(POSITIONS, settled.kafkaCommitted());
    assertEquals(WINDOWS, target.appliedEffects());
    verifyTargets();
    facts.put("automaticCompactionFinal", Map.of("source", settled, "releasedThrough", reclaimed));
    facts.put("automaticCompactionStop", stop());
    System.out.printf("WP17_KAFKA_AUTO_COMPACT scope=%s positions=%d released=%d windows=%d%n",
        scope, POSITIONS, reclaimed, WINDOWS);
  }

  void verifyAutomaticCaptureRelease() throws Exception {
    String retention = execution + "/retention";
    int capacity = CAPACITY + SEGMENT;
    assertEquals(Map.of(0, (long) POSITIONS), kafka.sendBatch(windowInputs()));
    var observations = new ArrayList<Observation>();
    facts.put("automaticCaptureReleaseObservations", observations);
    long started = System.nanoTime();

    target.holdFirstReceipt();
    try {
      assertEquals("RUNNING", post(execution + "/activate", null).at("/gate/mode").asText());
      waitForSettled(CAPACITY, 0, capacity, started, observations, Duration.ofSeconds(90));
      var before = waitForCapturePressure(retention);
      assertEquals(capacity, kafka.brokerOffset(runId));
      assertEquals(1, get(execution + "/delivery").required("unknown").asLong());
      facts.put("automaticCaptureReleaseHeld", before);

      facts.put("automaticCaptureReleaseRestart", control.restart());
      waitForSettled(CAPACITY, 0, capacity, started, observations, Duration.ofSeconds(30));
      facts.put("automaticCaptureReleaseHeldAfterRestart", waitForCapturePressure(retention));
      assertEquals(1, target.appliedEffects(), "原未知效果仍保留，后续效果不得越过队首");
      assertEquals(scope, get(base).required("runScope").asText());
    } finally {
      target.releaseFirstReceipt();
    }

    var timeout = Duration.ofSeconds(Integer.getInteger("wp17.kafka-auto-release-timeout-seconds", 300));
    var advanced = waitForSettled(capacity, 4, capacity, started, observations, timeout);
    var released = get(retention).required("effects");
    assertTrue(released.required("released").asLong() > 0);
    facts.put("automaticCaptureReleaseFirstCycle", Map.of("source", advanced, "effects", released));
    facts.put("automaticCaptureReleaseSecondRestart", control.restart());
    assertTrue(get(retention).at("/effects/released").asLong() >= released.required("released").asLong());
    assertEquals(scope, get(base).required("runScope").asText());

    var settled = waitForSettled(POSITIONS, WINDOWS, capacity, started, observations, timeout);
    var effects = get(retention).required("effects");
    long totalReleased = effects.required("released").asLong();
    assertEquals(WINDOWS, effects.required("produced").asLong());
    assertEquals(WINDOWS, effects.required("captured").asLong());
    assertTrue(totalReleased >= WINDOWS - 3 && totalReleased <= WINDOWS);
    assertEquals(POSITIONS, settled.kafkaCommitted());
    assertEquals(WINDOWS, target.appliedEffects());
    facts.put("automaticCaptureReleaseTargetWindows", verifyTargets());
    facts.put("automaticCaptureReleaseFinal", Map.of("source", settled, "effects", effects));
    facts.put("automaticCaptureReleaseStop", stop());
    System.out.printf("WP17_KAFKA_AUTO_CAPTURE_RELEASE scope=%s positions=%d windows=%d released=%d%n",
        scope, POSITIONS, WINDOWS, totalReleased);
  }

  private JsonNode waitForCapturePressure(String retention) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
    do {
      var effects = get(retention).required("effects");
      assertEquals(0, effects.required("released").asLong(), "未知回执覆盖的结果必须保留");
      if (effects.required("produced").asLong() >= 4) {
        assertEquals(3, effects.required("captured").asLong());
        return effects;
      }
      Thread.sleep(300);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("未在目标确认未知时观察到捕获满额");
  }

  private static List<KafkaRunFixture.Input> windowInputs() {
    var records = new ArrayList<KafkaRunFixture.Input>();
    for (int window = 0; window < WINDOWS; window++) {
      for (int sample = 1; sample < SEGMENT; sample++) {
        long millis = window * MINUTE + sample * 1_000L;
        records.add(new KafkaRunFixture.Input(0, "DATA", null,
            event("sustained-" + window + "-" + sample, "D1", millis, BigDecimal.valueOf(window + 20), "GOOD")));
      }
      records.add(new KafkaRunFixture.Input(0, "WATERMARK", stamp((window + 1) * MINUTE), null));
    }
    return records;
  }

  void verifyExpandedKeys(int keyCount) throws Exception {
    String retention = execution + "/retention";
    assertEquals(keyCount, get(retention).at("/input/maxKeys").asInt());
    var inputs = new ArrayList<KafkaRunFixture.Input>();
    for (int key = 0; key < keyCount; key++) {
      inputs.add(new KafkaRunFixture.Input(0, "DATA", null,
          event("initial-" + key, "D" + key, 1_000, BigDecimal.valueOf(20), "GOOD")));
    }
    inputs.add(new KafkaRunFixture.Input(0, "DATA", null,
        event("repeat", "D0", 2_000, BigDecimal.valueOf(24), "GOOD")));
    inputs.add(new KafkaRunFixture.Input(0, "WATERMARK", stamp(MINUTE), null));
    inputs.add(new KafkaRunFixture.Input(0, "DATA", null,
        event("outside", "outside-budget", MINUTE + 1_000, BigDecimal.valueOf(20), "GOOD")));

    long expected = inputs.size() - 1L;
    assertEquals(Map.of(0, expected + 1), kafka.sendBatch(inputs));
    assertEquals("RUNNING", post(execution + "/activate", null).at("/gate/mode").asText());
    long started = System.nanoTime();
    var observations = new ArrayList<Observation>();
    facts.put("expandedKeysObservations", observations);
    var settled = waitForSettled(expected, keyCount, RATE_RETENTION, started, observations, Duration.ofMinutes(9));
    assertEquals(expected, settled.admitted());
    assertEquals(keyCount, settled.keys());
    var broker = kafka.position(runId);
    assertEquals(expected + 1, broker.end());
    assertEquals(expected, broker.checkpoint());

    var puts = target.puts();
    assertEquals(keyCount, puts.size());
    assertEquals(keyCount, target.appliedEffects());
    var devices = new HashSet<String>();
    var codec = new AppendEventJsonCodec();
    for (String put : puts) {
      var result = codec.decode(target.applied(put.split(" ", 2)[0]));
      assertTrue(result.entityKey() instanceof io.gewu.platform.contracts.PublicValue.TextValue);
      String device = ((io.gewu.platform.contracts.PublicValue.TextValue) result.entityKey()).value();
      assertTrue(devices.add(device), "同一设备只能发布一个已关闭窗口结果");
      var values = result.payload().values();
      assertEquals(new Int64Value(device.equals("D0") ? 2 : 1), values.get("count"));
      assertEquals(0, BigDecimal.valueOf(device.equals("D0") ? 22 : 20).compareTo(((DecimalValue) values.get("avg")).value()));
    }
    for (int key = 0; key < keyCount; key++) assertTrue(devices.contains("D" + key));

    facts.put("expandedKeysBeforeRestart", Map.of("source", settled, "broker", broker));
    facts.put("expandedKeysRestart", control.restart());
    assertEquals(scope, get(base).required("runScope").asText());
    assertEquals(keyCount, get(retention).at("/input/maxKeys").asInt());
    assertEquals(broker, kafka.position(runId));
    assertEquals(keyCount, target.appliedEffects());
    facts.put("expandedKeysStop", stop());
    System.out.printf("WP17_KAFKA_EXPANDED_KEYS keys=%d settled=%d effects=%d brokerLag=%d%n",
        keyCount, expected, target.appliedEffects(), broker.end() - broker.checkpoint());
  }

  void verifyOfferedRate(int recordsPerSecond) throws Exception {
    int devices = 10_000;
    int keyLimit = get(execution + "/retention").at("/input/maxKeys").asInt();
    assertTrue(keyLimit > 0 && keyLimit < devices && keyLimit < RATE_RETENTION);
    var inputs = new ArrayList<KafkaRunFixture.Input>(devices);
    for (int index = 0; index < devices; index++) {
      inputs.add(new KafkaRunFixture.Input(0, "DATA", null,
          event("load-" + index, "device-" + index, 1_000, BigDecimal.valueOf(20), "GOOD")));
    }
    // 固定每个设备一个样本且暂不发布水位线。这里测来源压力及已接管责任能否结算。
    assertEquals("RUNNING", post(execution + "/activate", null).at("/gate/mode").asText());
    long started = System.nanoTime();
    var sent = kafka.sendAtRate(inputs, recordsPerSecond);
    assertEquals(Map.of(0, (long) devices), sent.offsets());
    facts.put("offeredLoad", Map.of("devices", devices, "scheduledPerSecond", recordsPerSecond, "records", devices,
        "submittedMillis", sent.submitMillis(), "acknowledgedMillis", sent.acknowledgeMillis(), "bytes", kafka.publishedBytes(),
        "positionsRetainedLimit", RATE_RETENTION, "activeKeyLimit", keyLimit));
    var observations = new ArrayList<Observation>();
    facts.put("offeredLoadObservations", observations);
    var last = waitForSettled(keyLimit, 0, RATE_RETENTION, started, observations, Duration.ofSeconds(90));
    var position = kafka.position(runId);
    facts.put("offeredLoadFrontiers", Map.of("source", last, "broker", position, "outsidePlatform", position.end() - last.admitted()));
    assertEquals(devices, position.end());
    assertEquals(keyLimit, last.admitted());
    assertEquals(keyLimit, position.checkpoint());
    assertEquals(keyLimit, last.keys());
    assertEquals(0, target.appliedEffects(), "当前尚无水位线，业务窗口没有输出");
    facts.put("offeredLoadStop", stop());
    System.out.printf("WP17_KAFKA_KEY_PRESSURE offered=%d settled=%d brokerLag=%d%n", devices, last.settled(),
        position.end() - position.checkpoint());
  }

  static List<KafkaRunFixture.Input> firstWindow(int devices) {
    var inputs = new ArrayList<KafkaRunFixture.Input>(devices + 1);
    for (int device = 0; device < devices; device++) {
      String key = "D" + device;
      inputs.add(new KafkaRunFixture.Input(0, "DATA", null,
          event("capacity-" + key, key, 1_000, BigDecimal.valueOf(20), "GOOD")));
    }
    // 来源按同一分区的原顺序接管，只有最后一个位点才能关闭全部设备的首窗。
    inputs.add(new KafkaRunFixture.Input(0, "WATERMARK", stamp(MINUTE), null));
    return inputs;
  }

  void measureWindow(LegacyWindowBaseline baseline, PeriodWorkerReplyFixture worker) throws Exception {
    var limits = get(execution + "/retention").required("input");
    assertEquals(CAPACITY_WINDOW_KEYS, limits.required("maxKeys").asInt());
    assertEquals(CAPACITY_WINDOW_RETENTION, limits.required("policy").required("maxRetainedPositions").asInt());
    assertEquals(SEGMENT, limits.required("policy").required("segmentSize").asInt());
    var inputs = firstWindow(baseline.devices);
    assertEquals("RUNNING", post(execution + "/activate", null).at("/gate/mode").asText());
    baseline.publish(kafka, inputs);

    // 各读数有先后，接管与结算取自同一个保管快照。观察截止后不借停止过程补齐结果。
    do {
      long start = baseline.elapsedMillis();
      long offset = kafka.brokerOffset(runId);
      var retention = get(execution + "/retention");
      assertEquals(scope, retention.required("runScope").asText());
      var delivery = get(execution + "/delivery");
      if (baseline.sample(start, offset, retention, delivery, worker, target)) {
        baseline.checking();
        verifyFirstWindow(baseline.devices);
        baseline.stopping();
        facts.put("capacityWindowStop", stop());
        return;
      }
      Thread.sleep(1_000);
    } while (baseline.withinDeadline());
    throw baseline.timeout();
  }

  void verifyCapacityWindow(int recordsPerSecond) throws Exception {
    var limits = get(execution + "/retention").required("input");
    assertEquals(CAPACITY_WINDOW_KEYS, limits.required("maxKeys").asInt());
    var inputs = firstWindow(CAPACITY_WINDOW_KEYS);
    assertEquals("RUNNING", post(execution + "/activate", null).at("/gate/mode").asText());
    long started = System.nanoTime();
    var sent = kafka.sendAtRate(inputs, recordsPerSecond);
    assertEquals(Map.of(0, (long) inputs.size()), sent.offsets());
    facts.put("capacityWindowOffered", Map.of("keys", CAPACITY_WINDOW_KEYS, "positions", inputs.size(),
        "scheduledPerSecond", recordsPerSecond, "brokerAcknowledgedMillis", sent.acknowledgeMillis(),
        "submittedMillis", sent.submitMillis(), "bytes", kafka.publishedBytes(),
        "retention", CAPACITY_WINDOW_RETENTION));

    var observations = new ArrayList<Observation>();
    facts.put("capacityWindowObservations", observations);
    Observation settled;
    try {
      settled = waitForSettled(inputs.size(), CAPACITY_WINDOW_KEYS, CAPACITY_WINDOW_RETENTION, started, observations,
          Duration.ofSeconds(90));
    } catch (AssertionError unmet) {
      // 保留超时当时三段进度，不用停止后的额外排空时间改写容量结果。
      facts.put("capacityWindowDeadline", observations.get(observations.size() - 1));
      facts.put("capacityWindowBroker", kafka.position(runId));
      facts.put("capacityWindowTargetEffects", target.appliedEffects());
      throw unmet;
    }

    assertEquals(inputs.size(), settled.settled());
    assertEquals(CAPACITY_WINDOW_KEYS, settled.keys());
    verifyFirstWindow(CAPACITY_WINDOW_KEYS);
    facts.put("capacityWindowStop", stop());
  }

  private void verifyFirstWindow(int expected) throws Exception {
    assertEquals(expected, target.appliedEffects());
    var codec = new AppendEventJsonCodec();
    var devices = new HashSet<String>();
    for (String put : target.puts()) {
      var result = codec.decode(target.applied(put.split(" ", 2)[0]));
      var key = assertInstanceOf(io.gewu.platform.contracts.PublicValue.TextValue.class, result.entityKey());
      assertTrue(devices.add(key.value()), "同一设备不得重复发布首窗");
      var values = result.payload().values();
      assertEquals(time(0), values.get("start"));
      assertEquals(time(MINUTE), values.get("end"));
      assertEquals(new Int64Value(1), values.get("count"));
      assertEquals(0, BigDecimal.valueOf(20).compareTo(assertInstanceOf(DecimalValue.class, values.get("avg")).value()));
    }
    for (int device = 0; device < expected; device++) assertTrue(devices.contains("D" + device));
  }

  private JsonNode stop() throws Exception {
    var state = get(base);
    var gate = get(base + "/unit-authority").required("gate");
    var stopped = post(execution + "/stop", Map.of("expectedGateRevision", gate.required("revision").asLong(),
        "runSpecFingerprint", state.required("runSpecFingerprint").asText()));
    assertEquals("STOPPED", stopped.required("phase").asText());
    assertEquals(scope, stopped.required("runScope").asText());
    return stopped;
  }

  private record Observation(long millis, long admitted, long settled, long retained, boolean backpressured,
      long keys, long kafkaCommitted, int acknowledged) {}

  private Observation waitForSettled(long expected, long started, List<Observation> observations, Duration timeout)
      throws Exception {
    return waitForSettled(expected, expected / SEGMENT, CAPACITY, started, observations, timeout);
  }

  private Observation waitForSettled(long expected, long targetEffects, int capacity, long started,
      List<Observation> observations, Duration timeout) throws Exception {
    long deadline = System.nanoTime() + timeout.toNanos();
    Observation last;
    do {
      long committed = kafka.brokerOffset(runId);
      var input = get(execution + "/retention").required("input");
      int acknowledged = get(execution + "/delivery").required("acknowledged").asInt();
      last = new Observation(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
          input.required("admitted").asLong(), input.required("settled").asLong(), input.required("retained").asLong(),
          input.required("backpressured").asBoolean(), input.required("admittedKeys").asLong(), committed, acknowledged);
      observations.add(last);
      assertTrue(last.retained() <= capacity && committed <= last.admitted(), last::toString);
      if (last.settled() >= expected && last.acknowledged() >= targetEffects) return last;
      Thread.sleep(1_000);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("持续来源未达到结算位置 " + expected + "，原观测 " + last);
  }

  private record TargetWindow(String effectId, long startSeconds, long count, String average) {}

  private List<TargetWindow> verifyTargets() throws Exception {
    var puts = target.puts();
    assertEquals(WINDOWS, puts.size());
    var codec = new AppendEventJsonCodec();
    var windows = new HashSet<Long>();
    var verified = new ArrayList<TargetWindow>();
    for (String put : puts) {
      String effectId = put.split(" ", 2)[0];
      var row = codec.decode(target.applied(effectId));
      var values = row.payload().values();
      long starts = ((TimestampValue) values.get("start")).epochSeconds() - time(0).epochSeconds();
      assertEquals(0, starts % 60);
      long window = starts / 60;
      assertTrue(window >= 0 && window < WINDOWS && windows.add(window));
      assertEquals(new Int64Value(SEGMENT - 1), values.get("count"));
      var average = ((DecimalValue) values.get("avg")).value();
      assertEquals(0, BigDecimal.valueOf(window + 20).compareTo(average));
      verified.add(new TargetWindow(effectId, starts, SEGMENT - 1, average.toPlainString()));
    }
    assertEquals(WINDOWS, windows.size());
    return List.copyOf(verified);
  }

  private JsonNode get(String path) throws Exception {
    return http.exchange("GET", path, user, null, 200);
  }

  private JsonNode post(String path, Object body) throws Exception {
    return http.exchange("POST", path, user, body, 200);
  }
}
