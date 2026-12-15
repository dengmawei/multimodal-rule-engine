package io.gewu.platform.verification;

import static io.gewu.platform.verification.PeriodApplicationsIT.envelope;
import static io.gewu.platform.verification.PeriodApplicationsIT.event;
import static io.gewu.platform.verification.PeriodApplicationsIT.stamp;
import static io.gewu.platform.verification.PeriodApplicationsIT.time;
import static io.gewu.platform.verification.PreviewApplicationsIT.evidenceConnection;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.PublicValue.DecimalValue;
import io.gewu.platform.contracts.PublicValue.Int64Value;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.json.AppendEventJsonCodec;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 验收通过正式接口接纳、提交、确认和交付。数据库只读查询用于辨认已提交帧的原始证据。 */
final class PeriodContinuousVerifier {
  private static final int WINDOWS = 130;
  private static final long MINUTE = 60_000L;
  private static final BigDecimal TWENTY = new BigDecimal("20.00");
  private static final String QUOTA = "TIME_INPUT_RETENTION_QUOTA";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final AppendEventJsonCodec EVENTS = new AppendEventJsonCodec();

  private final PeriodDeliveryVerifier.HttpCall http;
  private final String origin;
  private final String base;
  private final String user;
  private final String input;
  private final String records;
  private final String execution;
  private final String operation;
  private final String scope;
  private final String fingerprint;
  private final String lane;
  private final Path evidence;
  private final Map<String, Object> facts;
  private final List<Map<String, Object>> receipts = new ArrayList<>();
  private final List<Map<String, Object>> timerFrames = new ArrayList<>();

  PeriodContinuousVerifier(PeriodDeliveryVerifier.HttpCall http, String origin, String base, String user,
      JsonNode registration, Map<String, Object> facts, Path evidence) {
    this.http = http;
    this.origin = origin;
    this.base = base;
    this.user = user;
    this.facts = facts;
    this.evidence = evidence;
    input = base + "/time-input";
    records = input + "/records";
    execution = input + "/execution";
    operation = registration.at("/binding/operationId").asText();
    scope = registration.at("/binding/runScope").asText();
    fingerprint = registration.at("/binding/runSpecFingerprint").asText();
    lane = registration.at("/lanes/0/laneId").asText();
    assertFalse(lane.isBlank());
    assertEquals(scope, facts.get("runScope"));
    assertEquals(operation, facts.get("operationId"));
    facts.put("sourceReceipts", receipts);
    facts.put("timerFrames", timerFrames);
  }

  void requireLegacyCrossing() throws Exception {
    for (int seq = 1; seq <= 257; seq++) {
      String id = "legacy-data-" + seq;
      record(id, seq, envelope(lane, seq, "DATA", id, null, event(id, "D1", seq * 1_000L, TWENTY, "GOOD")));
      if (seq % 32 == 0) progress("legacy admitted position " + seq);
    }
    fail("回归夹具必须使用第 257 个位置被拒绝的原制品");
  }

  void verifySourceReplays(PeriodDeliveryVerifier.Restart control) throws Exception {
    code(post(records, watermark(0), 409), "TIME_INPUT_LANE_GAP");
    record("data-1", 1, data(0));
    drain();
    assertEquals(0, results(3).required("totalEffects").asInt(), "缺少 W 时不能关闭窗口");
    var noWatermark = get(input);
    assertTrue(noWatermark.at("/binding/safeWatermarkMillis").isNull());
    facts.put("waitingWithoutWatermark", noWatermark);
    assertEquals("WAITING", post(execution + "/next", null, 200).required("state").asText());

    var lost = new ArrayList<Map<String, Object>>();
    facts.put("crossSegmentRecoveredResponses", lost);
    String prefix = input.substring(origin.length()) + "/";
    try (var relay = new PeriodWorkerReplyFixture(origin, prefix, "Authorization")) {
      for (int w = 0; w < WINDOWS; w++) {
        int position = w * 2 + 1;
        if (position == 257) {
          lost.add(recoverReply(relay, control, "data-" + (w + 1), position, data(w)));
        } else if (w != 0) {
          record("data-" + (w + 1), position, data(w));
        }
        if (position + 1 == 256) {
          lost.add(recoverReply(relay, control, "watermark-" + (w + 1), position + 1, watermark(w)));
        } else {
          record("watermark-" + (w + 1), position + 1, watermark(w));
        }
        if (w == 0 || (w + 1) % 8 == 0 || w == WINDOWS - 1) {
          var outstanding = drain(w == WINDOWS - 1);
          if (outstanding != null) {
            assertEquals(w, results(3).required("totalEffects").asInt());
            var observation = get(base.substring(0, base.lastIndexOf('/')) + "/observations/" + operation + "/time");
            assertTrue(observation.required("range").isNull(), "持续输入没有最终 H");
            assertFalse(observation.at("/calculation/detailComplete").asBoolean(), "此处逐帧详情应达到截断");
            assertEquals(130, observation.at("/capture/committedEffects").asInt());
            assertEquals(129, observation.at("/capture/capturedEffects").asInt());
            assertEquals(1, observation.at("/capture/pendingEffects").asInt());
            assertEquals("CAPTURE", observation.at("/calculation/waitingFor").asText());
            facts.put("authoritativeCaptureBacklogWithTruncatedDetails", observation);
            assertEquals(1, post(execution + "/capture", outstanding, 200).required("effects").asInt());
          }
          assertEquals(w + 1, results(3).required("totalEffects").asInt());
          progress("captured " + (w + 1) + " windows through source position " + (position + 1));
        }
      }
    }

    assertEquals(260, receipts.size());
    assertEquals(WINDOWS, timerFrames.size());
    verifyPersistedSourceFacts();
    verifySourcePages();
    System.out.println("CONTINUOUS_SOURCE_EVIDENCE scope=" + scope + " source=260 timers=130 results=130");
  }

  void verifyWatermarkJumpAndSegmentReclamation() throws Exception {
    var originMillis = time(0).instant().toEpochMilli();
    record("data-12", 1, temperature(1, "data-12", 5_000L, "12.00"));
    record("data-32", 2, temperature(2, "data-32", 45_000L, "32.00"));
    record("data-30", 3, temperature(3, "data-30", 125_000L, "30.00"));
    drain();
    var beforeWatermark = results(8);
    assertEquals(0, beforeWatermark.required("totalEffects").asInt());
    assertTrue(timerFrames.isEmpty());
    facts.put("beforeWatermark", beforeWatermark);

    // 唯一的 W 跨四个窗口。只对已注册窗口排空定时器，空窗没有业务效果。
    record("watermark-240", 4, envelope(lane, 4, "WATERMARK", "watermark-240", stamp(4 * MINUTE), null));
    drain();
    var afterWatermark = results(8);
    assertEquals(2, afterWatermark.required("totalEffects").asInt());
    assertFalse(afterWatermark.required("truncated").asBoolean());
    assertEquals(2, afterWatermark.required("effects").size());
    var actual = new java.util.TreeMap<Long, Map<String, Object>>();
    var ids = new HashSet<String>();
    for (var row : afterWatermark.required("effects")) {
      var output = EVENTS.decode(row.required("eventPayload").asText());
      var payload = output.payload().values();
      long start = ((TimestampValue) payload.get("start")).instant().toEpochMilli() - originMillis;
      long end = ((TimestampValue) payload.get("end")).instant().toEpochMilli() - originMillis;
      String effect = row.required("effectId").asText();
      assertEquals(output.eventId().value(), effect);
      assertTrue(ids.add(effect));
      assertEquals(new TextValue("D1"), output.entityKey());
      assertEquals("temperature-window", output.recordKind());
      assertEquals(Set.of("GOOD"), output.quality().flags());
      assertEquals(time(end), output.eventTime());
      assertNull(actual.put(start / 1000L, Map.of("endSeconds", end / 1000L,
          "count", ((Int64Value) payload.get("count")).value(),
          "average", ((DecimalValue) payload.get("avg")).value().toPlainString())));
    }
    assertEquals(Map.of(0L, Map.of("endSeconds", 60L, "count", 2L, "average", "22.00"),
        120L, Map.of("endSeconds", 180L, "count", 1L, "average", "30.00")), actual);

    var deadlines = timerFrames.stream().map(item -> (JsonNode) item.get("timer"))
        .map(timer -> timer.at("/dueTime/epochSeconds").asLong() - originMillis / 1000L).toList();
    assertEquals(List.of(60L, 180L), deadlines);
    var settled = get(input);
    assertEquals(4, settled.at("/lanes/0/settled").asInt());
    assertEquals(originMillis + 4 * MINUTE, settled.at("/binding/safeWatermarkMillis").asLong());
    assertEquals("WAITING", post(execution + "/next", null, 200).required("state").asText());
    facts.put("afterWatermark", afterWatermark);
    facts.put("windowsByStartSecond", actual);
    facts.put("timerDueSeconds", deadlines);
    facts.put("sourceFinal", settled);

    // 逐段调用正式回收。第二次必须推进新的前缀，捕获结果仍由原效果身份查询。
    var reclaimed = new ArrayList<JsonNode>();
    facts.put("consecutiveSegmentReclamation", reclaimed);
    for (int segment = 1; segment <= 2; segment++) {
      var receipt = post(execution + "/retention/compact",
          Map.of("laneId", lane, "segment", segment, "releaseCapturedOutputs", false), 200);
      assertEquals(segment * 2L, receipt.required("sourceReclaimedThrough").asLong());
      assertEquals(4 - segment * 2, receipt.at("/retention/input/retained").asInt());
      assertEquals(4, receipt.at("/retention/input/settled").asInt());
      assertEquals(0, receipt.required("effectsReleased").asInt());
      reclaimed.add(receipt);
      code(http.exchange("GET", input + "/lanes/" + lane + "/segments/" + segment + "/records?after=0&limit=1",
          user, null, 410), "TIME_INPUT_POSITION_RECLAIMED");
    }
    assertEquals(afterWatermark, results(8));
    progress("one watermark drained 2 timers, skipped 2 empty windows and reclaimed 2 source segments");
    System.out.println("CONTINUOUS_WATERMARK_JUMP_PASS scope=" + scope + " windows=2 timers=2 reclaimedSegments=2");
  }

  private Object temperature(int position, String id, long eventMillis, String value) {
    return envelope(lane, position, "DATA", id, null, event(id, "D1", eventMillis, new BigDecimal(value), "GOOD"));
  }

  void verifyPreviouslyCompletedSource(JsonNode former) throws Exception {
    // 两次真实丢失回执及每个独立定时帧来自原进程，全程沿用原运行身份。
    assertEquals(260, former.required("sourceReceipts").size());
    assertEquals(WINDOWS, former.required("timerFrames").size());
    var recoveredPositions = new ArrayList<Integer>();
    for (var item : former.required("crossSegmentRecoveredResponses")) {
      recoveredPositions.add(item.required("sourcePosition").asInt());
    }
    assertEquals(List.of(256, 257), recoveredPositions);
    assertEquals(1, former.at("/authoritativeCaptureBacklogWithTruncatedDetails/capture/pendingEffects").asInt());
    for (String field : List.of("sourceReceipts", "timerFrames", "crossSegmentRecoveredResponses",
        "waitingWithoutWatermark", "authoritativeCaptureBacklogWithTruncatedDetails")) {
      facts.put(field, former.required(field));
    }
    verifyPersistedSourceFacts();
    assertEquals(former.required("sourceFinal"), facts.get("sourceFinal"), "复验不改变原已结算输入");
    verifySourcePages();
    System.out.println("CONTINUOUS_SOURCE_READ_RECHECK scope=" + scope + " source=260 timers=130 results=130");
  }

  void verifyPreviouslyCompactedSource(JsonNode former) throws Exception {
    assertTrue(former.required("complete").asBoolean());
    assertEquals(16, former.at("/releasedPrefix/sourceReclaimedThrough").asInt());
    var source = get(input);
    assertEquals(former.required("postRecoverySource"), source);
    facts.put("sourceFinal", source);

    String segments = input + "/lanes/" + lane + "/segments";
    var page = get(segments + "?after=0&limit=1");
    assertEquals(16, page.required("releasedThrough").asInt());
    assertEquals(2, page.at("/segments/0/segment").asInt());
    assertEquals(18, page.at("/segments/0/settledThrough").asInt());
    var first = get(segments + "/2/records?after=16&limit=1");
    assertEquals(17, first.required("nextAfterPosition").asInt());
    assertEquals(JSON.readTree(JSON.writeValueAsString(data(8))), first.at("/records/0/request"));
    assertEquals(get(records + "/data-9"), first.at("/records/0/receipt"));
    var last = get(segments + "/2/records?after=17&limit=1");
    assertTrue(last.required("nextAfterPosition").isNull());
    assertEquals(JSON.readTree(JSON.writeValueAsString(watermark(8))), last.at("/records/0/request"));
    assertEquals(get(records + "/watermark-9"), last.at("/records/0/receipt"));
    code(http.exchange("GET", segments + "/1/records?after=0&limit=1", user, null, 410), "TIME_INPUT_POSITION_RECLAIMED");
    code(http.exchange("GET", segments + "?limit=1&limit=2", user, null, 400), "INVALID_START_REQUEST");
    code(http.exchange("GET", segments + "?unknown=1", user, null, 400), "INVALID_START_REQUEST");
    facts.put("retainedReplayAfterCompaction", List.of(page, first, last));
    System.out.println("CONTINUOUS_QUOTA_READ_RECHECK scope=" + scope + " retained=17/18 released=16");
  }

  private void verifyPersistedSourceFacts() throws Exception {
    var source = get(input);
    assertEquals(260L, source.at("/lanes/0/admitted").asLong());
    assertEquals(260L, source.at("/lanes/0/settled").asLong());
    assertEquals(time(WINDOWS * MINUTE).instant().toEpochMilli(), source.at("/binding/safeWatermarkMillis").asLong());
    facts.put("sourceFinal", source);
    var compactView = get(execution + "/retention");
    facts.put("retentionSummary", compactView);
    var read = results(3);
    assertTrue(read.required("truncated").asBoolean());
    assertEquals(WINDOWS, read.required("totalEffects").asInt());
    assertEquals(3, read.required("effects").size());
    facts.put("truncatedResults", read);
    var complete = results(256);
    verifyWindows(complete, WINDOWS);
    facts.put("continuousResults", complete);
  }

  private void verifySourcePages() throws Exception {
    String resource = input + "/lanes/" + lane + "/segments";
    var segments = get(resource + "?after=0&limit=4");
    facts.put("segmentSummary", segments);
    requireBoundaryReplays(segments);
    code(http.exchange("GET", resource + "?limit=1&limit=2", user, null, 400), "INVALID_START_REQUEST");
    code(http.exchange("GET", resource + "?unknown=1", user, null, 400), "INVALID_START_REQUEST");
  }

  private Map<String, Object> recoverReply(PeriodWorkerReplyFixture relay, PeriodDeliveryVerifier.Restart control,
      String delivery, int position, Object request) throws Exception {
    relay.dropNext("records");
    code(post(relay.origin() + records.substring(origin.length()), request, 502), "FIXTURE_ACK_LOST");
    var dropped = relay.dropped();
    assertNotNull(dropped, "只有正式服务返回的成功回执才能用于应答丢失注入");
    var process = control.restart();

    var prior = get(records + "/" + delivery);
    assertEquals(dropped, prior);
    var repeated = record(delivery, position, request);
    assertEquals(prior, repeated);
    var wrong = position == 256 ? envelope(lane, 256, "WATERMARK", delivery, stamp(128 * MINUTE + 1), null)
        : envelope(lane, 257, "DATA", delivery, null, event(delivery, "D1", 128 * MINUTE, new BigDecimal("21.00"), "GOOD"));
    code(post(records, wrong, 409), "TIME_INPUT_DELIVERY_CONFLICT");
    return Map.of("sourcePosition", position, "receipt", prior, "controller", process);
  }

  private void requireBoundaryReplays(JsonNode response) throws Exception {
    var segments = response.required("segments");
    assertEquals(2, segments.size());
    assertEquals(1, segments.get(0).required("segment").asInt());
    assertEquals(256, segments.get(0).required("admittedThrough").asInt());
    assertEquals(2, segments.get(1).required("segment").asInt());
    assertEquals(257, segments.get(1).required("firstPosition").asInt());
    assertEquals(260, segments.get(1).required("settledThrough").asInt());
    var first = get(input + "/lanes/" + lane + "/segments/1/records?after=255&limit=1");
    var second = get(input + "/lanes/" + lane + "/segments/2/records?after=256&limit=1");
    assertTrue(first.required("nextAfterPosition").isNull());
    assertEquals(257, second.required("nextAfterPosition").asInt());
    assertEquals(256, first.at("/records/0/receipt/sourcePosition").asInt());
    assertEquals(257, second.at("/records/0/receipt/sourcePosition").asInt());
    assertEquals(JSON.readTree(JSON.writeValueAsString(watermark(127))), first.at("/records/0/request"));
    assertEquals(JSON.readTree(JSON.writeValueAsString(data(128))), second.at("/records/0/request"));
    assertEquals(get(records + "/watermark-128"), first.at("/records/0/receipt"));
    assertEquals(get(records + "/data-129"), second.at("/records/0/receipt"));
    facts.put("boundaryPagedReplay", List.of(first, second));
  }

  void verifyQuotaAndStop(ReceiptTargetFixture target, PeriodDeliveryVerifier.Restart worker,
      TimeObservationBrowser browser) throws Exception {
    assertNotNull(target);
    for (int w = 0; w < 8; w++) {
      record("data-" + (w + 1), w * 2 + 1, data(w));
      record("watermark-" + (w + 1), w * 2 + 2, watermark(w));
    }
    record("data-9", 17, data(8));
    drain();
    verifyWindows(results(256), 8);
    code(post(records, watermark(8), 429), QUOTA);
    assertEquals(17, get(input).at("/lanes/0/admitted").asInt());
    assertEquals(get(records + "/data-9"), post(records, data(8), 200));
    var backpressure = get(execution + "/retention");
    assertTrue(backpressure.at("/input/backpressured").asBoolean());
    assertEquals(17, backpressure.at("/input/retained").asInt());
    assertEquals(0, backpressure.at("/input/pending").asInt());
    facts.put("quotaAtSeventeen", backpressure);

    var delivery = get(execution + "/delivery");
    String oldest = delivery.required("firstPendingEffectId").asText();
    String advance = execution + "/delivery/" + oldest + "/advance";
    var unknown = post(advance, null, 202);
    assertEquals("UNKNOWN", unknown.required("state").asText());
    assertEquals(1, target.appliedEffects());
    long priorTarget = target.pid();
    target.stopForFailure();
    assertEquals(unknown, post(advance, null, 202));
    var before = get(base + "/unit-authority");
    var stopped = post(execution + "/stop", Map.of("expectedGateRevision", before.at("/gate/revision").asLong(),
        "runSpecFingerprint", fingerprint), 200);
    assertEquals("STOPPED", stopped.required("phase").asText());
    assertEquals(scope, stopped.required("runScope").asText());
    assertEquals(8, results(256).required("totalEffects").asInt(), "STOP 不产生尾窗");
    assertEquals(1, get(execution + "/delivery").required("unknown").asInt());
    assertTrue(get(execution + "/retention").required("deliveryPending").asBoolean());
    requireRunReferencesAfterStop();
    var compact = Map.of("laneId", lane, "segment", 1, "releaseCapturedOutputs", false);
    var refusal = post(execution + "/retention/compact", compact, 409);
    code(refusal, "TIME_RETENTION_DELIVERY_PENDING");
    assertEquals(1, get(records + "/data-1").required("sourcePosition").asInt());
    facts.put("whileStoppedAndDeliveryUnknown", Map.of("run", stopped, "delivery", unknown, "compaction", refusal));
    progress("stopped with open window and protected original target effect");
    if (browser != null) {
      browser.witness("continuous-source-pressure", Map.of("operation", operation, "retained", 17, "capacity", 17,
          "backpressured", true, "pendingCapture", 0, "unknownDelivery", 1, "phaseLabel", "已停止"));
    }

    target.start();
    assertNotEquals(priorTarget, target.pid());
    for (int effects = 0; effects < 8; effects++) {
      delivery = get(execution + "/delivery");
      var pending = delivery.required("firstPendingEffectId").asText();
      assertFalse(pending.isBlank());
      var path = execution + "/delivery/" + pending + "/advance";
      var observed = post(path, null, 202);
      assertEquals("TARGET_OBSERVED", observed.required("state").asText());
      var acknowledged = post(path, null, 200);
      assertEquals("ACKNOWLEDGED", acknowledged.required("state").asText());
      if (oldest.equals(pending)) assertEquals(unknown.required("attemptId"), acknowledged.required("attemptId"));
    }
    delivery = get(execution + "/delivery");
    assertTrue(delivery.required("firstPendingEffectId").isNull());
    assertEquals(8, delivery.required("acknowledged").asInt());
    assertEquals(8, target.puts().size());
    facts.put("deliveredBeforeReclamation", delivery);
    var reclaimed = post(execution + "/retention/compact", compact, 200);
    assertEquals(16, reclaimed.required("sourceReclaimedThrough").asInt());
    assertTrue(reclaimed.required("framesReclaimed").asLong() > 0);
    assertEquals(0, reclaimed.required("effectsReleased").asInt());
    assertEquals(1, reclaimed.at("/retention/input/retained").asInt());
    facts.put("releasedPrefix", reclaimed);
    progress("reclaimed first 16 source positions after querying and acknowledging the original target effects");
    code(http.exchange("GET", records + "/data-1", user, null, 404), "TIME_INPUT_RECEIPT_NOT_FOUND");
    code(post(records, data(0), 410), "TIME_INPUT_POSITION_RECLAIMED");
    code(http.exchange("GET", input + "/lanes/" + lane + "/segments/1/records?after=0&limit=1", user, null, 410),
        "TIME_INPUT_POSITION_RECLAIMED");
    assertEquals(17, get(records + "/data-9").required("sourcePosition").asInt());
    verifyWindows(results(256), 8);

    facts.put("workerAfterCompaction", worker.restart());
    var fence = get(base + "/unit-authority").at("/gate/revision").asLong();
    String recoveryId = "resume-continuous-after-compaction";
    var candidate = post(execution + "/recoveries", Map.of("recoveryId", recoveryId, "expectedGateRevision", fence,
        "resumeRunSpecFingerprint", fingerprint), 200);
    assertEquals("FENCED", candidate.required("state").asText());
    var active = post(execution + "/recoveries/" + recoveryId + "/advance", null, 200);
    assertEquals("ACTIVE", active.required("state").asText());
    assertEquals(scope, active.required("runScope").asText());
    drain();
    assertEquals(8, results(256).required("totalEffects").asInt());
    record("watermark-9", 18, watermark(8));
    var outstanding = drain(true);
    assertNotNull(outstanding);
    code(post(execution + "/capture", outstanding, 409), "TIME_EXECUTION_CAPTURE_LIMIT");
    var blockedCapture = get(base.substring(0, base.lastIndexOf('/')) + "/observations/" + operation + "/time");
    assertEquals("CAPTURE_QUOTA", blockedCapture.at("/calculation/waitingFor").asText());
    assertEquals(9, blockedCapture.at("/capture/committedEffects").asInt());
    assertEquals(8, blockedCapture.at("/capture/capturedEffects").asInt());
    assertEquals(1, blockedCapture.at("/capture/pendingEffects").asInt());
    facts.put("captureBackpressureAfterScopeResume", blockedCapture);
    if (browser != null) {
      browser.witness("continuous-capture-pressure", Map.of("operation", operation, "retained", 2, "capacity", 17,
          "backpressured", false, "pendingCapture", 1, "unknownDelivery", 0));
    }

    var releasedOutputs = post(execution + "/retention/outputs/release", null, 200);
    assertEquals(8, releasedOutputs.at("/effects/released").asInt());
    assertEquals(9, releasedOutputs.at("/effects/produced").asInt());
    assertEquals(8, releasedOutputs.at("/effects/captured").asInt());
    assertEquals(1, post(execution + "/capture", outstanding, 200).required("effects").asInt());
    var result = results(256);
    assertEquals(9, result.required("totalEffects").asInt());
    assertTrue(result.required("truncated").asBoolean());
    assertEquals(1, result.required("effects").size());
    var resumedWindow = EVENTS.decode(result.at("/effects/0/eventPayload").asText());
    assertEquals(new Int64Value(1), resumedWindow.payload().values().get("count"));
    assertEquals(0, TWENTY.compareTo(((DecimalValue) resumedWindow.payload().values().get("avg")).value()));
    assertEquals(time(8 * MINUTE), resumedWindow.payload().values().get("start"));
    assertEquals(time(9 * MINUTE), resumedWindow.payload().values().get("end"));
    assertEquals(Set.of("GOOD"), resumedWindow.quality().flags());
    String newEffect = result.at("/effects/0/effectId").asText();
    String newAdvance = execution + "/delivery/" + newEffect + "/advance";
    assertEquals("TARGET_OBSERVED", post(newAdvance, null, 202).required("state").asText());
    assertEquals("ACKNOWLEDGED", post(newAdvance, null, 200).required("state").asText());
    assertEquals(9, target.appliedEffects());
    assertEquals(9, target.puts().size());
    facts.put("releasedAcknowledgedOutputs", releasedOutputs);
    facts.put("postRecoveryResults", result);
    facts.put("postRecoverySource", get(input));
    progress("resumed original scope; released 8 proved outputs and delivered the ninth window");
    System.out.println("CONTINUOUS_RETENTION_EVIDENCE scope=" + scope + " reclaimed=16 openWindowResumed=true results=9");
  }

  void verifyReleasedCaptureReplay(ReceiptTargetFixture target, PeriodDeliveryVerifier.Restart control,
      PeriodDeliveryVerifier.Restart worker) throws Exception {
    record("data-1", 1, data(0));
    record("watermark-1", 2, watermark(0));
    var first = drain(true);
    assertNotNull(first);
    var originalReceipt = post(execution + "/capture", first, 200);
    assertEquals(1, originalReceipt.required("effects").asInt());
    String firstEffect = results(3).at("/effects/0/effectId").asText();
    var firstTarget = execution + "/delivery/" + firstEffect + "/advance";
    assertEquals("UNKNOWN", post(firstTarget, null, 202).required("state").asText());
    assertEquals("TARGET_OBSERVED", post(firstTarget, null, 202).required("state").asText());
    assertEquals("ACKNOWLEDGED", post(firstTarget, null, 200).required("state").asText());

    record("data-2", 3, data(1));
    record("watermark-2", 4, watermark(1));
    var second = drain(true);
    assertNotNull(second);
    code(post(execution + "/capture", second, 409), "TIME_EXECUTION_CAPTURE_LIMIT");
    var release = post(execution + "/retention/outputs/release", null, 200);
    var released = release.required("effects");
    assertEffectTotals(released, 2, 1, 1);
    requirePhysicalFrame(first.get("frame"));
    var afterRelease = results(3);
    assertEquals(1, afterRelease.required("totalEffects").asInt());
    assertTrue(afterRelease.required("effects").isEmpty());
    var noTargetPending = get(execution + "/delivery");
    assertTrue(noTargetPending.required("firstPendingEffectId").isNull());
    var originalBeforeSecond = post(execution + "/capture", first, 200);
    assertEquals(originalReceipt, originalBeforeSecond);
    assertEquals(released, get(execution + "/retention").required("effects"));
    assertEquals(afterRelease, results(3));
    assertEquals(noTargetPending, get(execution + "/delivery"));
    assertEquals(1, target.puts().size());
    facts.put("replayedReleasedEffectBeforeSecondCapture", Map.of("effects", released, "result", afterRelease,
        "delivery", noTargetPending, "receipt", originalBeforeSecond));

    assertEquals(1, post(execution + "/capture", second, 200).required("effects").asInt());
    var before = results(3);
    assertEquals(2, before.required("totalEffects").asInt());
    assertEquals(1, before.required("effects").size());
    String secondEffect = before.at("/effects/0/effectId").asText();
    assertNotEquals(firstEffect, secondEffect);
    var delivery = get(execution + "/delivery");
    assertEquals(secondEffect, delivery.required("firstPendingEffectId").asText());
    var totals = get(execution + "/retention").required("effects");
    assertEffectTotals(totals, 2, 2, 1);

    assertEquals(originalReceipt, post(execution + "/capture", first, 200));
    assertEquals(before, results(3));
    assertEquals(delivery, get(execution + "/delivery"));
    assertEquals(totals, get(execution + "/retention").required("effects"));

    long priorRevision = get(base + "/unit-authority").at("/gate/revision").asLong();
    var stopped = post(execution + "/stop", Map.of("expectedGateRevision", priorRevision, "runSpecFingerprint", fingerprint), 200);
    assertEquals("STOPPED", stopped.required("phase").asText());
    facts.put("releasedCaptureControlRestart", control.restart());
    facts.put("releasedCaptureWorkerRestart", worker.restart());
    long stopRevision = get(base + "/unit-authority").at("/gate/revision").asLong();
    String recovery = "resume-after-releasing-confirmed-effect";
    var fenced = post(execution + "/recoveries", Map.of("recoveryId", recovery, "expectedGateRevision", stopRevision,
        "resumeRunSpecFingerprint", fingerprint), 200);
    assertEquals("FENCED", fenced.required("state").asText());
    var active = post(execution + "/recoveries/" + recovery + "/advance", null, 200);
    assertEquals("ACTIVE", active.required("state").asText());
    assertEquals(scope, active.required("runScope").asText());

    var rebound = currentOwner(first.get("binding"));
    var oldFrame = first.get("frame");
    requirePhysicalFrame(oldFrame);
    var stale = post(execution + "/capture", first, 409);
    code(stale, "TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
    var retry = post(execution + "/capture", Map.of("binding", rebound, "frame", oldFrame), 200);
    assertEquals(originalReceipt, retry);
    assertEquals(before, results(3));
    assertEquals(delivery, get(execution + "/delivery"));
    assertEquals(totals, get(execution + "/retention").required("effects"));
    assertEquals(1, target.appliedEffects());
    assertEquals(1, target.puts().size(), "旧效果被查询应答后不能产生新的目标写入");
    facts.put("releasedCaptureIdempotence", Map.of("releasedEffect", firstEffect, "pendingEffect", secondEffect,
        "originalFrame", oldFrame, "currentBinding", rebound, "prior", originalReceipt,
        "replayedAfterReplacement", retry, "delivery", delivery, "totals", totals, "rejectedOldBinding", stale));
    progress("retired latest captured effect returned only original receipt across real control and Worker restarts");
  }

  private static void assertEffectTotals(JsonNode progress, int produced, int captured, int released) {
    assertEquals(produced, progress.required("produced").asInt());
    assertEquals(captured, progress.required("captured").asInt());
    assertEquals(released, progress.required("released").asInt());
  }

  private JsonNode currentOwner(JsonNode first) throws Exception {
    var authority = get(base + "/unit-authority");
    String unit = first.at("/unitId/value").asText();
    var assignment = java.util.stream.StreamSupport.stream(authority.required("assignments").spliterator(), false)
        .filter(candidate -> unit.equals(candidate.required("unitId").asText())).findFirst().orElseThrow();
    var binding = (ObjectNode) first.deepCopy();
    long epoch = assignment.required("ownerEpoch").asLong();
    assertTrue(epoch > first.required("ownerEpoch").asLong());
    assertEquals("ARMED", assignment.required("state").asText());
    binding.put("ownerEpoch", epoch);
    binding.set("commitBranchId", JSON.valueToTree(Map.of("value", assignment.required("commitBranchId").asText())));
    binding.set("permitId", JSON.valueToTree(Map.of("value", assignment.required("permitId").asText())));
    return binding;
  }

  private void requirePhysicalFrame(JsonNode frame) throws Exception {
    try (var con = evidenceConnection(); var query = con.prepareStatement(
        "SELECT COUNT(*) FROM task_time_execution_frame WHERE operation_id=? AND frame_digest=?")) {
      con.setReadOnly(true);
      query.setString(1, operation);
      query.setString(2, frame.at("/digest/value").asText());
      try (var row = query.executeQuery()) {
        assertTrue(row.next());
        assertEquals(1, row.getLong(1), "只有仍可验证的原始帧可返回原捕获回执");
      }
    }
  }

  private void requireRunReferencesAfterStop() throws Exception {
    try (var con = evidenceConnection(); var query = con.prepareStatement(
        "SELECT state FROM task_run_package_reference WHERE operation_id=? ORDER BY digest")) {
      con.setReadOnly(true);
      query.setString(1, operation);
      try (var rows = query.executeQuery()) {
        var references = new ArrayList<String>();
        while (rows.next()) references.add(rows.getString(1));
        assertEquals(List.of("ACQUIRED", "ACQUIRED"), references);
        facts.put("protectedRunPackageReferences", references);
      }
    }
  }

  private void drain() throws Exception {
    assertNull(drain(false));
  }

  private Map<String, JsonNode> drain(boolean holdNewest) throws Exception {
    var committed = new LinkedHashMap<String, Map<String, JsonNode>>();
    for (int rounds = 0; rounds < 240; rounds++) {
      var next = post(execution + "/next", null, 200);
      String state = next.required("state").asText();
      if ("WAITING".equals(state)) {
        return captureBusinessOutputs(committed, holdNewest);
      }
      if ("SOURCE_PROGRESS_SETTLED".equals(state)) continue;
      assertTrue(Set.of("COMMITTED", "AWAITING_CONFIRMATION").contains(state), state);
      var binding = next.required("binding");
      var frame = next.at("/receipt/frame");
      assertEquals(scope, binding.at("/runScope/value").asText());
      var proof = Map.of("binding", binding, "frame", frame);
      assertTrue(post(execution + "/confirm", proof, 200).required("recoveryConfirmed").asBoolean());
      assertNull(committed.put(frame.at("/digest/value").asText(), proof), "一个 drain 不应重复结算原帧");
    }
    return fail("已保管的输入未在夹具限定轮数内排空");
  }

  private Map<String, JsonNode> captureBusinessOutputs(Map<String, Map<String, JsonNode>> committed,
      boolean holdNewest) throws Exception {
    if (committed.isEmpty()) return null;
    var original = readOriginalFrames(committed.keySet());
    assertEquals(committed.keySet(), original.keySet(), "实际 Worker 返回的每个帧都应有同一 MySQL 原件");
    var capture = new ArrayList<Map<String, JsonNode>>();
    for (var entry : committed.entrySet()) {
      var frame = original.get(entry.getKey());
      var round = frame.required("round");
      if (round.hasNonNull("timer")) {
        assertFalse(round.hasNonNull("input"), "timer 执行轮次不能借用业务来源位置");
        timerFrames.add(Map.of("frameDigest", entry.getKey(), "stateSeq", frame.required("stateSeq"), "timer", round.required("timer")));
      }
      if (java.util.stream.StreamSupport.stream(frame.required("outputs").spliterator(), false)
          .anyMatch(output -> "DATA".equals(output.required("kind").asText()))) {
        capture.add(entry.getValue());
      }
    }
    Map<String, JsonNode> held = null;
    if (holdNewest) {
      assertFalse(capture.isEmpty());
      held = capture.remove(capture.size() - 1);
    }
    for (var proof : capture) {
      var captured = post(execution + "/capture", proof, 200);
      assertEquals(1, captured.required("effects").asInt());
    }
    return held;
  }

  private Map<String, JsonNode> readOriginalFrames(Set<String> digests) throws Exception {
    String slots = String.join(",", Collections.nCopies(digests.size(), "?"));
    for (int attempt = 1; ; attempt++) {
      var original = new HashMap<String, JsonNode>();
      try (var con = evidenceConnection(); var stmt = con.prepareStatement(
          "SELECT frame_digest,payload FROM task_time_execution_frame WHERE operation_id=? AND frame_digest IN (" + slots + ")")) {
        con.setReadOnly(true);
        stmt.setString(1, operation);
        int parameter = 2;
        for (var digest : digests) stmt.setString(parameter++, digest);
        try (var rows = stmt.executeQuery()) {
          while (rows.next()) original.put(rows.getString(1), JSON.readTree(rows.getString(2)));
        }
        return original;
      } catch (SQLException interruptedRead) {
        var state = interruptedRead.getSQLState();
        // 只重试同一组帧的只读证据查询。持久输入、帧摘要和效果判定保持原条件。
        if (attempt == 3 || state == null || !state.startsWith("08")) throw interruptedRead;
        progress("retried read-only frame evidence after SQLSTATE " + state);
        Thread.sleep(500);
      }
    }
  }

  private void verifyWindows(JsonNode result, int size) {
    assertEquals(size, result.required("totalEffects").asInt());
    assertFalse(result.required("truncated").asBoolean());
    assertEquals(size, result.required("effects").size());
    var starts = new HashSet<Long>();
    var ids = new HashSet<String>();
    var windows = new HashSet<String>();
    for (var row : result.required("effects")) {
      var output = EVENTS.decode(row.required("eventPayload").asText());
      var payload = output.payload().values();
      var start = (TimestampValue) payload.get("start");
      long offset = start.instant().toEpochMilli() - time(0).instant().toEpochMilli();
      assertTrue(offset >= 0 && offset < size * MINUTE && offset % MINUTE == 0, "实际窗口起点必须与输入一致");
      assertTrue(starts.add(offset));
      assertTrue(ids.add(row.required("effectId").asText()));
      assertEquals(output.eventId().value(), row.required("effectId").asText());
      assertTrue(windows.add(((TextValue) payload.get("windowId")).value()));
      assertEquals(new TextValue("D1"), output.entityKey());
      assertEquals("temperature-window", output.recordKind());
      assertEquals(new Int64Value(1), payload.get("count"));
      assertEquals(0, TWENTY.compareTo(((DecimalValue) payload.get("avg")).value()));
      assertEquals(time(offset + MINUTE), payload.get("end"));
      assertEquals(output.eventTime(), payload.get("end"));
      assertEquals(Set.of("GOOD"), output.quality().flags());
    }
    assertEquals(size, windows.size());
  }

  private JsonNode results(int limit) throws Exception {
    var result = get(execution + "/results/" + limit);
    assertEquals(scope, result.required("runScope").asText());
    assertEquals(fingerprint, result.required("runSpecFingerprint").asText());
    return result;
  }

  private JsonNode record(String id, int position, Object request) throws Exception {
    var receipt = post(records, request, 200);
    assertEquals(id, receipt.required("deliveryId").asText());
    assertEquals(position, receipt.required("sourcePosition").asInt());
    assertEquals(lane, receipt.required("laneId").asText());
    receipts.add(Map.of("request", request, "receipt", receipt));
    return receipt;
  }

  private Object data(int window) {
    String delivery = "data-" + (window + 1);
    return envelope(lane, window * 2 + 1, "DATA", delivery, null, event(delivery, "D1", window * MINUTE, TWENTY, "GOOD"));
  }

  private Object watermark(int window) {
    return envelope(lane, window * 2 + 2, "WATERMARK", "watermark-" + (window + 1), stamp((window + 1) * MINUTE), null);
  }

  private JsonNode get(String url) throws Exception {
    return http.exchange("GET", url, user, null, 200);
  }

  private JsonNode post(String url, Object body, int status) throws Exception {
    return http.exchange("POST", url, user, body, status);
  }

  private static void code(JsonNode reply, String expected) {
    assertEquals(expected, reply.required("code").asText());
  }

  private void progress(String fact) throws Exception {
    Files.writeString(evidence.resolve("fixture-progress.log"), Instant.now() + " " + scope + " " + fact + "\n",
        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
  }
}
