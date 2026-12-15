package io.gewu.platform.verification;

import static io.gewu.platform.verification.PreviewApplicationsIT.evidenceConnection;
import static org.junit.jupiter.api.Assertions.*;

import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 所有业务轮次走正式 HTTP。SQL 仅核查和隔离注入本次测试空间的原始材料。 */
final class PeriodRecoveryVerifier {
  @FunctionalInterface interface Endpoint {
    JsonNode call(String method, String url, String token, Object body, int status) throws Exception;
  }

  private final Endpoint http;
  private final PeriodDeliveryVerifier.Restart control;
  private final PeriodDeliveryVerifier.Restart worker;
  private final PeriodWorkerReplyFixture replies;
  private final String base;
  private final String execution;
  private final String owner;
  private final Map<String, Object> facts;
  private final JsonMapper json = JsonMapper.builder().build();

  PeriodRecoveryVerifier(Endpoint http, PeriodDeliveryVerifier.Restart control, PeriodDeliveryVerifier.Restart worker,
      PeriodWorkerReplyFixture replies, String base, String owner, Map<String, Object> facts) {
    this.http = http;
    this.control = control;
    this.worker = worker;
    this.replies = replies;
    this.base = base;
    this.execution = base + "/time-input/execution";
    this.owner = owner;
    this.facts = facts;
  }

  void beforeR() throws Exception {
    var original = next("COMMITTED");
    assertEquals("DATA", kind(original));
    var confirmation = confirmation(original);
    assertEquals("TIME_EXECUTION_RECOVERY_CONFIRMATION_REQUIRED", invoke("POST", execution + "/capture", confirmation, 409)
        .required("code").asText());
    var replacement = worker.restart();
    long revision = gateRevision();
    var request = Map.of("recoveryId", "lose-timer-material", "expectedGateRevision", revision);
    var decision = invoke("POST", execution + "/recoveries", request, 200);
    assertEquals("FENCED", decision.required("state").asText());
    assertEquals(decision, invoke("POST", execution + "/recoveries", request, 200));

    // 删除原 DATA/注册 timer 同帧的测试行。原 head 与 Lane 仍是权威证据，恢复必须阻塞。
    var material = material(original);
    assertTrue(material.payload().contains("REGISTER"));
    material.remove();
    try {
      var blocked = advance("lose-timer-material");
      assertEquals("BLOCKED", blocked.required("state").asText());
      assertEquals("TIME_EXECUTION_RECOVERY_MATERIAL_MISSING", blocked.required("failure").asText());
      assertEquals(blocked, invoke("GET", execution + "/recoveries/lose-timer-material", null, 200));
      assertEquals(0, resultCount());
      requireStale(confirmation);
      facts.put("missingTimerMaterial", blocked);
    } finally {
      material.restore();
    }

    replies.dropNext("initial-units");
    var lost = invoke("POST", execution + "/recoveries/lose-timer-material/advance", null, 503);
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN", lost.required("code").asText());
    var ready = replies.dropped();
    assertNotNull(ready, "必须实际准备候选 B 并丢失真实 Ready 回执");
    var candidateC = worker.restart();
    var stale = invoke("POST", execution + "/recoveries/lose-timer-material/advance", null, 409);
    assertEquals("WORKER_SESSION_CHANGED", stale.required("code").asText());
    var resumed = invoke("POST", execution + "/recoveries",
        Map.of("recoveryId", "replace-ready-candidate", "expectedGateRevision", gateRevision()), 200);
    assertEquals("FENCED", resumed.required("state").asText());
    assertEquals("SUPERSEDED", advance("lose-timer-material").required("state").asText());
    assertEquals("ACTIVE", advance("replace-ready-candidate").required("state").asText());
    facts.put("candidateReplacement", Map.of("readyWithoutGrant", ready, "supersededWorker", replacement,
        "replacementWorker", candidateC, "replacementDecision", resumed, "statusBeforeReplacement", stale));
    var replayed = next("AWAITING_CONFIRMATION");
    assertEquals(original.at("/receipt/frame"), replayed.at("/receipt/frame"));
    assertNewAuthority(original, replayed);
    requireStale(confirmation);
    confirm(replayed);
    facts.put("beforeRecoveryConfirmation", Map.of("old", confirmation, "recovered", confirmation(replayed), "worker", replacement));
  }

  void duringWatermark() throws Exception {
    JsonNode callback = null;
    for (int i = 0; i < 8 && callback == null; i++) {
      var frame = next("COMMITTED");
      confirm(frame);
      if ("WATERMARK_CALLBACK".equals(kind(frame))) callback = frame;
    }
    assertNotNull(callback);
    var controlBeforeTimer = control.restart();
    var timer = next("COMMITTED");
    assertEquals("TIMER", kind(timer));

    // 新协调进程只收到原运行请求，服务端从持久帧查回 timer 回执，避免再次调用算子。
    var controlAfterCommit = control.restart();
    var retrieved = next("AWAITING_CONFIRMATION");
    assertEquals(timer.at("/receipt/frame"), retrieved.at("/receipt/frame"));
    assertEquals(timer.required("binding"), retrieved.required("binding"));
    confirm(retrieved);
    var replacement = worker.restart();
    var prior = invoke("POST", execution + "/recoveries", Map.of("recoveryId", "timer-protected",
        "expectedGateRevision", gateRevision()), 200);
    assertEquals("FENCED", prior.required("state").asText());
    var active = advance("timer-protected");
    assertEquals("ACTIVE", active.required("state").asText());
    assertEquals(prior.required("runScope"), active.required("runScope"));
    requireStale(confirmation(timer));
    JsonNode output = null;
    for (var capture : active.required("pendingCaptures")) {
      if (capture.required("frame").equals(timer.at("/receipt/frame"))) output = capture;
    }
    assertNotNull(output, "新 owner 应查到已过 R 的 timer 输出，沿原效果身份恢复捕获");
    assertTrue(output.at("/binding/ownerEpoch").asLong() > timer.at("/binding/ownerEpoch").asLong());
    var stored = invoke("POST", execution + "/capture", output, 200);
    assertEquals(1, stored.required("effects").asInt());
    assertEquals(stored, invoke("POST", execution + "/capture", output, 200));
    facts.put("pendingWatermarkRecovery", Map.of("callback", confirmation(callback), "originalTimer", confirmation(timer),
        "sameTimerAfterRestart", confirmation(retrieved), "reboundCapture", output, "controlBeforeTimer", controlBeforeTimer,
        "controlAfterCommit", controlAfterCommit, "worker", replacement));
  }

  void stopAndResume() throws Exception {
    String fingerprint = facts.get("runSpecFingerprint").toString();
    var clock = invoke("GET", base + "/time-input", null, 200);
    var stoppedAt = invoke("POST", execution + "/pause", gateRequest(fingerprint), 200);
    assertEquals("PAUSED", stoppedAt.at("/gate/mode").asText());
    assertEquals("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE", invoke("POST", execution + "/next", null, 409).required("code").asText());
    Thread.sleep(1200);
    assertEquals(clock, invoke("GET", base + "/time-input", null, 200));
    assertEquals(2, resultCount());
    assertEquals("RUNNING", invoke("POST", execution + "/resume", gateRequest(fingerprint), 200).at("/gate/mode").asText());
    var request = gateRequest(fingerprint);
    replies.rejectNext("preparations/close");
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",
        invoke("POST", execution + "/stop", request, 503).required("code").asText());
    assertNull(replies.dropped());
    assertEquals("STOPPING", invoke("GET", base, null, 200).required("phase").asText());
    assertEquals(clock, invoke("GET", base + "/time-input", null, 200));
    facts.put("stopCloseRequestLost", true);

    replies.dropNext("preparations/close");
    loseClose("/stop", request);
    var replacement = worker.restart();
    var stopped = invoke("POST", execution + "/stop", request, 200);
    assertEquals("STOPPED", stopped.required("phase").asText());
    assertEquals("TIME_WORKER_RELEASE_UNPROVEN", stopped.required("reason").asText());
    assertEquals(stopped, invoke("POST", execution + "/stop", request, 200));
    assertEquals(2, resultCount());
    long revision = gateRevision();
    var changedPlan = Map.of("recoveryId", "original-plan-resume", "expectedGateRevision", revision,
        "resumeRunSpecFingerprint", "sha256:" + "f".repeat(64));
    assertEquals("TIME_EXECUTION_RUN_SPEC_MISMATCH", invoke("POST", execution + "/recoveries", changedPlan, 409).required("code").asText());
    var resume = Map.of("recoveryId", "original-plan-resume", "expectedGateRevision", revision, "resumeRunSpecFingerprint", fingerprint);
    var fenced = invoke("POST", execution + "/recoveries", resume, 200);
    assertEquals("FENCED", fenced.required("state").asText());
    var resumed = advance("original-plan-resume");
    assertEquals("ACTIVE", resumed.required("state").asText());
    assertEquals(stopped.required("runScope"), resumed.required("runScope"));
    assertEquals("RUNNING", authority().at("/gate/mode").asText());
    assertEquals(clock, invoke("GET", base + "/time-input", null, 200));
    facts.put("pauseStopResume", Map.of("stopped", stopped, "resumed", resumed, "watermarkRetained", true,
        "replacementWorker", replacement));
  }

  JsonNode loseFinalClose() throws Exception {
    replies.dropNext("preparations/close");
    loseClose("/finish", null);
    var replacement = worker.restart();
    var terminal = invoke("POST", execution + "/finish", null, 200);
    assertEquals("FINISHED_HELD", terminal.required("phase").asText());
    assertEquals("TIME_WORKER_RELEASE_UNPROVEN", terminal.required("reason").asText());
    facts.put("finishedWithRetainedResources", Map.of("terminal", terminal, "replacementWorker", replacement));
    return terminal;
  }

  private void loseClose(String path, Object request) throws Exception {
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN", invoke("POST", execution + path, request, 503).required("code").asText());
    var receipt = replies.dropped();
    assertNotNull(receipt, "必须实际关闭后丢失响应");
    assertEquals("CLOSED", receipt.required("state").asText());
    assertEquals("STOPPING", invoke("GET", base, null, 200).required("phase").asText());
    facts.put("lostClose" + path, receipt);
  }

  void beforeTerminalCapture() throws Exception {
    var lanes = invoke("GET", base + "/time-input", null, 200);
    assertEquals("ENDED", lanes.at("/lanes/0/settledMode").asText());
    var restart = control.restart();
    next("WAITING");
    assertEquals(lanes, invoke("GET", base + "/time-input", null, 200));
    assertEquals(2, resultCount());
    facts.put("protectedTerminalRestart", restart);
  }

  void beforeTerminalIssued() throws Exception {
    var pending = next("COMMITTED");
    assertEquals("INPUT_END", kind(pending));
    confirm(pending);
    assertEquals(2, resultCount());
    var restart = control.restart();
    assertEquals(2, resultCount());
    facts.put("terminalPendingRestart", Map.of("pending", confirmation(pending), "control", restart));
  }

  private Map<String, Object> gateRequest(String fingerprint) throws Exception {
    return Map.of("expectedGateRevision", gateRevision(), "runSpecFingerprint", fingerprint);
  }

  private int resultCount() throws Exception {
    return invoke("GET", execution + "/results/16", null, 200).required("totalEffects").asInt();
  }

  private JsonNode authority() throws Exception { return invoke("GET", base + "/unit-authority", null, 200); }
  private long gateRevision() throws Exception { return authority().at("/gate/revision").asLong(); }
  private JsonNode advance(String id) throws Exception {
    return invoke("POST", execution + "/recoveries/" + id + "/advance", null, 200);
  }

  private JsonNode next(String state) throws Exception {
    var response = invoke("POST", execution + "/next", null, 200);
    assertEquals(state, response.required("state").asText());
    return response;
  }

  private void confirm(JsonNode candidate) throws Exception {
    assertTrue(invoke("POST", execution + "/confirm", confirmation(candidate), 200).required("recoveryConfirmed").asBoolean());
  }

  private void requireStale(Map<String, JsonNode> old) throws Exception {
    assertEquals("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE", invoke("POST", execution + "/confirm", old, 409).required("code").asText());
  }

  private static void assertNewAuthority(JsonNode old, JsonNode replacement) {
    assertEquals(old.at("/binding/unitId"), replacement.at("/binding/unitId"));
    assertNotEquals(old.at("/binding/commitBranchId"), replacement.at("/binding/commitBranchId"));
    assertEquals(old.at("/binding/ownerEpoch").asLong() + 1, replacement.at("/binding/ownerEpoch").asLong());
  }

  private JsonNode invoke(String method, String url, Object body, int status) throws Exception {
    return http.call(method, url, owner, body, status);
  }

  private static Map<String, JsonNode> confirmation(JsonNode result) {
    return Map.of("binding", result.required("binding"), "frame", result.at("/receipt/frame"));
  }

  private String kind(JsonNode receipt) throws Exception {
    var round = json.readTree(material(receipt).payload()).required("round");
    if (round.get("input") != null && !round.get("input").isNull()) return round.at("/input/kind").asText();
    if (round.get("timer") != null && !round.get("timer").isNull()) return "TIMER";
    return round.at("/control/kind").asText();
  }

  private Material material(JsonNode candidate) throws Exception {
    var frame = candidate.at("/receipt/frame");
    try (var connection = evidenceConnection(); var statement = connection.prepareStatement(
        "SELECT commit_branch_id,trigger_id,payload,progress_delivery_id FROM task_time_execution_frame "
            + "WHERE operation_id=? AND stage_id=? AND unit_id=? AND state_seq=? AND frame_digest=?")) {
      var basis = new Material(facts.get("operationId").toString(), frame.at("/stageId/value").asText(),
          frame.at("/unitId/value").asText(), frame.required("stateSeq").asLong(), frame.at("/digest/value").asText(),
          null, null, null, null);
      basis.bind(statement);
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next());
        return new Material(basis.operation, basis.stage, basis.unit, basis.seq, basis.digest, rows.getString(1),
            rows.getString(2), rows.getString(3), rows.getString(4));
      }
    }
  }

  private record Material(String operation, String stage, String unit, long seq, String digest, String branch,
      String trigger, String payload, String progress) {
    void bind(PreparedStatement statement) throws Exception {
      statement.setString(1, operation);
      statement.setString(2, stage);
      statement.setString(3, unit);
      statement.setLong(4, seq);
      statement.setString(5, digest);
    }

    void remove() throws Exception {
      try (var connection = evidenceConnection(); var statement = connection.prepareStatement(
          "DELETE FROM task_time_execution_frame WHERE operation_id=? AND stage_id=? AND unit_id=? AND state_seq=? AND frame_digest=?")) {
        bind(statement);
        assertEquals(1, statement.executeUpdate());
      }
    }

    void restore() throws Exception {
      try (var connection = evidenceConnection(); var statement = connection.prepareStatement(
          "INSERT INTO task_time_execution_frame (operation_id,stage_id,unit_id,state_seq,frame_digest,commit_branch_id,"
              + "trigger_id,payload,progress_delivery_id) VALUES (?,?,?,?,?,?,?,?,?)")) {
        bind(statement);
        statement.setString(6, branch);
        statement.setString(7, trigger);
        statement.setString(8, payload);
        statement.setString(9, progress);
        assertEquals(1, statement.executeUpdate());
      }
    }
  }
}
