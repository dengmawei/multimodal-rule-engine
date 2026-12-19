package io.gewu.platform.verification;

import static io.gewu.platform.verification.GraphPlanningApplicationsIT.*;
import static io.gewu.platform.verification.PreviewApplicationsIT.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.ExecutionTimeCodec;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 用正式 HTTP、Chrome、Nginx 和持久化连接器验收同一个有限事件时间运行。 */
class PeriodApplicationsIT {
  private final boolean continuous = Boolean.getBoolean("t07.continuous");
  private final boolean continuousStop = Boolean.getBoolean("t07.continuous-stop");
  private final boolean continuousWatermarkJump = Boolean.getBoolean("t07.continuous-watermark-jump");
  private final boolean retiredCaptureReplay = Boolean.getBoolean("t07.retired-capture-replay");
  private final boolean kafkaSource = Boolean.getBoolean("wp17.kafka-chain");
  private final boolean holdKafkaWorkerReply = Boolean.getBoolean("wp17.kafka-hold-worker-reply");
  private final boolean kafkaSustained = Boolean.getBoolean("wp17.kafka-sustained");
  private final boolean kafkaAutoCompact = Boolean.getBoolean("wp17.kafka-auto-compact");
  private final boolean kafkaAutoReleaseCaptures = Boolean.getBoolean("wp17.kafka-auto-release-captures");
  private final int kafkaOfferedRate = Integer.getInteger("wp17.kafka-offered-rate", 0);
  private final boolean kafkaCapacityWindow = Boolean.getBoolean("wp17.kafka-capacity-window");
  private LegacyWindowBaseline baseline;
  private final boolean kafkaCalibration = Boolean.getBoolean("wp17.kafka-calibration");
  private final boolean kafkaExpandedKeys = Boolean.getBoolean("wp17.kafka-expanded-keys");
  private final boolean kafkaDataBatch = Boolean.getBoolean("wp17.kafka-data-batch");
  private final int expandedKeyCount = Integer.getInteger("wp17.kafka-expanded-key-count",
      PeriodKafkaSustainedVerifier.EXPANDED_KEYS);
  private final boolean kafkaBackup = Boolean.getBoolean("wp17.kafka-backup-continuation");
  private final boolean noTargetLookup = Boolean.getBoolean("t05.time-delivery-no-lookup");
  private final boolean externalDelivery = Boolean.getBoolean("t05.time-delivery") || noTargetLookup
      || continuousStop || retiredCaptureReplay || kafkaSource;
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final AppendEventJsonCodec EVENTS = new AppendEventJsonCodec();
  private static final String TIME = "point-event-time-ms-v1";
  private static final String PROFILE = "period-controlled-v1";
  private static final long ORIGIN = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private final boolean timeRecovery = Boolean.getBoolean("t05.time-recovery");
  private final boolean eofOnly = Boolean.getBoolean("t05.eof-only");
  private final boolean observeTime = Boolean.getBoolean("t06.browser");
  private final boolean captureQuota = Boolean.getBoolean("t06.capture-quota");
  private TimeObservationBrowser timeBrowser;
  private String observedOperation;
  private DebugApplicationProbe debugProbe;
  private boolean stageReplicaOnly;
  private boolean gridGroupMigration;
  private boolean crashDuringDeviceCut;
  private boolean migrateIndustrialState;

  private void configureDebugTemplate(B1InstallationScenario business, Properties workbench) throws Exception {
    if (!Boolean.getBoolean("wp15.templates")) return;
    DebugApplicationProbe.migrate();
    business.enableDebug();
    debugProbe = new DebugApplicationProbe();
    debugProbe.accounts(business);
    debugProbe.configureWorkbench(workbench);
    workbench.setProperty("gewu.graph-workbench.planning-budget-millis", "75000");
  }

  @Test @Timeout(600)
  void resumesOriginalStoppingRunAfterControlRestart() throws Exception {
    String path = System.getProperty("t05.stopping-test-proof");
    org.junit.jupiter.api.Assumptions.assumeTrue(path != null, "显式提供真实隔离测试运行的停机证据");
    var proof = JSON.readTree(Files.readString(Path.of(path)));
    assertTrue(proof.required("stopRequestDropped").asBoolean());
    String scope = proof.required("runScope").asText();
    String operation = proof.required("operationId").asText();
    String fingerprint = proof.required("runSpec").asText();
    String suffix;
    String requestId;
    String space;
    try (var connection = evidenceConnection(); var query = connection.prepareStatement(
        "SELECT org_id,request_id,space_id FROM task_run_start WHERE operation_id=? AND run_scope=? AND phase='STOPPING'")) {
      connection.setReadOnly(true);
      query.setString(1, operation);
      query.setString(2, scope);
      try (var row = query.executeQuery()) {
        assertTrue(row.next());
        String org = row.getString(1);
        assertTrue(org.matches("b1-[0-9a-f-]{36}"), "只接续夹具创建的隔离空间");
        suffix = org.substring(3);
        requestId = row.getString(2);
        space = row.getString(3);
      }
    }
    Path root = Files.createTempDirectory("gewu-stop-recheck-");
    Path evidence = Files.createDirectories(SourcePolicy.root().resolve("evidence/wp09/t05/stop-recheck-" + UUID.randomUUID()));
    var facts = new LinkedHashMap<String, Object>(Map.of("scope", scope, "runId", proof.required("runId").asText(),
        "operationId", operation, "runSpecFingerprint", fingerprint));
    var processes = new ArrayList<Process>();
    int workerPort = port();
    String workerOrigin = "http://127.0.0.1:" + workerPort;
    try (var replies = new PeriodWorkerReplyFixture(workerOrigin)) {
      byte[] endpoint = Files.readAllBytes(SourcePolicy.root().resolve("package-service/target/point-temperature-endpoints.zip"));
      var business = new B1InstallationScenario(root, evidence, suffix, endpoint);
      assertEquals(space, business.space());
      business.trustReplacement(evidence, Files.readAllBytes(Path.of(required("t04.package"))));
      business.enableRunControl();
      String user = business.userToken();
      String controlAccount = business.addAccount("control-runtime", true, "DELEGATE,RUN_CONTROL");
      String workerAccount = business.addAccount("sample-worker", true, "RUN_MATERIAL_READ");
      String workerToken = UUID.randomUUID().toString();
      String packageOrigin = startApp("package-service", root, evidence, packageSettings(root, business), processes);
      Path profile = executionProfile(root, business.digest(), "sample-out");
      var control = controlSettings(root, packageOrigin, "http://127.0.0.1:1", replies.origin(), UUID.randomUUID().toString(),
          controlAccount, workerToken, profile, null);
      control.setProperty("server.port", Integer.toString(port()));
      String controlOrigin = startApp("control-service", root, evidence, control, processes);
      String base = controlOrigin + "/api/control/spaces/" + space + "/sample-starts/" + requestId;
      String input = base + "/time-input";
      String execution = input + "/execution";
      var authority = call("GET", base + "/unit-authority", user, null, 200);
      long stopRevision = authority.at("/gate/revision").asLong();
      var stopRequest = Map.of("expectedGateRevision", stopRevision - 1, "runSpecFingerprint", fingerprint);
      // 旧失效证明已持久化。新控制进程必须在替代 Worker 未启动时也能结算同一停止请求。
      var stopped = call("POST", execution + "/stop", user, stopRequest, 200);
      assertEquals("STOPPED", stopped.required("phase").asText());
      assertEquals("TIME_WORKER_RELEASE_UNPROVEN", stopped.required("reason").asText());
      assertEquals(stopped, call("POST", execution + "/stop", user, stopRequest, 200));
      assertEquals(proof.required("atWatermark"), results(execution, user, scope));
      facts.put("stoppedWithDurableProof", stopped);

      var worker = workerSettings(root, packageOrigin, workerAccount, workerToken,
          Files.createDirectory(root.resolve("checkpoint-worker")), profile);
      worker.setProperty("server.port", Integer.toString(workerPort));
      assertEquals(workerOrigin, startApp("worker-service", root, evidence, worker, processes));
      String recoveryId = "resume-after-durable-worker-retirement";
      assertEquals("FENCED", call("POST", execution + "/recoveries", user,
          Map.of("recoveryId", recoveryId, "expectedGateRevision", stopRevision, "resumeRunSpecFingerprint", fingerprint),
          200).required("state").asText());
      var resumed = call("POST", execution + "/recoveries/" + recoveryId + "/advance", user, null, 200);
      assertEquals("ACTIVE", resumed.required("state").asText());
      assertEquals(scope, resumed.required("runScope").asText());
      expectCode(call("POST", execution + "/stop", user, stopRequest, 409), "TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
      facts.put("resumedOriginalScope", resumed);
      String lane = call("GET", input, user, null, 200).at("/lanes/0/laneId").asText();
      String records = input + "/records";
      put(records, user, lane, 10, "e9", "D1", 30_000, 100, "GOOD");
      put(records, user, lane, 11, "e10", "D1", 70_000, 44, "GOOD");
      put(records, user, lane, 12, "e11", "D2", 80_000, 18, "GOOD");
      put(records, user, lane, 13, "outside-h", "D1", 90_000, 900, "GOOD");
      drain(execution, user, scope, false);
      call("POST", records, user, envelope(lane, 14, "INPUT_END", "end", null, null), 200);
      drain(execution, user, scope, false);
      var completed = results(execution, user, scope);
      verifyResults(completed, true);
      facts.put("afterH90", completed);
      replies.dropNext("preparations/close");
      expectCode(call("POST", execution + "/finish", user, null, 503), "WORKER_PREPARATION_RESULT_UNKNOWN");
      var close = replies.dropped();
      assertNotNull(close);
      assertEquals("CLOSED", close.required("state").asText());
      var originalWorker = processes.get(processes.size() - 1);
      originalWorker.destroyForcibly();
      assertTrue(originalWorker.waitFor(10, TimeUnit.SECONDS));
      var replacement = workerSettings(root, packageOrigin, workerAccount, workerToken,
          Files.createDirectory(root.resolve("checkpoint-successor")), profile);
      replacement.setProperty("server.port", Integer.toString(workerPort));
      assertEquals(workerOrigin, startApp("worker-service", root, evidence, replacement, processes));
      var held = call("POST", execution + "/finish", user, null, 200);
      assertEquals("FINISHED_HELD", held.required("phase").asText());
      assertEquals(completed, results(execution, user, scope));
      facts.put("terminalReleaseUnproven", held);
      checkRelease(facts, space, true);
      System.out.println("TIME_STOP_RECHECK_PASS scope=" + scope + " operation=" + operation);
    } finally {
      for (int i = processes.size() - 1; i >= 0; i--) stop(processes.get(i));
      Files.writeString(evidence.resolve("facts.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(facts));
      scrubPrivateSettings(root);
    }
  }

  @Test @Timeout(900)
  void readsCompletedTestRunThroughRealBrowserWithoutReexecuting() throws Exception {
    String proof = System.getProperty("t06.completed-test-proof");
    org.junit.jupiter.api.Assumptions.assumeTrue(proof != null, "显式提供已结束的测试运行证据");
    var fixture = JSON.readTree(Files.readString(Path.of(proof)));
    assertTrue(fixture.required("complete").asBoolean());
    boolean restoredKafka = Boolean.getBoolean("wp17.restored-result-proof");
    if (restoredKafka) assertTrue(fixture.hasNonNull("kafkaAcknowledgedOffset"));
    boolean deliveryProof = fixture.hasNonNull("externalDelivery");
    boolean retained = deliveryProof && fixture.hasNonNull("retainedRun");
    boolean fresh = Boolean.getBoolean("t06.fresh-run-from-proof");
    boolean quotaProof = fresh && fixture.path("quotaRejected").asBoolean();
    assertFalse(fresh && deliveryProof, "新启动及收尾验收复用此前确认的平台捕获计划");
    String operation = fixture.required("operationId").asText();
    String suffix;
    String request;
    String otherOperation = null;
    try (var connection = evidenceConnection();
        var query = connection.prepareStatement("SELECT org_id,request_id FROM task_run_start "
            + "WHERE operation_id=? AND space_id=? AND run_id=? AND phase=?")) {
      connection.setReadOnly(true);
      query.setString(1, operation);
      query.setString(2, fixture.required("space").asText());
      query.setString(3, fixture.required("runId").asText());
      query.setString(4, retained || quotaProof ? "PREPARED" : "COMPLETED");
      try (var result = query.executeQuery()) {
        assertTrue(result.next(), "未找到既有真实测试运行");
        String org = result.getString(1);
        assertTrue(org.matches("b1-[0-9a-f-]{36}"), "只允许已知隔离测试空间");
        suffix = org.substring(3);
        request = result.getString(2);
      }
    }
    if (!deliveryProof && !fresh && !restoredKafka) {
      try (var connection = evidenceConnection();
          var query = connection.prepareStatement("SELECT operation_id FROM task_run_start "
              + "WHERE run_scope=? AND space_id=? AND phase='COMPLETED' LIMIT 1")) {
        connection.setReadOnly(true);
        query.setString(1, fixture.at("/publicationBoundaries/0/scope").asText());
        query.setString(2, fixture.required("space").asText());
        try (var result = query.executeQuery()) {
          assertTrue(result.next(), "迟到控制响应验收需要相同空间第二个已结束测试运行");
          otherOperation = result.getString(1);
          assertNotEquals(operation, otherOperation);
        }
      }
    }

    Path root = Files.createTempDirectory("gewu-period-observe-existing-");
    String evidencePrefix = restoredKafka ? "evidence/wp17/restore-readback-" : "evidence/wp09/t06/browser-recheck-";
    Path evidence = Files.createDirectories(SourcePolicy.root().resolve(evidencePrefix + UUID.randomUUID()));
    var processes = new ArrayList<Process>();
    try {
      byte[] endpoint = Files.readAllBytes(SourcePolicy.root().resolve("package-service/target/point-temperature-endpoints.zip"));
      var business = new B1InstallationScenario(root, Files.createDirectory(evidence.resolve("scope")), suffix, endpoint);
      assertEquals(fixture.required("space").asText(), business.space());
      var period = fresh ? business.trustReplacement(Files.createDirectory(evidence.resolve("period")),
          Files.readAllBytes(Path.of(required("t04.package")))) : null;
      if (fresh) assertEquals(fixture.required("periodDigest").asText(), period.digest());
      business.enableRunControl();
      business.enableRunObservation();
      String observer = business.addAccount("time-observer", false, "READ,RUN_VIEW");
      String delegate = business.addAccount("control-runtime", true, "DELEGATE,RUN_CONTROL");
      String workerAccount = fresh ? business.addAccount("proof-worker", true, "RUN_MATERIAL_READ") : null;
      var peer = business.isolatePeer(Files.createDirectory(evidence.resolve("peer")), UUID.randomUUID().toString(),
          List.of(business.serviceActor(), "control-runtime"));
      peer.enableRunObservation();
      var packages = fresh ? packageSettings(root, business) : base(0);
      if (!fresh) {
        business.configure(packages);
        packages.setProperty("gewu.run-references.enabled", "true");
      }
      String packageOrigin = startApp("package-service", root, evidence, packages, processes);
      String bridge = UUID.randomUUID().toString();
      var workbench = fresh ? workbenchSettings(root, business, period, bridge, "sample-out", null) : base(0);
      workbench.putAll(properties("gewu.t02.proxy-enabled", "true", "gewu.t05.proxy-enabled", "true", "gewu.t02.proxy-file",
          save(root.resolve("proxy.properties"), properties("package-service-url", packageOrigin, "service-bearer", business.serviceToken())).toString()));
      String workbenchOrigin = startApp("workbench-service", root, evidence, workbench, processes);
      Path profile = executionProfile(root, business.digest(), "sample-out");
      Path workerWorkspace = Files.createDirectory(root.resolve("worker-material"));
      String workerToken = UUID.randomUUID().toString();
      String workerOrigin = "http://127.0.0.1:1";
      if (fresh) {
        workerOrigin = startApp("worker-service", root, evidence,
            workerSettings(root, packageOrigin, workerAccount, workerToken, workerWorkspace, profile), processes);
      }
      var control = controlSettings(root, packageOrigin, workbenchOrigin, workerOrigin, bridge, delegate, workerToken, profile, null);
      String controlOrigin = startApp("control-service", root, evidence, control, processes);
      try (var browser = new TimeObservationBrowser(http, root, evidence, workbenchOrigin, packageOrigin, controlOrigin,
          business, peer, observer)) {
        if (fresh) {
          // 已保存图和安装证据固定。本场景创建全新运行，完整验证启动及自然收尾回执。
          timeBrowser = browser;
          var facts = new LinkedHashMap<String, Object>();
          execute(controlOrigin, business, business.userToken(), observer, fixture.required("graphId").asText(),
              fixture.required("planFingerprint").asText(), facts, false, workerWorkspace, null, null, null, null);
          assertNotEquals(fixture.required("runScope").asText(), facts.get("runScope"));
          checkRelease(facts, business.space(), false);
          Files.writeString(evidence.resolve("fresh-operation.json"), JSON.writeValueAsString(facts));
          System.out.println("TIME_OBSERVATION_FRESH_CONTROL_PASS operation=" + facts.get("operationId"));
        } else if (restoredKafka) {
          // 只在恢复实例读取原作用域和效果。未启动 Worker，也未接入原 Kafka 消费组或目标派发。
          String read = controlOrigin + "/api/control/spaces/" + business.space() + "/sample-starts/"
              + request + "/time-input/execution";
          var restoredResult = results(read, business.userToken(), fixture.required("runScope").asText());
          assertEquals(fixture.required("afterH90"), restoredResult);
          var effectId = restoredResult.required("effects").get(0).required("effectId").asText();
          var receipt = call("GET", read + "/delivery/" + effectId, business.userToken(), null, 200);
          assertEquals("ACKNOWLEDGED", receipt.required("state").asText());
          browser.witness("completed", Map.of("operation", operation));
          browser.witness("delivery-ack", Map.of("operation", operation, "effectId", effectId,
              "frameDigest", receipt.required("frameDigest").asText(), "receiptId", receipt.required("receiptId").asText()));
          Files.writeString(evidence.resolve("restored-results.json"), JSON.writeValueAsString(restoredResult));
          Files.writeString(evidence.resolve("restored-target-confirmation.json"), JSON.writeValueAsString(receipt));
        } else if (deliveryProof) {
          // 只查目标效果历史。原派发进程无需启动，也不补写确认。
          var effect = fixture.at(retained ? "/externalDelivery/lostTargetResponse" : "/externalDelivery/acknowledged/0");
          var parameters = new LinkedHashMap<String, Object>();
          parameters.put("operation", operation);
          parameters.put("effectId", effect.required("effectId").asText());
          parameters.put("frameDigest", effect.required("frameDigest").asText());
          if (!retained) parameters.put("receiptId", effect.required("receiptId").asText());
          browser.witness(retained ? "delivery-unknown" : "delivery-ack", parameters);
        } else {
          browser.witness("late-control", Map.of("operation", operation, "requestId", request, "otherOperation", otherOperation));
          browser.witness("delayed-delivery", Map.of("operation", operation));
          browser.witness("completed", Map.of("operation", operation));
          browser.witness("access", Map.of("operation", operation, "requestId", request));
        }
      }
      System.out.println("TIME_OBSERVATION_BROWSER_RECHECK_PASS operation=" + operation + " scope=" + fixture.required("runScope").asText());
    } finally {
      for (int i = processes.size() - 1; i >= 0; i--) stop(processes.get(i));
      scrubPrivateSettings(root);
    }
  }

  @Test @Timeout(900)
  void installedPeriodPackageCompletesFourResultsAndReleasesTheSameRun() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeFalse(continuous, "持续运行使用独立长序列用例");
    installedPeriodApplications();
  }

  @Test @Timeout(900)
  void installedPeriodConsumesKafkaAndDeliversTheFourExpectedEffects() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(kafkaSource, "需要隔离 Kafka 及正式服务制品");
    installedPeriodApplications();
  }

  @Test @Timeout(900)
  void continuousKafkaRetainsTheDurablePrefixAtQuotaAndResumesAfterCompaction() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(kafkaSustained, "需要隔离 Kafka、持续时间算子和正式服务制品");
    assertTrue(kafkaSource && continuousPlan() && !kafkaBackup && !kafkaCalibration && kafkaOfferedRate == 0);
    installedPeriodApplications();
  }

  @Test @Timeout(900)
  void continuousKafkaAutomaticallyReclaimsProtectedSegmentsWithoutOvertakingAnUnknownDelivery() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(kafkaAutoCompact, "需要隔离 Kafka 和显式启用自动回收");
    assertTrue(kafkaSource && kafkaSustained && continuousPlan() && !kafkaBackup && !kafkaCalibration);
    installedPeriodApplications();
  }

  @Test @Timeout(900)
  void continuousKafkaReleasesConfirmedCapturesWithoutDiscardingAnUnknownDelivery() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(kafkaAutoReleaseCaptures, "需要隔离 Kafka 和显式启用输出回收");
    assertTrue(kafkaSource && kafkaSustained && kafkaAutoCompact && continuousPlan() && !kafkaBackup && !kafkaCalibration);
    installedPeriodApplications();
  }

  @Test @Timeout(900)
  void kafkaDataBatchResumesAfterTheFirstRealWorkerReplyIsLost() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(kafkaDataBatch, "需要启用真实 Worker DATA 批量接口");
    assertTrue(kafkaSource && kafkaSustained && kafkaExpandedKeys && continuousPlan() && !kafkaBackup && !kafkaCalibration);
    installedPeriodApplications();
  }

  @Test @Timeout(900)
  void continuousKafkaUsesTheFrozenKeyBudgetAndSettlesMoreThan128Devices() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(kafkaExpandedKeys, "需要明确启用本机扩展键验证");
    assertTrue(kafkaSource && kafkaSustained && continuousPlan() && !kafkaBackup && !kafkaCalibration);
    installedPeriodApplications();
  }

  @Test @Timeout(900)
  void tenThousandKafkaDevicesExposePerRunAdmissionAndSettlementLimits() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(kafkaOfferedRate != 0, "需要明确指定本机持续压力负载");
    assertTrue(kafkaSource && kafkaSustained && continuousPlan() && !kafkaBackup && !kafkaCalibration);
    assertTrue(kafkaOfferedRate == 5_000 || kafkaOfferedRate == 10_000);
    installedPeriodApplications();
  }

  @Test @Timeout(240)
  void tenThousandKafkaDevicesMeasureSettlementThroughTheFirstClosedWindow() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(kafkaCapacityWindow, "需要明确启用隔离环境容量测量");
    assertTrue(kafkaSource && kafkaSustained && kafkaAutoCompact && kafkaAutoReleaseCaptures
        && continuousPlan() && !kafkaBackup && !kafkaCalibration);
    assertTrue(kafkaOfferedRate == 5_000 || kafkaOfferedRate == 10_000);
    installedPeriodApplications();
  }

  /** 仅定向运行。小样本和万键使用同一条安装、接管和交付路径，独立保存超时或启动失败。 */
  @Test @Timeout(600)
  void measureLegacyWindow() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("legacy.window.record") != null);
    assertTrue(kafkaCapacityWindow && kafkaSource && kafkaSustained && kafkaAutoCompact
        && kafkaAutoReleaseCaptures && kafkaDataBatch && continuousPlan() && !kafkaBackup && !kafkaCalibration);
    assertTrue(kafkaOfferedRate == 5_000 || kafkaOfferedRate == 10_000);
    baseline = new LegacyWindowBaseline(Path.of(required("legacy.window.record")),
        Integer.parseInt(required("legacy.window.devices")), kafkaOfferedRate);
    try {
      installedPeriodApplications();
      baseline.complete();
    } catch (Exception | AssertionError failure) {
      try {
        baseline.failed(failure);
      } catch (java.io.IOException writeFailure) {
        failure.addSuppressed(writeFailure);
      }
      throw failure;
    } finally {
      baseline = null;
    }
  }

  @Test @Timeout(180)
  void rereadsCompletedKafkaOperationAfterTheObservationDeadline() throws Exception {
    var configured = System.getProperty("wp17.terminal-proof");
    org.junit.jupiter.api.Assumptions.assumeTrue(configured != null, "需要已关门的本机容量测试原运行");
    var proofFile = Path.of(configured).toRealPath();
    assertTrue(proofFile.startsWith(SourcePolicy.root().resolve("evidence/wp17").toRealPath()));
    var proof = JSON.readTree(Files.readString(proofFile));
    assertEquals("STOPPING", proof.at("/calibration/phase").asText());
    assertEquals(256, proof.at("/calibration/settled").asInt());
    var prior = JSON.readTree(Files.readString(proofFile.resolveSibling("target-oracle-readback.json")));
    assertEquals(proof.required("operationId"), prior.required("operationId"));
    assertEquals(proof.required("runScope"), prior.required("runScope"));
    assertEquals(127, prior.required("outputKeysWithExpectedCountAndMean").asInt());
    assertEquals("CLOSED", prior.at("/gate/0").asText());
    assertEquals("CLOSED", prior.at("/workerPreparation/0").asText());
    assertEquals("CLOSED\t2", prior.at("/runPackageReferences/0").asText());
    var database = new Properties();
    try (var reader = Files.newBufferedReader(Path.of(required("t02.connections")))) {
      database.load(reader);
    }
    assertTrue(database.getProperty("jdbc.url").startsWith("jdbc:mysql://127.0.0.1:"));

    Path root = Files.createTempDirectory("gewu-kafka-terminal-");
    Path evidence = Files.createTempDirectory(proofFile.getParent(), "terminal-restart-");
    String requestId;
    List<String> transitionTimes;
    try (var connection = evidenceConnection()) {
      connection.setReadOnly(true);
      var requests = column(connection, "SELECT request_id FROM task_run_start WHERE operation_id=? AND run_scope=? AND space_id=?",
          proof.required("operationId").asText(), proof.required("runScope").asText(), proof.required("space").asText());
      assertEquals(1, requests.size());
      requestId = requests.get(0);
      transitionTimes = column(connection, "SELECT created_at FROM task_run_start_audit WHERE operation_id=?"
          + " AND event_type IN ('TIME_EXECUTION_DRAIN_SETTLED','TIME_EXECUTION_COMPLETED') ORDER BY created_at",
          proof.required("operationId").asText());
      assertEquals(2, transitionTimes.size());
    }
    byte[] endpointBytes = Files.readAllBytes(SourcePolicy.root().resolve("package-service/target/point-temperature-endpoints.zip"));
    var business = new B1InstallationScenario(root, evidence, originalTestOrganization(proof), endpointBytes);
    business.enableRunControl();
    String controlAccount = business.addAccount("control-runtime", true, "DELEGATE,RUN_CONTROL");
    assertEquals(proof.required("space").asText(), business.space());

    var owned = new ArrayList<Process>();
    try {
      var packages = base(0);
      business.configure(packages);
      packages.setProperty("gewu.run-references.enabled", "true");
      String packageOrigin = startApp("package-service", root, evidence, packages, owned);
      var settings = controlSettings(root, packageOrigin, packageOrigin, "http://127.0.0.1:1",
          UUID.randomUUID().toString(), controlAccount, "", executionProfile(root, business.digest(), "sample-receipt-out"), null);
      // 已关闭 Worker 和引用。仅启动控制服务和真实鉴权，不启用 Kafka、Worker 和输出派发。
      settings.setProperty("gewu.run-start.worker-enabled", "false");
      String origin = startApp("control-service", root, evidence, settings, owned);
      String base = origin + "/api/control/spaces/" + business.space() + "/sample-starts/" + requestId;
      var before = call("GET", base, business.userToken(), null, 200);
      assertEquals(proof.required("operationId"), before.required("operationId"));
      assertEquals("COMPLETED", before.required("phase").asText());
      var completed = call("POST", base + "/time-input/execution/finish", business.userToken(), null, 200);
      assertEquals(proof.required("runId"), completed.required("runId"));
      assertEquals(proof.required("runScope"), completed.required("runScope"));
      assertEquals("COMPLETED", completed.required("phase").asText());
      var repeated = call("POST", base + "/time-input/execution/finish", business.userToken(), null, 200);
      assertEquals(completed, repeated);
      Files.writeString(evidence.resolve("facts.json"), JSON.writerWithDefaultPrettyPrinter()
          .writeValueAsString(Map.of("operationId", before.required("operationId"), "before", before,
              "finishCommand", completed, "retryReturnedSameResult", true, "durableTransitionTimes", transitionTimes)));
    } finally {
      for (int index = owned.size() - 1; index >= 0; index--) stop(owned.get(index));
      scrubPrivateSettings(root);
    }
  }

  @Test @Timeout(3600)
  void continuousPeriodPackageKeepsOneRunAcrossSourceSegments() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(continuous, "显式启用门 B 的实库持续运行用例");
    installedPeriodApplications();
  }

  private static final String STAGE_TIME = "stage-exchange-event-time-ms-v1";
  private static final List<String> ALARM_PACKAGES = List.of("temperature-source", "temperature-quality-gate",
      "temperature-unit-convert", "temperature-relation", "latest-temperature-association",
      "temperature-condition", "temperature-alarm-lifecycle", "temperature-alarm-capture");
  private static final List<String> ALARM_CONFIGS = List.of("{}", "{}", "{}", "{\"relationId\":\"rel-a\"}",
      "{\"relationId\":\"rel-a\",\"maxAgeSeconds\":150}", "{\"thresholdCelsius\":85}",
      "{\"sustainedSeconds\":60}", "{}");

  @Test @Timeout(900)
  void installedStageExchangeTemperatureAlarm() throws Exception {
    installedStageExchangeTemperatureAlarm(false, false);
  }

  @Test @Timeout(1500)
  void activeTemperatureAlarmCanMoveWithoutChangingItsEpisode() throws Exception {
    migrateIndustrialState = true;
    installedStageExchangeTemperatureAlarm(false, false);
  }

  @Test @Timeout(900)
  void stageExchangeQuotaHoldsProducerFrameBelowRecoveryConfirmation() throws Exception {
    installedStageExchangeTemperatureAlarm(true, false);
  }

  @Test @Timeout(1500)
  void groupTemperatureAlarmSettlesDeadlineAndExpiryInRealStages() throws Exception {
    installedStageExchangeTemperatureAlarm(false, true);
  }

  private void installedStageExchangeTemperatureAlarm(boolean quotaOnly, boolean timingBoundaries) throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("wp10.alarm"));
    String resumePath = System.getProperty("wp10.prior-facts");
    JsonNode prior = resumePath == null ? null : JSON.readTree(Files.readString(Path.of(resumePath)));
    assertFalse(quotaOnly && Boolean.getBoolean("wp10.resume-start"), "故障额度只能用于全新隔离运行");
    String runEvidenceId = UUID.randomUUID().toString();
    String suffix = prior == null ? runEvidenceId : alarmFixtureOrganization(prior);
    Path root = Files.createTempDirectory("gewu-group-alarm-");
    String prefix = migrateIndustrialState ? "evidence/wp16/alarm-state-" : "evidence/wp10/chain-";
    Path evidence = Files.createDirectories(SourcePolicy.root().resolve(prefix + runEvidenceId));
    Path packages = Path.of(required("wp10.operator-dir"));
    byte[] sourceZip = Files.readAllBytes(packages.resolve("gewu-" + ALARM_PACKAGES.get(0) + ".zip"));
    var business = new B1InstallationScenario(root, Files.createDirectory(evidence.resolve(ALARM_PACKAGES.get(0))),
        suffix, sourceZip);
    if (prior != null) assertEquals(prior.required("space").asText(), business.space());
    var fixtures = new ArrayList<B1InstallationScenario>();
    fixtures.add(business);
    for (var name : ALARM_PACKAGES.subList(1, ALARM_PACKAGES.size())) {
      var existing = new HashSet<String>();
      fixtures.forEach(item -> existing.add(item.digest()));
      fixtures.add(business.trustReplacement(Files.createDirectory(evidence.resolve(name)),
          Files.readAllBytes(packages.resolve("gewu-" + name + ".zip")), existing));
    }
    business.enableRunControl();
    business.enableRunObservation();
    String controlAccount = business.addAccount("control-runtime", true, "DELEGATE,RUN_CONTROL");
    String workerAccount = business.addAccount("sample-worker", true, "RUN_MATERIAL_READ");
    String bridgeToken = UUID.randomUUID().toString();
    String workerToken = UUID.randomUUID().toString();
    var packageConfig = packageSettings(root, business);
    var workbenchConfig = workbenchSettings(root, business, business, bridgeToken, "sample-out", null);
    configureAlarmPlanner(workbenchConfig, business, fixtures);
    configureDebugTemplate(business, workbenchConfig);
    int managementPort = port();
    int pluginPort = port();
    var browser = new Browser(managementPort, pluginPort, "http://localhost:" + managementPort,
        "http://127.0.0.1:" + pluginPort, sourceZip, Files.createDirectory(root.resolve("nginx")), required("t09.nginx"));
    configurePreview(root, browser, business, packageConfig, workbenchConfig);
    requirePreparedContinuousSchema(evidence);
    prepareStageExchangeSchema();

    var processes = new ArrayList<Process>();
    var facts = new LinkedHashMap<String, Object>();
    facts.put("space", business.space());
    Process proxyProcess = null;
    try {
      String packageOrigin = startApp("package-service", root, evidence, packageConfig, processes);
      Path proxy = save(root.resolve("proxy.properties"), properties("package-service-url", packageOrigin,
          "service-bearer", business.serviceToken()));
      workbenchConfig.setProperty("gewu.t02.proxy-file", proxy.toString());
      String workbenchOrigin = startApp("workbench-service", root, evidence, workbenchConfig, processes);
      for (int index = 0; index < fixtures.size(); index++) {
        var installed = new LinkedHashMap<String, Object>();
        var fixture = fixtures.get(index);
        if (prior == null) {
          fixture.install(http, workbenchOrigin, installed);
          fixture.verifyPersistentFacts(installed);
        } else {
          var proof = prior.required(ALARM_PACKAGES.get(index));
          assertEquals(fixture.digest(), proof.required("digest").asText());
          assertEquals(business.space(), proof.required("space").asText());
          assertTrue(proof.required("singleAttemptAndAtomicAuditEvidence").asBoolean());
          var catalog = call("GET", packageOrigin + "/api/t05/spaces/" + business.space() + "/catalog/" + fixture.digest(),
              business.userToken(), null, 200);
          assertEquals("AVAILABLE", catalog.required("packageState").asText());
          proof.properties().forEach(property -> installed.put(property.getKey(), property.getValue()));
        }
        facts.put(ALARM_PACKAGES.get(index), installed);
      }
      proxyProcess = new CatalogLifecycleNginxIT().startNginx(browser.nginxBinary(), browser.nginxPrefix(),
          browser.managementPort(), browser.pluginPort(), URI.create(workbenchOrigin).getPort(),
          URI.create(packageOrigin).getPort(), browser.pluginOrigin());
      awaitHttp(http, browser.managementOrigin(), proxyProcess);
      verifyAlarmPackagePage(browser, fixtures.get(6), facts);

      String user = business.userToken();
      String graphRoot = graphPath(workbenchOrigin, business);
      String graph;
      if (prior != null && prior.hasNonNull("graphId")) {
        graph = prior.required("graphId").asText();
        facts.put("previousInstallationEvidence", Path.of(resumePath).getParent().getFileName().toString());
      } else {
        var created = call("POST", graphRoot, user, Map.of("requestId", UUID.randomUUID().toString(),
            "title", "机组持续温度告警"), 201);
        graph = created.required("graphId").asText();
        var saved = saveGraph(graphRoot + "/" + graph, user, facts, alarmGraph(packageOrigin, fixtures));
        assertEquals("COMMITTED", saved.required("phase").asText());
      }
      var graphUrl = graphRoot + "/" + graph;
      var graphView = Boolean.getBoolean("wp10.resume-start") && timingBoundaries
          ? readAlarmContinuationGraph(graphUrl, user, facts) : call("GET", graphUrl, user, null, 200);
      var analysis = graphView.required("analysis");
      assertEquals("VALID", analysis.required("status").asText(), analysis::toString);
      var plan = analysis.required("plan");
      assertTrue(plan.required("exchanges").toString().contains("KEY_BY"), plan::toString);
      if (prior != null && prior.hasNonNull("plan")) assertEquals(prior.required("plan"), plan);
      facts.put("graphId", graph);
      facts.put("plan", plan);

      Path profile = alarmExecutionProfile(root, fixtures);
      Path workerWorkspace = Files.createDirectory(root.resolve("worker-material"));
      var worker = workerSettings(root, packageOrigin, workerAccount, workerToken, workerWorkspace, profile);
      var workerPort = continuousPort();
      worker.setProperty("server.port", Integer.toString(workerPort));
      String workerOrigin = startApp("worker-service", root, evidence, worker, processes);
      var workerProcess = processes.get(processes.size() - 1);
      var control = controlSettings(root, packageOrigin, workbenchOrigin, workerOrigin, bridgeToken, controlAccount,
          workerToken, profile, null);
      if (migrateIndustrialState) {
        addIndustrialReplica(root, evidence, packageOrigin, workerAccount, workerToken, profile, control, processes, false);
      }
      if (quotaOnly) control.setProperty("gewu.time-execution.stage-exchange-lifetime-positions", "1");
      Path privateConfig = Path.of(control.getProperty("gewu.run-start.runtime-file"));
      var runtime = new Properties();
      try (var reader = Files.newBufferedReader(privateConfig)) {
        runtime.load(reader);
      }
      runtime.setProperty("sample.result-fields", "entityKey,eventTime,quality,recordKind,change,trace.trigger,"
          + "payload.groupId,payload.episodeId,payload.eventId,payload.transition,payload.effectiveTime,payload.triggeredAt");
      save(privateConfig, runtime);
      if (debugProbe != null) debugProbe.configureControl(control);
      String controlOrigin = startApp("control-service", root, evidence, control, processes);
      // 条件夹具的请求身份按场景持久化，常规运行才使用报告顶层的请求身份。
      String startRequest = !timingBoundaries && prior != null && Boolean.getBoolean("wp10.resume-start")
          ? prior.required("startRequestId").asText() : "alarm-" + UUID.randomUUID();
      String planFingerprint = plan.required("planFingerprint").asText();
      if (debugProbe != null) {
        debugProbe.verify(this,workbenchOrigin,business,graph,planFingerprint,"alarm",DebugIndustrialFixtures.alarm(),2);
        return;
      }
      if (timingBoundaries) {
        var fixture = JSON.readTree(Files.readString(SourcePolicy.root().resolve(
            "evidence/wp10/qa-prep-20261204/WP10温度与时序夹具.json")));
        var pairs = fixture.required("inputPairs");
        var outcomes = new LinkedHashMap<String, Object>();
        facts.put("timingBoundaries", outcomes);
        boolean conditions = Boolean.getBoolean("wp10.condition-boundaries");
        String selected = System.getProperty("wp10.condition-case");
        boolean changeSequence = "Q3e".equals(selected);
        var cases = conditions
            ? List.of("strict-threshold", "bad", "candidate-unknown")
            : List.of("false40", "false60", "expiry-replacement");
        if (selected != null) {
          assertTrue(conditions && (changeSequence || cases.contains(selected)), "只可选择已声明的告警条件夹具");
          cases = changeSequence ? List.of("Q3e-late", "Q3e-out-of-order") : List.of(selected);
        }
        for (String id : cases) {
          var example = fixture.required("cases").valueStream()
              .filter(item -> ("A10-S3-08-" + id).equals(item.required("id").asText())).findFirst().orElseThrow();
          for (String first : "expiry-replacement".equals(id) ? List.of("D1", "D2") : List.of("D1")) {
            var runFacts = new LinkedHashMap<String, Object>();
            String key = id + "-" + first;
            outcomes.put(key, runFacts);
            String request = "alarm-timing-" + UUID.randomUUID();
            if (selected != null && Boolean.getBoolean("wp10.resume-start")) {
              assertNotNull(prior, "续验需指定原条件夹具的证据");
              var original = prior.required("timingBoundaries").required(key);
              request = original.required("startRequestId").asText();
              var persisted = call("GET", controlOrigin + "/api/control/spaces/" + business.space() + "/sample-starts/"
                  + request, user, null, 200);
              assertEquals(original.required("runScope"), persisted.required("runScope"));
              assertEquals(original.required("operationId"), persisted.required("operationId"));
              runFacts.put("originalRunBeforeContinuation", persisted);
            }
            verifyAlarmRun(controlOrigin, business, graph, planFingerprint, request,
                runFacts, false, workerProcess, null, null, new AlarmBoundary(example, pairs, first));
          }
        }
      } else if (!quotaOnly && Boolean.getBoolean("wp10.observe-stopped")) {
        assertNotNull(prior, "只读告警复验需指定原停止记录和效果证据");
        String scope = prior.required("runScope").asText();
        String base = controlOrigin + "/api/control/spaces/" + business.space() + "/sample-starts/"
            + prior.required("startRequestId").asText();
        var stopped = call("GET", base, user, null, 200);
        assertEquals("STOPPED", stopped.required("phase").asText());
        assertEquals(scope, stopped.required("runScope").asText());
        assertEquals(prior.required("operationId"), stopped.required("operationId"));
        var captured = results(base + "/time-input/execution", user, scope);
        assertEquals(projectedResults(prior.required("results")), projectedResults(captured));
        facts.put("operationId", stopped.required("operationId").asText());
        facts.put("completion", stopped);
        facts.put("results", captured);
        var effects = captured.required("effects");
        assertEquals(2, effects.size());
        var rows = List.of(Map.of("effectId", effects.get(0).required("effectId").asText(),
                "text", List.of("G1", "机组温度告警", "触发")),
            Map.of("effectId", effects.get(1).required("effectId").asText(),
                "text", List.of("G1", "机组温度告警", "恢复")));
        witnessIndustrialTemplate(root, evidence, workbenchOrigin, packageOrigin, controlOrigin, business, facts, rows);
      } else if (!quotaOnly && Boolean.getBoolean("wp10.standard-watermarks")) {
        assertFalse(Boolean.getBoolean("wp10.resume-start"), "水位线等价用例使用两个新运行");
        var outcomes = new LinkedHashMap<String, Object>();
        facts.put("standardWatermarkCases", outcomes);
        String standardProofPath = System.getProperty("wp10.standard-resume-proof");
        JsonNode standardProof = standardProofPath == null ? null : JSON.readTree(Files.readString(Path.of(standardProofPath)));
        for (boolean split : List.of(true, false)) {
          var runFacts = new LinkedHashMap<String, Object>();
          String variant = split ? "split" : "combined";
          outcomes.put(variant, runFacts);
          if (standardProof == null) {
            verifyAlarmRun(controlOrigin, business, graph, planFingerprint, "alarm-standard-" + UUID.randomUUID(),
                runFacts, false, workerProcess, null, split, null);
          } else {
            var proof = standardProof.required(variant);
            var original = readStandardAlarmStart(controlOrigin, business, graph, proof, split, runFacts);
            if (!split) {
              if ("PREPARED".equals(original.required("phase").asText())) {
                resumeAdmittedStandardAlarm(controlOrigin, business, original, runFacts);
              } else {
                verifyAlarmRun(controlOrigin, business, graph, planFingerprint, proof.required("requestId").asText(),
                    runFacts, false, workerProcess, null, false, null);
              }
              assertEquals(original.required("runScope"), runFacts.get("runScope"));
              assertEquals(original.required("operationId").asText(), runFacts.get("operationId"));
            }
          }
        }
      } else {
        verifyAlarmRun(controlOrigin, business, graph, planFingerprint, startRequest, facts, quotaOnly,
            workerProcess, () -> {
              Path replacement = Files.createDirectory(root.resolve("replacement-worker-material"));
              var settings = workerSettings(root, packageOrigin, workerAccount, workerToken, replacement, profile);
              settings.setProperty("server.port", Integer.toString(workerPort));
              assertEquals(workerOrigin, startApp("worker-service", root, evidence, settings, processes));
            }, null, null);
      }
      facts.put("complete", true);
    } finally {
      Files.writeString(evidence.resolve("group-alarm-facts.json"), JSON.writeValueAsString(facts));
      CatalogLifecycleNginxIT.stopNginx(proxyProcess, browser.nginxBinary(), browser.nginxPrefix(), root);
      for (int index = processes.size() - 1; index >= 0; index--) stop(processes.get(index));
      scrubPrivateSettings(root);
      Files.deleteIfExists(root.resolve("trust.txt"));
      Files.deleteIfExists(root.resolve("runtime.properties"));
    }
  }

  private static String alarmFixtureOrganization(JsonNode proof) {
    return fixtureOrganization(proof, ALARM_PACKAGES.get(0));
  }

  private static String fixtureOrganization(JsonNode proof, String firstPackage) {
    String org = proof.required(firstPackage).required("org").asText();
    assertTrue(org.startsWith("b1-"), "原证据必须来自 B1 隔离组织");
    String suffix = org.substring(3);
    assertEquals(suffix, UUID.fromString(suffix).toString());
    return suffix;
  }

  @Test void installedMeterShiftCompletesViaBoundedStageExchange() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("wp12.meter"));
    installedCalendarApplication(false);
  }

  @Test void installedModeDurationCompletesViaBoundedStageExchange() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("wp13.mode"));
    installedCalendarApplication(true);
  }

  @Test @Timeout(1500)
  void meterCoverageKeepsItsUnknownGapAfterLocalMigration() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("wp12.meter"));
    migrateIndustrialState = true;
    installedCalendarApplication(false);
  }

  @Test @Timeout(1500)
  void runningEquipmentKeepsItsOpenIntervalAfterLocalMigration() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("wp13.mode"));
    migrateIndustrialState = true;
    installedCalendarApplication(true);
  }

  private void installedCalendarApplication(boolean mode) throws Exception {
    var names = mode ? List.of("equipment-status-source", "mode-classifier", "duration-ledger",
        "mode-duration-aggregate", "mode-capture")
        : List.of("meter-reading-source", "meter-quality", "counter-delta", "interval-aggregate", "shift-capture");
    String profileId = mode ? "mode-coverage-event-time-ms-v1" : "interval-coverage-event-time-ms-v1";
    String calendarId = mode ? "mode-calendar" : "shift-calendar";
    long start = mode ? 0 : 1767225000000L;
    long end = mode ? 60_000 : 1767254400000L;
    var common = Map.<String, Object>of("analysisStartMillis", start, "analysisEndMillis", end,
        "coverageDomain", mode ? "equipment-mode" : "meter-energy", "calendarId", calendarId);
    var delta = new LinkedHashMap<>(common);
    delta.put("modulus", 1000);
    delta.put("maxGapMillis", 1800000);
    var aggregate = new LinkedHashMap<>(common);
    aggregate.put("intervalUnit", "kWh");
    var classifier = new LinkedHashMap<>(common);
    classifier.put("validityMillis", 15_000);
    var canonicalRange = JSON.writeValueAsString(common);
    var configs = mode ? List.of("{\"deviceId\":\"E1\"}", JSON.writeValueAsString(classifier), canonicalRange,
        canonicalRange, "{}") : List.of("{\"meterId\":\"M1\"}", "{}", JSON.writeValueAsString(delta),
            JSON.writeValueAsString(aggregate), "{}");
    var planningAlternatives = new LinkedHashMap<String, String>();
    if (!mode && Boolean.getBoolean("wp12.planning-mismatches")) {
      var differentDomain = new LinkedHashMap<>(aggregate);
      differentDomain.put("coverageDomain", "different-meter-energy");
      planningAlternatives.put("coverageDomain", JSON.writeValueAsString(differentDomain));
      var shorterRange = new LinkedHashMap<>(aggregate);
      shorterRange.put("analysisEndMillis", end - 1_800_000);
      planningAlternatives.put("analysisEndMillis", JSON.writeValueAsString(shorterRange));
    }

    String application = mode ? "wp13" : "wp12";
    String priorFile = System.getProperty(application + ".catalog-proof");
    JsonNode prior = priorFile == null ? null : JSON.readTree(Files.readString(Path.of(priorFile)));
    String runEvidence = UUID.randomUUID().toString();
    String isolatedOrganization = prior == null ? runEvidence : fixtureOrganization(prior, names.get(0));
    Path root = Files.createTempDirectory("gewu-calendar-application-");
    String chain = migrateIndustrialState ? "evidence/wp16/" + (mode ? "mode-state-" : "meter-state-")
        : "evidence/" + application + "/full-app-";
    Path evidence = Files.createDirectories(SourcePolicy.root().resolve(chain + runEvidence));
    Path packages = Path.of(required(application + ".operator-dir"));
    var business = new B1InstallationScenario(root, Files.createDirectory(evidence.resolve(names.get(0))),
        isolatedOrganization, Files.readAllBytes(packages.resolve("gewu-" + names.get(0) + ".zip")));
    var fixtures = new ArrayList<B1InstallationScenario>();
    fixtures.add(business);
    for (String name : names.subList(1, names.size())) {
      var previous = new HashSet<String>();
      fixtures.forEach(item -> previous.add(item.digest()));
      fixtures.add(business.trustReplacement(Files.createDirectory(evidence.resolve(name)),
          Files.readAllBytes(packages.resolve("gewu-" + name + ".zip")), previous));
    }
    business.enableRunControl();
    business.enableRunObservation();
    String controlAccount = business.addAccount("control-runtime", true, "DELEGATE,RUN_CONTROL");
    String workerAccount = business.addAccount("sample-worker", true, "RUN_MATERIAL_READ");
    String bridge = UUID.randomUUID().toString();
    String workerToken = UUID.randomUUID().toString();
    var packageConfig = packageSettings(root, business);
    var workbenchConfig = workbenchSettings(root, business, business, bridge, "sample-out", null);
    var calendar = mode ? Map.<String, Object>of("zoneId", "Asia/Shanghai", "periods", List.of(
        Map.of("periodId", "one-minute", "startMillis", start, "endMillis", end)))
        : Map.<String, Object>of("zoneId", "Asia/Shanghai", "periods", List.of(
        Map.of("periodId", "first", "startMillis", 1767196800000L, "endMillis", 1767225600000L),
        Map.of("periodId", "second", "startMillis", 1767225600000L, "endMillis", end)));
    configureBoundedFixture(workbenchConfig, business, fixtures, configs, profileId, calendarId, calendar, mode,
        planningAlternatives.values());
    configureDebugTemplate(business, workbenchConfig);
    requirePreparedContinuousSchema(evidence);
    prepareStageExchangeSchema();
    applyTerminalMigration();
    if (mode) applyCalendarMigration("task_time_source_revision", "V031__task_time_source_revision.sql");

    var processes = new ArrayList<Process>();
    var facts = new LinkedHashMap<String, Object>();
    try {
      String packageOrigin = startApp("package-service", root, evidence, packageConfig, processes);
      Path proxy = save(root.resolve("proxy.properties"), properties("package-service-url", packageOrigin,
          "service-bearer", business.serviceToken()));
      workbenchConfig.setProperty("gewu.t02.proxy-file", proxy.toString());
      String workbenchOrigin = startApp("workbench-service", root, evidence, workbenchConfig, processes);
      var nodes = new ArrayList<Map<String, String>>();
      var edges = new ArrayList<Map<String, Object>>();
      for (int i = 0; i < fixtures.size(); i++) {
        var fixture = fixtures.get(i);
        facts.put(names.get(i), requireFixturePackage(fixture, packageOrigin, workbenchOrigin, prior, names.get(i)));
        nodes.add(node(names.get(i), fixture.digest(), "gewu.industrial." + names.get(i),
            generation(packageOrigin, fixture), configs.get(i)));
        if (i > 0) edges.add(edge("meter-route-" + i, names.get(i - 1), names.get(i)));
      }
      List<Map<String, String>> terminals = mode ? List.of() : List.of(Map.of("nodeId", "meter-quality", "portId", "error", "mode", "DISCARD_AUDITED"),
          Map.of("nodeId", "counter-delta", "portId", "error", "mode", "DISCARD_AUDITED"));
      String user = business.userToken();
      String title = mode ? "工况识别与持续时间汇总" : "累计电表与班次统计";
      String graphRoot = graphPath(workbenchOrigin, business);
      String graph;
      String savedDebugGraph = savedDebugGraph(application, graphRoot, user, prior);
      if (savedDebugGraph != null) {
        graph = savedDebugGraph;
      } else if (prior == null) {
        var created = call("POST", graphRoot, user, Map.of("requestId", UUID.randomUUID().toString(), "title", title), 201);
        graph = created.required("graphId").asText();
        var saved = saveGraph(graphRoot + "/" + graph, user, facts, Map.of("saveId", UUID.randomUUID().toString(),
            "expectedRevision", "0", "title", title, "graphJson",
            JSON.writeValueAsString(Map.of("nodes", nodes, "edges", edges, "terminals", terminals)), "editorStateJson", "{}"));
        assertEquals("COMMITTED", saved.required("phase").asText());
      } else {
        graph = prior.required("run").required("graphId").asText();
        facts.put("previousInstallationEvidence", Path.of(priorFile).getParent().getFileName().toString());
      }
      var analysis = call("GET", graphRoot + "/" + graph, user, null, 200).required("analysis");
      facts.put("analysis", analysis);
      assertEquals("VALID", analysis.required("status").asText(), analysis::toString);
      if (prior != null) assertEquals(prior.required("analysis"), analysis);
      if (!planningAlternatives.isEmpty()) {
        facts.put("planningMismatches", verifyStagePlanningMismatches(graphRoot + "/" + graph, user, title, nodes, edges,
            terminals, "interval-aggregate", "INTERVAL_STAGE_CONFIGURATION_MISMATCH", planningAlternatives));
        return;
      }

      Path profile = Files.writeString(root.resolve("calendar-execution-profile.json"), JSON.writeValueAsString(Map.of(
          "finiteSources", List.of(connector("sample-in", fixtures.get(0).digest())),
          "captureSinks", List.of(connector("sample-out", fixtures.get(fixtures.size() - 1).digest())),
          "timeProfiles", List.of(wire(profileId)), "orderingProfiles", List.of(wire("ordered")),
          "publicationProfiles", List.of(wire("append")), "resourceClasses", List.of(wire("default")))));
      var worker = workerSettings(root, packageOrigin, workerAccount, workerToken,
          Files.createDirectory(root.resolve("worker-material")), profile);
      worker.setProperty("gewu.time-execution.bounded-stages-enabled", "true");
      boolean faultTest = Boolean.getBoolean(application + ".worker-takeover");
      if (faultTest) worker.setProperty("server.port", Integer.toString(continuousPort()));
      String workerOrigin = startApp("worker-service", root, evidence, worker, processes);
      Process originalWorker = processes.get(processes.size() - 1);
      var replacement = faultTest ? boundedReplacement(root, evidence, workerOrigin, worker, packageOrigin,
          workerAccount, workerToken, profile, processes) : null;
      var control = controlSettings(root, packageOrigin, workbenchOrigin, workerOrigin, bridge, controlAccount, workerToken,
          profile, null);
      control.setProperty("gewu.time-execution.bounded-stages-enabled", "true");
      if (migrateIndustrialState) {
        addIndustrialReplica(root, evidence, packageOrigin, workerAccount, workerToken, profile, control, processes, true);
      }
      Path runtimePath = Path.of(control.getProperty("gewu.run-start.runtime-file"));
      var runtime = new Properties();
      try (var reader = Files.newBufferedReader(runtimePath)) { runtime.load(reader); }
      boolean observeCompleted = Boolean.getBoolean(application + ".observe-completed");
      String periodRange = mode && Boolean.getBoolean("wp13.observe-completed") ? "" : "payload.start,payload.end,";
      runtime.setProperty("sample.result-fields", "entityKey,eventTime,quality,recordKind,change,trace.trigger,"
          + "payload.periodId," + periodRange + "payload.unknownMillis,payload.completeness,payload.closedThrough,"
          + (mode ? "payload.idleMillis,payload.runningMillis,payload.faultMillis,payload.validMillis,payload.totalMillis,"
              + "payload.validRatio,payload.runningRatio" : "payload.knownQuantity,payload.totalQuantity"
                  + (observeCompleted ? ",payload.unit,payload.outsideReportMillis" : "")));
      save(runtimePath, runtime);
      if (debugProbe != null) debugProbe.configureControl(control);
      String controlOrigin = startApp("control-service", root, evidence, control, processes);
      if (debugProbe != null) {
        String label = mode ? "mode" : "meter";
        debugProbe.verify(this,workbenchOrigin,business,graph,analysis.at("/plan/planFingerprint").asText(),
            label,DebugIndustrialFixtures.calendar(mode,start,end),mode ? 1 : 2);
        return;
      }
      if (observeCompleted) {
        assertNotNull(prior, "只读部署验证需指定已完成运行的正式证据");
        var expected = prior.required("run");
        String request = expected.required("requestId").asText();
        String scope = expected.required("runScope").asText();
        String base = controlOrigin + "/api/control/spaces/" + business.space() + "/sample-starts/" + request;
        var persisted = call("GET", base, user, null, 200);
        assertEquals("COMPLETED", persisted.required("phase").asText());
        assertEquals(expected.required("operationId"), persisted.required("operationId"));
        assertEquals(scope, persisted.required("runScope").asText());
        var captured = results(base + "/time-input/execution", user, scope);
        var comparable = projectedResults(captured);
        if (!mode) {
          // 原班次证据使用较窄的白名单。检查新增摘要后复用原效果对账。
          for (var effect : comparable.required("effects")) {
            var values = (tools.jackson.databind.node.ObjectNode) effect.at("/eventPayload/value/payload/data/values");
            assertEquals("kWh", values.remove("unit").at("/data/value").asText());
            var period = values.at("/periodId/data/value").asText();
            assertEquals("first".equals(period) ? "28200000" : "0",
                values.remove("outsideReportMillis").at("/data/value").asText());
            assertFalse(values.has("outsideReport"));
          }
        }
        assertEquals(projectedResults(prior.required("results")), comparable);
        facts.put("operationId", persisted.required("operationId").asText());
        facts.put("run", persisted);
        facts.put("completion", persisted);
        facts.put("results", captured);
        if (mode) {
          witnessModeTemplate(root, evidence, workbenchOrigin, packageOrigin, controlOrigin, business, facts);
        } else {
          var effects = captured.required("effects");
          assertEquals(2, effects.size());
          var rows = List.of(Map.of("effectId", effects.get(0).required("effectId").asText(),
                  "text", List.of("M1", "班次用量汇总", "8.000000", "kWh", "部分覆盖"),
                  "fields", Map.of("未知时长", "0 s", "报告范围外时长", "28200 s")),
              Map.of("effectId", effects.get(1).required("effectId").asText(),
                  "text", List.of("M1", "班次用量汇总", "25.000000", "kWh", "部分覆盖"),
                  "fields", Map.of("未知时长", "1200 s", "总用量", "未知"),
                  "absentText", List.of("未授权或未知", "报告范围外时长")));
          witnessIndustrialTemplate(root, evidence, workbenchOrigin, packageOrigin, controlOrigin, business, facts, rows);
        }
      } else if (!mode && Boolean.getBoolean("wp12.resume-finish")) {
        assertNotNull(prior, "terminal continuation requires an exact previous result proof");
        var original = prior.required("run");
        String scope = original.required("runScope").asText();
        String request = original.required("requestId").asText();
        String base = controlOrigin + "/api/control/spaces/" + business.space() + "/sample-starts/" + request;
        String execution = base + "/time-input/execution";
        var persisted = call("GET", base, user, null, 200);
        assertEquals(original.required("operationId"), persisted.required("operationId"));
        assertEquals(scope, persisted.required("runScope").asText());
        var captured = results(execution, user, scope);
        assertEquals(projectedResults(prior.required("results")), projectedResults(captured));
        facts.put("run", original);
        facts.put("originalRunReadback", persisted);
        facts.put("results", captured);
        if (Boolean.getBoolean("wp12.resume-finish-expect-held")) {
          // 原进程已经退出。沿原范围结算终点，由当前已认证会话证明旧执行权失效，继续保管旧加载引用。
          var authority = call("GET", base + "/unit-authority", user, null, 200);
          facts.put("authorityBeforeRetirement", authority);
          var held = call("POST", execution + "/finish", user, null, 200);
          assertEquals(scope, held.required("runScope").asText());
          assertEquals("FINISHED_HELD", held.required("phase").asText());
          assertEquals("TIME_WORKER_RELEASE_UNPROVEN", held.required("reason").asText());
          assertEquals(held, call("POST", execution + "/finish", user, null, 200));
          assertEquals(projectedResults(captured), projectedResults(results(execution, user, scope)));
          facts.put("completion", held);
          facts.put("authorityAfterRetirement", call("GET", base + "/unit-authority", user, null, 200));
        } else {
          facts.put("completion", finishBoundedFixtureRun(execution, user, scope, facts));
        }
      } else if (mode) {
        String planFingerprint = analysis.at("/plan/planFingerprint").asText();
        boolean inputBoundaries = Boolean.getBoolean("wp13.input-boundaries");
        boolean pauseBoundary = Boolean.getBoolean("wp13.pause-across-wall-clock");
        if (inputBoundaries || pauseBoundary || Boolean.getBoolean("wp13.boundary-variants")) {
          assertNull(replacement, "本批工况边界使用无故障释放路径");
          var cases = new LinkedHashMap<String, Object>();
          facts.put("modeBoundaryCases", cases);
          for (String variant : pauseBoundary ? List.of("pauseAcrossWallClock")
              : inputBoundaries ? List.of("sampleExactlyH", "missingField", "outOfOrderAndLate")
                  : List.of("noInitialBaseline", "replacementAtExpiry")) {
            var runFacts = new LinkedHashMap<String, Object>();
            cases.put(variant, runFacts);
            verifyModeFixture(controlOrigin, business, graph, planFingerprint, runFacts, originalWorker, null, variant);
          }
        } else {
          verifyModeFixture(controlOrigin, business, graph, planFingerprint, facts, originalWorker, replacement, null);
          if (Boolean.getBoolean("wp13.browser")) {
            witnessModeTemplate(root, evidence, workbenchOrigin, packageOrigin, controlOrigin, business, facts);
          }
        }
      } else {
        String planFingerprint = analysis.at("/plan/planFingerprint").asText();
        String readingCase = System.getProperty("wp12.reading-case");
        boolean resumeBeforeWorker = Boolean.getBoolean("wp12.resume-before-worker");
        if (Boolean.getBoolean("wp12.reading-boundaries") || readingCase != null) {
          assertFalse(resumeBeforeWorker, "原运行接续使用固定主线输入");
          assertNull(replacement, "表计读数边界使用正常收尾路径");
          var cases = new LinkedHashMap<String, Object>();
          facts.put("meterReadingCases", cases);
          var variants = List.of("decreasing-without-wrap-proof", "negative-reading", "out-of-order-and-late",
              "increasing-without-wrap-proof", "multiple-wraps");
          assertTrue(readingCase == null || variants.contains(readingCase), "未知的表计读数边界用例");
          for (String variant : readingCase == null ? variants : List.of(readingCase)) {
            var runFacts = new LinkedHashMap<String, Object>();
            cases.put(variant, runFacts);
            verifyMeterFixture(controlOrigin, business, graph, planFingerprint, start, end, runFacts,
                originalWorker, null, variant, null);
          }
        } else {
          boolean missingEnd = Boolean.getBoolean("wp12.eof-missing-end");
          boolean crossShift = Boolean.getBoolean("wp12.cross-shift-unallocated");
          assertFalse(crossShift && (missingEnd || replacement != null), "跨班缺边界夹具使用独立输入与正常退出路径");
          if (resumeBeforeWorker) {
            assertNotNull(prior, "需提供来源已登记、Worker 尚未准备的原运行材料");
            assertFalse(crossShift || missingEnd || replacement != null, "原运行接续使用表计主线和同一规则计划");
          }
          String variant = crossShift ? "Q4c-cross-shift-unallocated" : missingEnd ? "Q4e-eof-missing-end" : null;
          verifyMeterFixture(controlOrigin, business, graph, planFingerprint, start, end, facts, originalWorker,
              replacement, variant, resumeBeforeWorker ? prior : null);
        }
      }
    } finally {
      Files.writeString(evidence.resolve(mode ? "mode-duration-facts.json" : "meter-shift-facts.json"), JSON.writeValueAsString(facts));
      for (int index = processes.size() - 1; index >= 0; index--) {
        var process = processes.get(index);
        process.destroy();
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly();
      }
      scrubPrivateSettings(root);
    }
  }

  private void witnessModeTemplate(Path root, Path evidence, String workbench, String packages, String control,
      B1InstallationScenario business, Map<String, Object> facts) throws Exception {
    String effect = ((JsonNode) facts.get("results")).required("effects").get(0).required("effectId").asText();
    var rows = List.of(Map.of("effectId", effect, "text",
        List.of("E1", "工况时长汇总", "10 s", "25 s", "20 s", "5 s", "55 s", "41.666667%", "部分覆盖")));
    witnessIndustrialTemplate(root, evidence, workbench, packages, control, business, facts, rows);
  }

  private void witnessIndustrialTemplate(Path root, Path evidence, String workbench, String packages, String control,
      B1InstallationScenario business, Map<String, Object> facts, List<? extends Map<String, ?>> rows) throws Exception {
    try (var browser = new TimeObservationBrowser(http, root, evidence, workbench, packages, control, business)) {
      var completion = (JsonNode) facts.get("completion");
      var expectedRelease = "COMPLETED".equals(completion.required("phase").asText())
          ? "已取得释放证明" : "释放尚未确认";
      var proof = browser.witness("industrial-template", Map.of("operation", facts.get("operationId"),
          "scope", completion.required("runScope").asText(), "expectedRows", rows, "expectedRelease", expectedRelease));
      facts.put("browser", proof);
    }
  }

  private static void configureBoundedFixture(Properties settings, B1InstallationScenario business,
      List<B1InstallationScenario> fixtures, List<String> configs, String profile, String calendarId,
      Map<String, Object> calendar, boolean completeChanges, Collection<String> aggregateAlternatives) throws Exception {
    var bindings = new ArrayList<Map<String, Object>>();
    for (int i = 0; i < fixtures.size(); i++) {
      String digest = fixtures.get(i).digest();
      boolean source = i == 0;
      boolean sink = i == fixtures.size() - 1;
      var binding = new LinkedHashMap<String, Object>(Map.of("spaceId", business.space(), "packageDigest", digest,
          "configJson", configs.get(i), "role", source ? "SOURCE" : sink ? "SINK" : "OPERATOR"));
      if (source || sink) {
        binding.put("connectorProfile", source ? "sample-in" : "sample-out");
        binding.put("connectorDescriptorDigest", digest);
      }
      if (!sink) binding.put("retainedPartitionOutputs", List.of("out"));
      if (source) binding.put("boundedSource", true);
      bindings.add(binding);
      if (!aggregateAlternatives.isEmpty() && i == configs.size() - 2) {
        // 使用相同已安装包和同一分析资源，逐一准入配置以验证整图契约的冲突。
        for (String alternative : aggregateAlternatives) {
          var additional = new LinkedHashMap<>(binding);
          additional.put("configJson", alternative);
          bindings.add(additional);
        }
      }
    }
    var policy = new LinkedHashMap<String, Object>();
    policy.put("profile", profile);
    policy.put("time", List.of(profile));
    policy.put("ordering", List.of("ordered"));
    policy.put("publication", List.of("append"));
    policy.put("resourceClasses", List.of("default"));
    policy.put("exchange", Map.of("FORWARD", List.of("ordered")));
    policy.put("stateFormats", List.of(Map.of("kind", "VALUE", "codecId", "public-value-json", "version", "1")));
    policy.put("changes", completeChanges ? List.of("APPEND", "UPSERT") : List.of("APPEND"));
    policy.put("terminals", List.of("DISCARD_AUDITED"));
    policy.put("keyEncodings", List.of("device-key"));
    policy.put("boundedEnd", true);
    policy.put("bindings", bindings);
    policy.put("fixedCalendars", List.of(Map.of("spaceId", business.space(), "resourceId", calendarId,
        "descriptionJson", JSON.writeValueAsString(calendar))));
    Files.writeString(Path.of(settings.getProperty("gewu.graph-workbench.profile-file")), JSON.writeValueAsString(policy));
  }

  private Map<String, Object> requireFixturePackage(B1InstallationScenario fixture, String packageOrigin,
      String workbenchOrigin, JsonNode prior, String name) throws Exception {
    var installed = new LinkedHashMap<String, Object>();
    if (prior == null) {
      fixture.install(http, workbenchOrigin, installed);
      fixture.verifyPersistentFacts(installed);
      return installed;
    }

    // 复测使用已有的精确包和授权空间，仍通过权威目录查询当前可用性。
    var original = prior.required(name);
    assertEquals(fixture.digest(), original.required("digest").asText());
    assertEquals(fixture.space(), original.required("space").asText());
    assertTrue(original.required("singleAttemptAndAtomicAuditEvidence").asBoolean());
    var catalog = call("GET", packageOrigin + "/api/t05/spaces/" + fixture.space() + "/catalog/" + fixture.digest(),
        fixture.userToken(), null, 200);
    assertEquals("AVAILABLE", catalog.required("packageState").asText());
    original.properties().forEach(property -> installed.put(property.getKey(), property.getValue()));
    return installed;
  }

  private void verifyMeterFixture(String origin, B1InstallationScenario business, String graph, String plan,
      long start, long end, Map<String, Object> facts, Process originalWorker, ReplacementWorker replacement,
      String variantId, JsonNode prior) throws Exception {
    String user = business.userToken();
    String starts = origin + "/api/control/spaces/" + business.space() + "/sample-starts";
    String request;
    JsonNode run;
    if (prior == null) {
      request = "meter-" + UUID.randomUUID();
      run = submitBoundedFixtureRun(starts, user, request, graph, plan, facts);
    } else {
      var original = prior.required("run");
      request = original.required("requestId").asText();
      run = call("GET", starts + "/" + request, user, null, 200);
      assertEquals(original.required("operationId"), run.required("operationId"));
      assertEquals(original.required("runScope"), run.required("runScope"));
      assertEquals(graph, run.required("graphId").asText());
      assertEquals("PREPARED", run.required("phase").asText());
      verifyBeforeWorker(run.required("operationId").asText());
      facts.put("originalStartReadback", run);
      facts.put("startRequestId", request);
    }
    String scope = run.required("runScope").asText();
    facts.put("run", run);
    facts.put("operationId", run.required("operationId").asText());
    String base = starts + "/" + request;
    String input = base + "/time-input";
    String execution = input + "/execution";
    var registration = call("POST", input, user, Map.of("dependencies", wire("1"), "partitions",
        List.of(Map.of("id", "p0", "sourceEpoch", 1)), "analysisRange", Map.of("startMillis", start, "endMillis", end)), 200);
    assertEquals(scope, registration.at("/binding/runScope").asText());
    if (prior != null) {
      assertEquals(prior.at("/registration/binding"), registration.required("binding"));
      assertEquals(prior.at("/registration/lanes"), registration.required("lanes"));
    }
    String lane = registration.at("/lanes/0/laneId").asText();
    facts.put("registration", registration);
    JsonNode prepared = null;
    for (int i = 0; i < 6; i++) {
      var response = exchange("POST", base + "/prepare", user, null);
      assertTrue(Set.of(200, 202).contains(response.statusCode()), response::body);
      prepared = JSON.readTree(response.body());
      if (response.statusCode() == 200) break;
    }
    assertNotNull(prepared);
    assertEquals("PREPARED", prepared.required("phase").asText());
    recordFrozenStagePlan(facts, 5, 4, 2);
    assertEquals("OPERATORS_PREPARED", prepareAlarmWorker(base, user, scope, facts).required("state").asText());
    call("POST", base + "/unit-authority", user, null, 200);
    assertEquals("RUNNING", call("POST", execution + "/activate", user, null, 200).at("/gate/mode").asText());

    boolean missingEnd = "Q4e-eof-missing-end".equals(variantId);
    boolean crossShift = "Q4c-cross-shift-unallocated".equals(variantId);
    var fixturePath = Path.of(System.getProperty("wp12.fixture", SourcePolicy.root().resolve(
        "evidence/s3/qa-wp11-wp13-prep-20261204/三模板固定夹具.json").toString()));
    var fixture = JSON.readTree(Files.readString(fixturePath)).required("WP12");
    JsonNode variant = meterReadingVariant(fixture, variantId);
    var readingIds = migrateIndustrialState
        ? admitMeterAroundMigration(run, base, input, execution, user, lane, fixture.required("readings"), facts)
        : admitMeterReadings(input, user, lane, fixture.required("readings"), variant);
    int sequence = readingIds.size() + (migrateIndustrialState ? 1 : 0);
    facts.put("admittedMeterReadings", sequence);
    facts.put("readingDeliveryOrder", readingIds);
    var lateReading = variant == null ? null : variant.path("afterFinalCoverageLate").get(0);
    long watermark = lateReading == null ? end : Math.incrementExact(end);
    call("POST", input + "/records", user, envelope(lane, ++sequence, "WATERMARK", "meter-w", stampAbsolute(watermark), null), 200);
    drainAlarm(execution, user, scope);
    var beforeEnd = results(execution, user, scope);
    assertEquals(lateReading == null ? 1 : 2, beforeEnd.required("totalEffects").asInt(), beforeEnd::toString);
    String operation = run.required("operationId").asText();
    if (lateReading == null) {
      facts.put("watermarkAtShiftEndAwaitingCoverage", beforeEnd);
    } else {
      var baseline = Set.copyOf(storedStageInputs(operation));
      String id = lateReading.get(0).asText();
      var submitted = envelope(lane, ++sequence, "DATA", id, null, encodeMeterReading(lateReading));
      var accepted = call("POST", input + "/records", user, submitted, 200);
      drainAlarm(execution, user, scope);
      var replay = call("POST", input + "/records", user, submitted, 200);
      assertEquals(accepted.required("digest"), replay.required("digest"));
      assertEquals("SETTLED", replay.required("state").asText());
      assertEquals(baseline, Set.copyOf(storedStageInputs(operation)));
      try (var connection = evidenceConnection()) {
        connection.setReadOnly(true);
        var discards = column(connection, "SELECT CONCAT(delivery_id, ':', reason) FROM task_time_input_discard "
            + "WHERE operation_id=?", operation);
        assertEquals(List.of(id + ":LATE"), discards);
        facts.put("sourceDiscards", discards);
      }
      facts.put("watermarkAfterShiftEnd", watermark);
      facts.put("resultsBeforeLate", beforeEnd);
      facts.put("lateReceipt", replay);
    }

    var endRequest = envelope(lane, ++sequence, "INPUT_END", "meter-end", null, null);
    var endReceipt = call("POST", input + "/records", user, endRequest, 200);
    if (replacement != null) {
      String aggregate = stageOf(facts, "interval-aggregate");
      var checkpoint = advanceUntilConfirmedFrame(execution, user, scope, operation, aggregate, frame -> {
        if (frame.round().kind() != Kind.DATA) return false;
        var event = EVENTS.decode(frame.round().input().eventPayload());
        return IntervalCoverageContract.QUANTITY_INTERVAL.equals(event.recordKind())
            && absoluteTime(end).equals(event.payload().values().get("end"));
      });
      facts.put("intervalConfirmedBeforeCoverage", checkpoint);
      assertEquals(1, storedOutputCount(operation, aggregate, "periodQuantityReport"));
      assertEquals(projectedResults(beforeEnd), projectedResults(results(execution, user, scope)));
      facts.put("recovery", replaceBoundedWorker(base, execution, user, scope, originalWorker, replacement));
      assertEquals(checkpoint, storedFrame(operation, checkpoint.reference().digest().value()));
      assertEquals(endReceipt.required("digest"), call("POST", input + "/records", user, endRequest, 200).required("digest"));
    }
    drainAlarm(execution, user, scope);
    var after = results(execution, user, scope);
    assertEquals(2, after.required("totalEffects").asInt(), after::toString);
    if (lateReading != null) assertEquals(projectedResults(beforeEnd), projectedResults(after));
    facts.put("results", after);
    if (crossShift) {
      facts.put("crossShiftUnallocated", verifyMeterUnallocated(operation, end));
      finishAfterBoundedFixture(execution, user, scope, operation, 5, null, facts);
      return;
    }
    if ("decreasing-without-wrap-proof".equals(variantId) || "negative-reading".equals(variantId)) {
      verifyUnknownMeterReading(operation, end, "negative-reading".equals(variantId), facts);
      finishAfterBoundedFixture(execution, user, scope, operation, 5, null, facts);
      return;
    }
    var report = EVENTS.decode(after.at("/effects/1/eventPayload").asText());
    var payload = report.payload().values();
    assertEquals("periodQuantityReport", report.recordKind());
    assertEquals(new TextValue("second"), payload.get("periodId"));
    assertEquals(new TextValue("PARTIAL"), payload.get("completeness"));
    if ("increasing-without-wrap-proof".equals(variantId)) {
      verifyUncountedMeterWrap(operation, end, "AMBIGUOUS_WRAP", "increasingReadWithoutProof", facts);
    } else if ("multiple-wraps".equals(variantId)) {
      verifyUncountedMeterWrap(operation, end, "UNSUPPORTED_MULTIPLE_WRAPS", "multipleWrapsInterval", facts);
    } else {
      assertDecimal("25", payload.get("knownQuantity"));
      assertEquals(missingEnd ? 1_200_000L : 600_000L, ((Int64Value) payload.get("unknownMillis")).value());
    }
    assertEquals(NullValue.INSTANCE, payload.get("totalQuantity"));
    assertEquals(absoluteTime(end), payload.get("closedThrough"));
    if (missingEnd) {
      facts.put("unknownTail", storedMeterUnknownTail(operation, end));
    }
    finishAfterBoundedFixture(execution, user, scope, operation, 5, replacement, facts);
  }

  private static void verifyBeforeWorker(String operation) throws Exception {
    try (var connection = evidenceConnection()) {
      connection.setReadOnly(true);
      // 这个接续入口只处理尚无 Worker 准备和来源位置的切点，已开始的计算须走正式恢复协议。
      for (String statement : List.of("SELECT COUNT(*) FROM task_worker_preparation WHERE operation_id=?",
          "SELECT COUNT(*) FROM task_time_input_material WHERE operation_id=?")) {
        try (var query = connection.prepareStatement(statement)) {
          query.setString(1, operation);
          try (var row = query.executeQuery()) {
            assertTrue(row.next());
            assertEquals(0, row.getInt(1), "原运行已经持有执行或输入责任");
          }
        }
      }
    }
  }

  private JsonNode readStandardAlarmStart(String origin, B1InstallationScenario business, String graph,
      JsonNode proof, boolean split, Map<String, Object> facts) throws Exception {
    String request = proof.required("requestId").asText();
    String user = business.userToken();
    String base = origin + "/api/control/spaces/" + business.space() + "/sample-starts/" + request;
    var original = call("GET", base, user, null, 200);
    assertEquals(proof.required("operationId"), original.required("operationId"));
    assertEquals(proof.required("runScope"), original.required("runScope"));
    assertEquals(graph, original.required("graphId").asText());
    String operation = original.required("operationId").asText();
    facts.put("originalStartReadback", original);

    if (!split) {
      if (proof.path("recoverAdmitted").asBoolean()) {
        assertEquals("PREPARED", original.required("phase").asText());
      } else {
        assertEquals("PREPARING", original.required("phase").asText());
        verifyBeforeWorker(operation);
      }
      return original;
    }

    // 分批运行已停止，直接读取原结果与冻结计划。停止范围保留其可续跑责任。
    assertEquals("STOPPED", original.required("phase").asText());
    facts.put("startRequestId", request);
    facts.put("operationId", operation);
    facts.put("runId", original.required("runId"));
    facts.put("runScope", original.required("runScope"));
    recordFrozenAlarmPlan(facts);
    var captured = results(base + "/time-input/execution", user, original.required("runScope").asText());
    verifyStandardAlarmOutputs(captured);
    facts.put("results", captured);
    facts.put("stopped", original);
    return original;
  }

  private void resumeAdmittedStandardAlarm(String origin, B1InstallationScenario business, JsonNode original,
      Map<String, Object> facts) throws Exception {
    String user = business.userToken();
    String request = original.required("requestId").asText();
    String scope = original.required("runScope").asText();
    String operation = original.required("operationId").asText();
    String base = origin + "/api/control/spaces/" + business.space() + "/sample-starts/" + request;
    String input = base + "/time-input";
    String execution = input + "/execution";
    facts.put("startRequestId", request);
    facts.put("operationId", operation);
    facts.put("runId", original.required("runId"));
    facts.put("runScope", original.required("runScope"));
    recordFrozenAlarmPlan(facts);

    // 两条 Lane 各有两条数据和一条 W。恢复只处理原接管记录，避免重发掩盖遗失责任。
    var admitted = call("GET", input, user, null, 200);
    assertEquals(scope, admitted.at("/binding/runScope").asText());
    assertEquals(2, admitted.required("lanes").size());
    for (var lane : admitted.required("lanes")) {
      assertEquals(3, lane.required("admittedSourcePosition").asLong());
    }
    Set<String> originalFrames = alarmFrameDigests(operation);
    assertFalse(originalFrames.isEmpty(), "中断前必须已有持久帧");
    assertEquals(0, results(execution, user, scope).required("totalEffects").asInt());
    var before = call("GET", base + "/unit-authority", user, null, 200);
    assertEquals("RUNNING", before.at("/gate/mode").asText());
    facts.put("inputBeforeRecovery", admitted);
    facts.put("originalFrameDigests", originalFrames.stream().sorted().toList());
    activateAlarmRecovery(base, execution, user, scope, before, facts);

    drainAlarm(execution, user, scope);
    var settled = call("GET", input, user, null, 200);
    for (var lane : settled.required("lanes")) {
      assertEquals(3, lane.required("admittedSourcePosition").asLong());
      assertEquals(3, lane.required("settledSourcePosition").asLong());
    }
    assertTrue(alarmFrameDigests(operation).containsAll(originalFrames), "原帧摘要必须保留");
    var captured = results(execution, user, scope);
    verifyStandardAlarmOutputs(captured);
    facts.put("inputAfterRecovery", settled);
    facts.put("results", captured);
    stopStandardAlarmRun(base, execution, user, original, facts);
  }

  private static Set<String> alarmFrameDigests(String operation) throws Exception {
    try (var connection = evidenceConnection()) {
      connection.setReadOnly(true);
      return Set.copyOf(column(connection, "SELECT frame_digest FROM task_time_execution_frame WHERE operation_id=?", operation));
    }
  }

  private static JsonNode meterReadingVariant(JsonNode fixture, String variantId) {
    if (variantId == null) return null;
    boolean multipleWraps = "multiple-wraps".equals(variantId);
    if (!multipleWraps && !"increasing-without-wrap-proof".equals(variantId)) {
      return fixture.required("variants").valueStream()
          .filter(item -> variantId.equals(item.required("id").asText())).findFirst().orElseThrow();
    }

    // 在原始送达位置替换一条读数，保留正式固定夹具和其他责任不变。
    var variant = JSON.createObjectNode();
    var readings = variant.putArray("readings");
    boolean replaced = false;
    for (var reading : fixture.required("readings")) {
      if ("m1-0810".equals(reading.get(0).asText())) {
        assertFalse(replaced, "重复的表计原始读数身份");
        readings.addArray().add("m1-0810").add("08:10").add(multipleWraps ? "5" : "999")
            .add("1").add(multipleWraps ? "TWO_WRAPS" : "NO_WRAP_PROOF");
        replaced = true;
      } else {
        readings.add(reading);
      }
    }
    assertTrue(replaced, "固定夹具缺少 08:10 读数");
    return variant;
  }

  private static void verifyUncountedMeterWrap(String operation, long end, String reason, String evidenceKey,
      Map<String, Object> facts) throws Exception {
    long shiftStart = end - 28_800_000;
    long readingAt = shiftStart + 600_000;
    var pair = storedStageInputs(operation).stream()
        .filter(event -> IntervalCoverageContract.QUANTITY_INTERVAL.equals(event.recordKind()))
        .filter(event -> absoluteTime(shiftStart).equals(event.payload().values().get("start")))
        .filter(event -> absoluteTime(readingAt).equals(event.payload().values().get("end")))
        .toList();
    assertEquals(1, pair.size(), "同一表计区间只能发布一次");
    var interval = pair.get(0).payload().values();
    assertEquals(new TextValue(reason), interval.get("reason"));
    assertEquals(NullValue.INSTANCE, interval.get("quantity"));

    var captured = storedCapturedRecords(operation);
    assertEquals(2, captured.size());
    var periods = new HashMap<String, Map<String, PublicValue>>();
    for (var result : captured) {
      assertEquals("periodQuantityReport", result.recordKind());
      var report = result.payload().values();
      var period = assertInstanceOf(TextValue.class, report.get("periodId"));
      // 捕获表按效果身份保管。报告应按固定日历班次核对，读取返回顺序没有业务含义。
      assertNull(periods.put(period.value(), report), "同一班次只能有一条报告");
    }
    assertEquals(Set.of("first", "second"), periods.keySet());
    var front = periods.get("first");
    var back = periods.get("second");
    assertDecimal("8", front.get("knownQuantity"));
    assertDecimal("18", back.get("knownQuantity"));
    assertEquals(new Int64Value(1_200_000L), back.get("unknownMillis"));
    assertEquals(NullValue.INSTANCE, back.get("totalQuantity"));
    var unknown = assertInstanceOf(ListValue.class, back.get("unknownRanges"));
    assertEquals(List.of(
        new ObjectValue(Map.of("start", absoluteTime(shiftStart), "end", absoluteTime(readingAt),
            "reason", new TextValue(reason))),
        new ObjectValue(Map.of("start", absoluteTime(readingAt), "end", absoluteTime(readingAt + 600_000),
            "reason", new TextValue("RESET_MISSING_OLD_ENDPOINT")))), unknown.values());
    facts.put(evidenceKey, EVENTS.encode(pair.get(0)));
    facts.put("capturedMeterReports", captured.stream().map(EVENTS::encode).toList());
  }

  private List<String> admitMeterReadings(String input, String user, String lane, JsonNode normalReadings, JsonNode variant)
      throws Exception {
    var readings = new ArrayList<JsonNode>();
    normalReadings.forEach(readings::add);
    if (variant != null) {
      if (variant.has("readings")) {
        readings.clear();
        variant.required("readings").forEach(readings::add);
      } else if (variant.has("earlyDeliveryOrder")) {
        var remaining = new LinkedHashMap<String, JsonNode>();
        readings.forEach(row -> assertNull(remaining.put(row.get(0).asText(), row)));
        readings.clear();
        for (var ordered : variant.required("earlyDeliveryOrder")) {
          var row = remaining.remove(ordered.asText());
          assertNotNull(row, ordered::asText);
          readings.add(row);
        }
        readings.addAll(remaining.values());
      } else {
        var dropped = new HashSet<String>();
        variant.required("drop").forEach(reading -> dropped.add(reading.asText()));
        assertTrue(readings.removeIf(reading -> dropped.contains(reading.get(0).asText())));
        variant.required("add").forEach(readings::add);
      }
    }
    var delivered = new ArrayList<String>();
    for (var reading : readings) {
      String identity = reading.get(0).asText();
      call("POST", input + "/records", user, envelope(lane, delivered.size() + 1, "DATA", identity, null,
          encodeMeterReading(reading)), 200);
      delivered.add(identity);
    }
    return delivered;
  }

  private List<String> admitMeterAroundMigration(JsonNode run, String base, String input, String execution, String user,
      String lane, JsonNode readings, Map<String,Object> facts) throws Exception {
    var delivered = new ArrayList<String>();
    int position = 0;
    for (var reading : readings) {
      String id = reading.get(0).asText();
      call("POST", input + "/records", user, envelope(lane, ++position, "DATA", id, null, encodeMeterReading(reading)), 200);
      delivered.add(id);
      if ("m1-0820".equals(id)) {
        long frontier = java.time.ZonedDateTime.of(java.time.LocalDate.parse("2026-01-01"),
            java.time.LocalTime.of(8, 21), java.time.ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        call("POST", input + "/records", user, envelope(lane, ++position, "WATERMARK", "before-meter-move",
            stampAbsolute(frontier), null), 200);
        drainAlarm(execution, user, run.required("runScope").asText());
        migrateIndustrialKey(run, base, user, "counter-delta", "M1", facts);
      }
    }
    return delivered;
  }

  static String encodeMeterReading(JsonNode reading) {
    var localDate = java.time.LocalDate.parse("2026-01-01");
    var zone = java.time.ZoneId.of("Asia/Shanghai");
    var instant = java.time.ZonedDateTime.of(localDate, java.time.LocalTime.parse(reading.get(1).asText()), zone).toInstant();
    PublicValue wraps = switch (reading.get(4).asText()) {
      case "CONTIGUOUS" -> new Int32Value(0);
      case "EXACTLY_ONE_WRAP" -> new Int32Value(1);
      case "TWO_WRAPS" -> new Int32Value(2);
      default -> NullValue.INSTANCE;
    };
    var values = new ObjectValue(Map.of("value", new DecimalValue(new BigDecimal(reading.get(2).asText()).setScale(6)),
        "generation", new TextValue(reading.get(3).asText()), "rollovers", wraps));
    return EVENTS.encode(new EventRecord(new Identity(reading.get(0).asText()), new OutputRecord("meterReading",
        new TextValue("M1"), new TimestampValue(instant.getEpochSecond(), instant.getNano()), values,
        new Quality(Set.of("GOOD"), null, List.of()), new RecordChange.Append()), Map.of()));
  }

  private static void verifyUnknownMeterReading(String operation, long end, boolean negative, Map<String, Object> facts)
      throws Exception {
    long shiftStart = end - 28_800_000;
    long invalidAt = shiftStart + 600_000;
    String expectedReason = negative ? "INVALID_READING" : "AMBIGUOUS_WRAP";
    var intervals = storedStageInputs(operation).stream()
        .filter(event -> IntervalCoverageContract.QUANTITY_INTERVAL.equals(event.recordKind())).toList();
    var pair = intervals.stream().filter(event -> absoluteTime(shiftStart).equals(event.payload().values().get("start"))
        && absoluteTime(invalidAt).equals(event.payload().values().get("end"))).toList();
    assertEquals(1, pair.size());
    assertEquals(new TextValue(expectedReason), pair.get(0).payload().values().get("reason"));
    assertTrue(intervals.stream().allMatch(event -> NullValue.INSTANCE.equals(event.payload().values().get("quantity"))));
    facts.put("unknownIntervals", intervals.stream().map(EVENTS::encode).toList());

    var captured = storedCapturedRecords(operation);
    assertEquals(2, captured.size());
    for (var report : captured) {
      var payload = report.payload().values();
      assertDecimal("0", payload.get("knownQuantity"));
      assertEquals(NullValue.INSTANCE, payload.get("totalQuantity"));
      assertEquals(new TextValue("PARTIAL"), payload.get("completeness"));
      if (new TextValue("second").equals(payload.get("periodId"))) {
        assertEquals(absoluteTime(end), payload.get("closedThrough"));
        assertEquals(28_800_000L, ((Int64Value) payload.get("unknownMillis")).value());
      }
    }
    try (var connection = evidenceConnection()) {
      connection.setReadOnly(true);
      var audits = column(connection, "SELECT payload FROM task_stage_exchange_terminal WHERE operation_id=?", operation);
      assertEquals(negative ? 1 : 0, audits.size());
      if (negative) {
        var audit = EVENTS.decode(audits.get(0));
        assertEquals("meterInputError", audit.recordKind());
        assertEquals(new TextValue("m1-n0810"), audit.payload().values().get("sourceEventId"));
        assertEquals(new TextValue(expectedReason), audit.payload().values().get("reason"));
      }
      facts.put("terminalAudit", audits);
    }
  }

  private static Map<String, Object> storedMeterUnknownTail(String operation, long end) throws Exception {
    // 结果投影只授权标量，区间原因直接用本次隔离运行的原捕获验证。
    for (var captured : storedCapturedRecords(operation)) {
      var value = captured.payload().values();
      if (!new TextValue("second").equals(value.get("periodId"))) continue;
      var unknown = ((ListValue) value.get("unknownRanges")).values();
      for (var range : unknown) {
        var fields = ((ObjectValue) range).values();
        if (!new TextValue("MISSING_END_READING").equals(fields.get("reason"))) continue;
        assertEquals(absoluteTime(end - 600_000), fields.get("start"));
        assertEquals(absoluteTime(end), fields.get("end"));
        return Map.of("startMillis", end - 600_000, "endMillis", end, "reason", "MISSING_END_READING");
      }
    }
    throw new AssertionError("缺失末读数的未知尾段应当按原范围捕获");
  }

  private static Map<String, Object> verifyMeterUnallocated(String operation, long end) throws Exception {
    long from = 1767225000000L;
    long until = 1767226200000L;
    var original = storedStageInputs(operation).stream()
        .filter(event -> IntervalCoverageContract.QUANTITY_INTERVAL.equals(event.recordKind()))
        .filter(event -> absoluteTime(from).equals(event.payload().values().get("start")))
        .filter(event -> absoluteTime(until).equals(event.payload().values().get("end"))).toList();
    assertEquals(1, original.size(), "缺班界时保留原区间及唯一身份");
    var interval = original.get(0).payload().values();
    assertDecimal("20", interval.get("quantity"));
    var reports = new TreeMap<String, String>();
    for (var captured : storedCapturedRecords(operation)) {
      var values = captured.payload().values();
      assertEquals("periodQuantityReport", captured.recordKind());
      assertDecimal("0", values.get("knownQuantity"));
      assertEquals(NullValue.INSTANCE, values.get("totalQuantity"));
      assertEquals(new TextValue("PARTIAL"), values.get("completeness"));
      var unallocated = ((ListValue) values.get("unallocated")).values();
      assertEquals(1, unallocated.size());
      var entry = ((ObjectValue) unallocated.get(0)).values();
      assertEquals(interval.get("intervalId"), entry.get("intervalId"));
      assertEquals(absoluteTime(from), entry.get("start"));
      assertEquals(absoluteTime(until), entry.get("end"));
      assertDecimal("20", entry.get("quantity"));
      String period = ((TextValue) values.get("periodId")).value();
      if ("second".equals(period)) assertEquals(absoluteTime(end), values.get("closedThrough"));
      assertNull(reports.put(period, "PARTIAL"));
    }
    assertEquals(Map.of("first", "PARTIAL", "second", "PARTIAL"), reports);
    return Map.of("intervalId", ((TextValue) interval.get("intervalId")).value(), "startMillis", from, "endMillis", until,
        "unallocatedKwh", ((DecimalValue) interval.get("quantity")).value(), "periods", reports);
  }

  private static List<EventRecord> storedCapturedRecords(String operation) throws Exception {
    var events = new ArrayList<EventRecord>();
    try (var connection = evidenceConnection()) {
      connection.setReadOnly(true);
      for (String payload : column(connection, "SELECT output_payload FROM task_time_capture WHERE operation_id=?", operation)) {
        var stored = WorkerPreparationCodec.read(payload.getBytes(StandardCharsets.UTF_8), ExecutionFrame.Emission.class);
        events.add(EVENTS.decode(stored.eventPayload()));
      }
    }
    return events;
  }

  private void verifyModeFixture(String origin, B1InstallationScenario business, String graph, String plan,
      Map<String, Object> facts, Process originalWorker, ReplacementWorker replacement, String variantId) throws Exception {
    boolean pauseBoundary = "pauseAcrossWallClock".equals(variantId);
    boolean splitWatermark = pauseBoundary || variantId == null && !Boolean.getBoolean("wp13.single-watermark");
    assertTrue(splitWatermark || replacement == null, "只有已发送前段区间的夹具才能注入切点故障");
    String user = business.userToken();
    String request = "mode-" + UUID.randomUUID();
    String starts = origin + "/api/control/spaces/" + business.space() + "/sample-starts";
    var run = submitBoundedFixtureRun(starts, user, request, graph, plan, facts);
    String scope = run.required("runScope").asText();
    String operation = run.required("operationId").asText();
    facts.put("run", run);
    facts.put("operationId", operation);
    String base = starts + "/" + request;
    String input = base + "/time-input";
    String execution = input + "/execution";
    var registration = call("POST", input, user, Map.of("dependencies", wire("1"), "partitions",
        List.of(Map.of("id", "p0", "sourceEpoch", 1)), "analysisRange", Map.of("startMillis", 0, "endMillis", 60_000)), 200);
    assertEquals(scope, registration.at("/binding/runScope").asText());
    String lane = registration.at("/lanes/0/laneId").asText();
    facts.put("registration", registration);
    JsonNode prepared = null;
    for (int i = 0; i < 6; i++) {
      var response = exchange("POST", base + "/prepare", user, null);
      assertTrue(Set.of(200, 202).contains(response.statusCode()), response::body);
      prepared = JSON.readTree(response.body());
      if (response.statusCode() == 200) break;
    }
    assertNotNull(prepared);
    assertEquals("PREPARED", prepared.required("phase").asText());
    recordFrozenStagePlan(facts, 5, 4, 3);
    assertTrue(((Map<?, ?>) facts.get("frozenPlan")).get("payload").toString()
        .startsWith("{\"format\":\"execution-plan-storage-mode-coverage-v1\","));
    assertEquals("OPERATORS_PREPARED", prepareAlarmWorker(base, user, scope, facts).required("state").asText());
    call("POST", base + "/unit-authority", user, null, 200);
    assertEquals("RUNNING", call("POST", execution + "/activate", user, null, 200).at("/gate/mode").asText());

    var fixture = JSON.readTree(Files.readString(SourcePolicy.root().resolve(
        "evidence/s3/qa-wp11-wp13-prep-20261204/三模板固定夹具.json"))).required("WP13");
    var snapshots = new ArrayList<JsonNode>();
    fixture.required("snapshots").forEach(snapshots::add);
    JsonNode variant = null;
    if (variantId != null) {
      // 变体来自已备案的验收夹具，沿同一冻结图重新建立运行范围与来源修订。
      variant = fixture.required("variants").valueStream()
          .filter(item -> variantId.equals(item.required("id").asText())).findFirst().orElseThrow();
      for (var dropped : variant.path("drop")) {
        assertTrue(snapshots.removeIf(row -> dropped.asText().equals(row.get(0).asText())));
      }
      for (var substitute : variant.path("replace")) {
        String originalId = substitute.get(0).asText();
        assertTrue(snapshots.removeIf(row -> originalId.equals(row.get(0).asText())));
        snapshots.add(substitute);
      }
      variant.path("add").forEach(snapshots::add);
      if (variant.has("deliveryOrder")) {
        var byId = new HashMap<String, JsonNode>();
        for (var row : snapshots) assertNull(byId.put(row.get(0).asText(), row));
        snapshots.clear();
        for (var delivery : variant.required("deliveryOrder")) {
          snapshots.add(Objects.requireNonNull(byId.remove(delivery.asText())));
        }
        assertTrue(byId.isEmpty());
      } else snapshots.sort(Comparator.comparingLong(row -> row.get(1).asLong()));
      facts.put("admittedSnapshots", snapshots);
    }
    String records = input + "/records";
    expectCode(call("POST", records, user, envelope(lane, 1, "DATA", "gap", null,
        modeSnapshot("gap", "E1", 0, false, false, 2)), 409), "TIME_INPUT_REVISION_GAP");
    expectCode(call("POST", records, user, envelope(lane, 1, "DATA", "foreign", null,
        modeSnapshot("foreign", "E2", 0, false, false, 1)), 400), "TIME_INPUT_DEVICE_OUTSIDE_FROZEN_SCOPE");
    int position = 0;
    int revision = 0;
    for (var row : snapshots) {
      String id = row.get(0).asText();
      long at = row.get(1).asLong();
      boolean fault = row.get(2).asBoolean();
      revision++;
      if (row.get(3).isNull()) {
        // 声明允许显式空值，但 UPSERT 仍是完整快照。缺少字段不得占用本位置或修订。
        String absent = id + "-absent";
        var rejected = call("POST", records, user, envelope(lane, position + 1, "DATA", absent, null,
            modeSnapshot(absent, "E1", at, fault, null, revision)), 400);
        expectCode(rejected, "TIME_INPUT_DATA_CONTRACT_INVALID");
        facts.put("missingFieldRejected", rejected);
      }
      PublicValue motor = row.get(3).isNull() ? NullValue.INSTANCE : new BooleanValue(row.get(3).asBoolean());
      String payload = modeSnapshot(id, "E1", at, fault, motor, revision);
      var submitted = envelope(lane, ++position, "DATA", id, null, payload);
      var receipt = call("POST", records, user, submitted, 200);
      if (motor == NullValue.INSTANCE) facts.put("explicitNullAccepted", receipt);
      if ("sampleExactlyH".equals(variantId) && at == 60_000) facts.put("rightEndpointAccepted", receipt);
      if (revision == 3 && splitWatermark) {
        long cutMillis = pauseBoundary ? variant.required("pauseAfterW").asLong() : 25_000;
        var firstWatermark = envelope(lane, ++position, "WATERMARK", "mode-w25", stampAbsolute(cutMillis), null);
        call("POST", records, user, firstWatermark, 200);
        drainAlarm(execution, user, scope);
        assertEquals(0, results(execution, user, scope).required("totalEffects").asInt());
        var pieces = storedModeIntervals(operation, facts);
        assertEquals(List.of(List.of(0L, 10_000L, "IDLE"), List.of(10_000L, 25_000L, "RUNNING")), pieces);
        facts.put("intervalsAtW25", pieces);
        if (migrateIndustrialState) {
          migrateIndustrialKey(run, base, user, "duration-ledger", "E1", facts);
          assertEquals(pieces, storedModeIntervals(operation, facts));
        }
        if (replacement != null) {
          var active = replaceBoundedWorker(base, execution, user, scope, originalWorker, replacement);
          assertEquals(pieces, storedModeIntervals(operation, facts));
          facts.put("recovery", active);
        }
        if (pauseBoundary) {
          assertTrue(variant.required("waitBeyondValidityWallClock").asBoolean());
          var blockedInput = envelope(lane, position + 1, "WATERMARK", "pause-probe-w60", stampAbsolute(60_000), null);
          var pauseProof = verifyModePause(base, user, scope, operation, facts, blockedInput, cutMillis,
              fixture.at("/config/validity").asLong());
          facts.put("pauseAcrossWallClock", pauseProof);
        }
        var replay = call("POST", records, user, submitted, 200);
        assertEquals(receipt.required("digest"), replay.required("digest"));
        var watermarkReplay = call("POST", records, user, firstWatermark, 200);
        assertEquals("SETTLED", watermarkReplay.required("state").asText());
      }
    }
    call("POST", records, user,
        envelope(lane, ++position, "WATERMARK", "mode-w60", stampAbsolute(60_000), null), 200);
    drainAlarm(execution, user, scope);
    var current = results(execution, user, scope);
    assertEquals(1, current.required("totalEffects").asInt(), current::toString);
    var report = EVENTS.decode(current.at("/effects/0/eventPayload").asText());
    var values = report.payload().values();
    assertEquals("periodModeReport", report.recordKind());
    var durations = variant != null && variant.has("expectedDurationMs")
        ? variant.required("expectedDurationMs") : fixture.at("/expected/durationMs");
    long idle = durations.required("IDLE").asLong();
    long running = "missingField".equals(variantId) ? 10_000 : durations.required("RUNNING").asLong();
    long unknown = "missingField".equals(variantId) ? 20_000 : durations.required("UNKNOWN").asLong();
    long fault = durations.required("FAULT").asLong();
    assertEquals(new Int64Value(idle), values.get("idleMillis"));
    assertEquals(new Int64Value(running), values.get("runningMillis"));
    assertEquals(new Int64Value(unknown), values.get("unknownMillis"));
    assertEquals(new Int64Value(fault), values.get("faultMillis"));
    assertEquals(new Int64Value(60_000 - unknown), values.get("validMillis"));
    assertEquals(new Int64Value(60_000), values.get("totalMillis"));
    assertDecimal(BigDecimal.valueOf(60_000 - unknown).divide(BigDecimal.valueOf(60_000), 8,
        java.math.RoundingMode.HALF_UP).toPlainString(), values.get("validRatio"));
    assertDecimal(BigDecimal.valueOf(running).divide(BigDecimal.valueOf(60_000), 8,
        java.math.RoundingMode.HALF_UP).toPlainString(), values.get("runningRatio"));
    assertEquals(new TextValue(unknown == 0 ? "GOOD" : "PARTIAL"), values.get("completeness"));
    assertEquals(absoluteTime(60_000), values.get("closedThrough"));
    var intervals = storedModeIntervals(operation, facts);
    var expected = splitWatermark ? List.of(List.of(0L, 10_000L, "IDLE"), List.of(10_000L, 25_000L, "RUNNING"),
        List.of(25_000L, 35_000L, "RUNNING"), List.of(35_000L, 40_000L, "UNKNOWN"),
        List.of(40_000L, 60_000L, "FAULT")) : List.of(List.of(0L, 10_000L, "IDLE"),
            List.of(10_000L, 35_000L, "RUNNING"), List.of(35_000L, 40_000L, "UNKNOWN"),
            List.of(40_000L, 60_000L, "FAULT"));
    if ("noInitialBaseline".equals(variantId)) {
      expected = List.of(List.of(0L, 10_000L, "UNKNOWN"), List.of(10_000L, 35_000L, "RUNNING"),
          List.of(35_000L, 40_000L, "UNKNOWN"), List.of(40_000L, 60_000L, "FAULT"));
    } else if ("replacementAtExpiry".equals(variantId)) {
      expected = List.of(List.of(0L, 10_000L, "IDLE"), List.of(10_000L, 35_000L, "RUNNING"),
          List.of(35_000L, 40_000L, "IDLE"), List.of(40_000L, 60_000L, "FAULT"));
    } else if ("missingField".equals(variantId)) {
      expected = List.of(List.of(0L, 10_000L, "IDLE"), List.of(10_000L, 20_000L, "RUNNING"),
          List.of(20_000L, 40_000L, "UNKNOWN"), List.of(40_000L, 60_000L, "FAULT"));
    }
    assertEquals(expected, intervals);
    facts.put("intervalsAtW60", intervals);
    facts.put("results", current);

    if (variant != null && variant.has("lateAfterFinal")) {
      var late = variant.required("lateAfterFinal").get(0);
      String id = late.get(0).asText();
      var submitted = envelope(lane, ++position, "DATA", id, null,
          modeSnapshot(id, "E1", late.get(1).asLong(), late.get(2).asBoolean(), late.get(3).asBoolean(), ++revision));
      var accepted = call("POST", records, user, submitted, 200);
      drainAlarm(execution, user, scope);
      var replay = call("POST", records, user, submitted, 200);
      assertEquals(accepted.required("digest"), replay.required("digest"));
      assertEquals("SETTLED", replay.required("state").asText());
      assertEquals(projectedResults(current), projectedResults(results(execution, user, scope)));
      assertEquals(intervals, storedModeIntervals(operation, facts));
      facts.put("lateReceipt", replay);
    }
    call("POST", records, user, envelope(lane, ++position, "INPUT_END", "mode-end", null, null), 200);
    drainAlarm(execution, user, scope);
    assertEquals(projectedResults(current), projectedResults(results(execution, user, scope)));
    if (variant != null) {
      try (var connection = evidenceConnection()) {
        connection.setReadOnly(true);
        var discards = column(connection, "SELECT CONCAT(delivery_id, ':', reason) FROM task_time_input_discard "
            + "WHERE operation_id=?", operation);
        if ("sampleExactlyH".equals(variantId)) assertEquals(List.of("e1-60:OUTSIDE_ANALYSIS_RANGE"), discards);
        else if ("outOfOrderAndLate".equals(variantId)) assertEquals(List.of("e1-l30:LATE"), discards);
        else assertTrue(discards.isEmpty(), discards::toString);
        facts.put("sourceDiscards", discards);
      }
    }
    finishAfterBoundedFixture(execution, user, scope, operation, 5, replacement, facts);
  }

  private Map<String, Object> verifyModePause(String base, String user, String scope, String operation,
      Map<String, Object> facts, Object blockedInput, long cutMillis, long validityMillis) throws Exception {
    assertTrue(validityMillis > 0);
    String input = base + "/time-input";
    String execution = input + "/execution";
    var before = call("GET", base + "/unit-authority", user, null, 200);
    var scheduled = call("GET", input, user, null, 200);
    assertEquals(cutMillis, scheduled.at("/binding/safeWatermarkMillis").asLong());
    var priorResults = results(execution, user, scope);
    var priorIntervals = storedModeIntervals(operation, facts);
    String fingerprint = scheduled.at("/binding/runSpecFingerprint").asText();
    var pauseRequest = Map.of("expectedGateRevision", before.at("/gate/revision").asLong(),
        "runSpecFingerprint", fingerprint);
    var paused = call("POST", execution + "/pause", user, pauseRequest, 200);
    assertEquals("PAUSED", paused.at("/gate/mode").asText());
    assertEquals(paused, call("POST", execution + "/pause", user, pauseRequest, 200));

    // 业务有效期采用事件时间。墙钟前进后读取实库区间与来源前沿，验证暂停没有推进业务时间。
    long began = System.nanoTime();
    Thread.sleep(validityMillis + 500);
    long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
    assertTrue(elapsedMillis > validityMillis);
    var sourceRejected = call("POST", input + "/records", user, blockedInput, 409);
    expectCode(sourceRejected, "TIME_INPUT_GATE_CLOSED");
    var advanceRejected = call("POST", execution + "/next", user, null, 409);
    expectCode(advanceRejected, "TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
    assertEquals(scheduled, call("GET", input, user, null, 200));
    assertEquals(priorIntervals, storedModeIntervals(operation, facts));
    assertEquals(projectedResults(priorResults), projectedResults(results(execution, user, scope)));

    var resumed = call("POST", execution + "/resume", user, Map.of(
        "expectedGateRevision", paused.at("/gate/revision").asLong(), "runSpecFingerprint", fingerprint), 200);
    assertEquals("RUNNING", resumed.at("/gate/mode").asText());
    assertEquals(scope, resumed.at("/gate/runScope").asText());
    assertEquals(before.at("/gate/sessionId"), resumed.at("/gate/sessionId"));
    assertEquals(before.required("assignments"), resumed.required("assignments"));
    return Map.of("cutMillis", cutMillis, "validityMillis", validityMillis, "elapsedMillis", elapsedMillis,
        "paused", paused, "resumed", resumed, "unchangedIntervals", priorIntervals, "inputDuringPause", scheduled,
        "sourceRejected", sourceRejected, "advanceRejected", advanceRejected);
  }

  private void finishAfterBoundedFixture(String execution, String user, String scope, String operation, int packageCount,
      ReplacementWorker replacement, Map<String, Object> facts) throws Exception {
    if (replacement == null) {
      facts.put("completion", finishBoundedFixtureRun(execution, user, scope, facts));
    } else {
      // 强杀旧进程足以注入故障，无法代替旧会话的资源关闭凭证。
      var held = call("POST", execution + "/finish", user, null, 200);
      assertEquals(scope, held.required("runScope").asText());
      assertEquals("FINISHED_HELD", held.required("phase").asText());
      assertEquals("TIME_WORKER_RELEASE_UNPROVEN", held.required("reason").asText());
      assertEquals(held, call("POST", execution + "/finish", user, null, 200));
      facts.put("completion", held);
      facts.put("heldResources", retirementFacts(operation, packageCount));
    }
  }

  private static Map<String, Object> retirementFacts(String operation, int packageCount) throws Exception {
    try (var connection = evidenceConnection();
        var retired = connection.prepareStatement(
            "SELECT COUNT(*) FROM task_time_worker_retirement WHERE operation_id=? AND released=FALSE");
        var references = connection.prepareStatement(
            "SELECT COUNT(*) FROM task_run_package_reference WHERE operation_id=? AND state='ACQUIRED'");
        var worker = connection.prepareStatement(
            "SELECT state FROM task_worker_preparation WHERE operation_id=?")) {
      connection.setReadOnly(true);
      retired.setString(1, operation);
      references.setString(1, operation);
      worker.setString(1, operation);
      try (var retirements = retired.executeQuery(); var uses = references.executeQuery(); var current = worker.executeQuery()) {
        assertTrue(retirements.next());
        assertEquals(1, retirements.getInt(1));
        assertTrue(uses.next());
        assertEquals(packageCount, uses.getInt(1));
        assertTrue(current.next());
        assertEquals("CLOSED", current.getString(1));
        assertFalse(current.next());
        return Map.of("unreleasedPreviousSessions", retirements.getInt(1),
            "protectedPackageReferences", uses.getInt(1), "replacementWorker", "CLOSED");
      }
    }
  }

  private ReplacementWorker boundedReplacement(Path root, Path evidence, String workerOrigin, Properties worker,
      String packageOrigin, String workerAccount, String workerToken, Path profile, List<Process> processes) {
    return () -> {
      Path replacement = Files.createDirectory(root.resolve("replacement-worker-material"));
      var settings = workerSettings(root, packageOrigin, workerAccount, workerToken, replacement, profile);
      settings.setProperty("gewu.time-execution.bounded-stages-enabled", "true");
      settings.setProperty("server.port", worker.getProperty("server.port"));
      Path recoveryEvidence = Files.createDirectory(evidence.resolve("worker-takeover"));
      assertEquals(workerOrigin, startApp("worker-service", root, recoveryEvidence, settings, processes));
    };
  }

  private JsonNode replaceBoundedWorker(String base, String execution, String user, String scope, Process originalWorker,
      ReplacementWorker replacement) throws Exception {
    var gate = call("GET", base + "/unit-authority", user, null, 200);
    originalWorker.destroyForcibly();
    assertTrue(originalWorker.waitFor(10, TimeUnit.SECONDS));
    replacement.start();

    String recoveryId = "bounded-takeover-" + UUID.randomUUID();
    var fenced = call("POST", execution + "/recoveries", user, Map.of("recoveryId", recoveryId,
        "expectedGateRevision", gate.at("/gate/revision").asLong()), 200);
    assertEquals("FENCED", fenced.required("state").asText(), fenced::toString);
    var active = call("POST", execution + "/recoveries/" + recoveryId + "/advance", user, null, 200);
    assertEquals("ACTIVE", active.required("state").asText(), active::toString);
    assertEquals(scope, active.required("runScope").asText());
    assertNotEquals(gate.at("/gate/sessionId"), call("GET", base + "/unit-authority", user, null, 200).at("/gate/sessionId"));
    return active;
  }

  private static String stageOf(Map<String, Object> facts, String node) {
    return capturedExecutionPlan(facts).stages().stream().filter(stage -> stage.nodeIds().contains(new Identity(node)))
        .findFirst().orElseThrow().stageId().value();
  }

  private static ExecutionPlan capturedExecutionPlan(Map<String, Object> facts) {
    var frozen = (Map<?, ?>) facts.get("frozenPlan");
    return ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(
        new PackageDigest(frozen.get("digest").toString()), frozen.get("payload").toString()));
  }

  private ExecutionFrame advanceUntilConfirmedFrame(String execution, String user, String scope, String operation,
      String stage, java.util.function.Predicate<ExecutionFrame> matches) throws Exception {
    for (int rounds = 0; rounds < 160; rounds++) {
      var next = call("POST", execution + "/next", user, null, 200);
      String state = next.required("state").asText();
      if ("SOURCE_PROGRESS_SETTLED".equals(state)) continue;
      assertTrue(Set.of("COMMITTED", "AWAITING_CONFIRMATION").contains(state), next::toString);
      var binding = next.required("binding");
      var frame = next.at("/receipt/frame");
      assertEquals(scope, binding.at("/runScope/value").asText());
      var proof = Map.of("binding", binding, "frame", frame);
      assertTrue(call("POST", execution + "/confirm", user, proof, 200).required("recoveryConfirmed").asBoolean());
      if (!stage.equals(binding.at("/stageId/value").asText())) continue;

      var evidence = storedFrame(operation, frame.at("/digest/value").asText());
      if (matches.test(evidence)) return evidence;
    }
    throw new AssertionError("未到达指定的恢复确认切点");
  }

  private static long storedOutputCount(String operation, String stage, String kind) throws Exception {
    long count = 0;
    try (var connection = evidenceConnection();
        var statement = connection.prepareStatement(
            "SELECT payload FROM task_time_execution_frame WHERE operation_id=? AND stage_id=?")) {
      connection.setReadOnly(true);
      statement.setString(1, operation);
      statement.setString(2, stage);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          var frame = ExecutionTimeCodec.readFrame(rows.getString(1));
          count += frame.outputs().stream().filter(output -> output.kind() == ExecutionFrame.OutputKind.DATA)
              .map(output -> EVENTS.decode(output.eventPayload())).filter(record -> kind.equals(record.recordKind())).count();
        }
      }
    }
    return count;
  }

  private static ExecutionFrame storedFrame(String operation, String digest) throws Exception {
    try (var connection = evidenceConnection();
        var statement = connection.prepareStatement(
            "SELECT payload FROM task_time_execution_frame WHERE operation_id=? AND frame_digest=?")) {
      connection.setReadOnly(true);
      statement.setString(1, operation);
      statement.setString(2, digest);
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next(), "原执行帧应当可从事务库读取");
        var frame = ExecutionTimeCodec.readFrame(rows.getString(1));
        assertEquals(digest, frame.reference().digest().value());
        assertFalse(rows.next());
        return frame;
      }
    }
  }

  static String modeSnapshot(String id, String device, long at, boolean fault, boolean motor, int revision) {
    return modeSnapshot(id, device, at, fault, new BooleanValue(motor), revision);
  }

  private static String modeSnapshot(String id, String device, long at, boolean fault, PublicValue motor, int revision) {
    var key = new Identity(device);
    var fields = new HashMap<String, PublicValue>();
    fields.put("effectiveTime", absoluteTime(at));
    fields.put("fault", new BooleanValue(fault));
    if (motor != null) fields.put("motorOn", motor);
    return new EventRecordJsonCodec().encode(new EventRecord(new Identity(id),
        new OutputRecord("equipmentStatus", new TextValue(device), absoluteTime(at),
            new ObjectValue(fields), new Quality(Set.of("GOOD"), null, List.of()),
            new RecordChange.Upsert(key, new Revision(Integer.toString(revision)))), Map.of()));
  }

  private static List<List<?>> storedModeIntervals(String operation, Map<String, Object> facts) throws Exception {
    var frozen = (Map<?, ?>) facts.get("frozenPlan");
    var plan = ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(
        new PackageDigest(frozen.get("digest").toString()), frozen.get("payload").toString()));
    var exchange = plan.exchanges().stream().filter(edge -> IntervalCoverageContract.matchesMode(edge.edge().contract()))
        .findFirst().orElseThrow().exchangeId();
    var intervals = new ArrayList<List<?>>();
    try (var connection = evidenceConnection(); var query = connection.prepareStatement(
        "SELECT input_payload FROM task_stage_exchange_delivery WHERE operation_id=? AND exchange_id=? ORDER BY position")) {
      connection.setReadOnly(true);
      query.setString(1, operation);
      query.setString(2, exchange.value());
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          String payload = JSON.readTree(rows.getString(1)).path("eventPayload").asText("");
          if (payload.isEmpty()) continue;
          var entry = IntervalCoverageContract.readMode(EVENTS.decode(payload));
          if (entry instanceof IntervalCoverageContract.ModeInterval span) {
            intervals.add(List.of(span.start().instant().toEpochMilli(), span.end().instant().toEpochMilli(), span.mode().name()));
          }
        }
      }
    }
    return intervals;
  }

  private static void applyTerminalMigration() throws Exception {
    applyCalendarMigration("task_stage_terminal_publication", "V030__task_stage_terminal_publication.sql");
  }

  static void applyCalendarMigration(String table, String migration) throws Exception {
    try (var connection = evidenceConnection(); var reader = Files.newBufferedReader(SourcePolicy.root().resolve(
        "control-service/src/main/resources/db/migration/" + migration))) {
      assertEquals("gewu_it", connection.getCatalog());
      try (var tables = connection.getMetaData().getTables(connection.getCatalog(), null,
          table, new String[] {"TABLE"})) {
        while (tables.next()) {
          if (table.equals(tables.getString("TABLE_NAME"))) return;
        }
      }
      var runner = new org.apache.ibatis.jdbc.ScriptRunner(connection);
      runner.setLogWriter(null);
      runner.setErrorLogWriter(null);
      runner.setStopOnError(true);
      runner.runScript(reader);
    }
  }

  @Test void installedGridAlignmentSealsAllMembersBeforeBoundedCompletion() throws Exception {
    installedGridAlignment(false);
  }

  @Test void installedGridCancellationSettlesBothEndMarkers() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("wp15.templates"));
    installedGridAlignment(true);
  }

  @Test @Timeout(1200)
  void installedGridCanPrepareAndCloseOneStageOnASecondWorker() throws Exception {
    stageReplicaOnly = true;
    installedGridAlignment(false);
  }

  @Test @Timeout(1500)
  void installedGridMovesG1WhileG2KeepsSubmittingOnTheSameExchange() throws Exception {
    stageReplicaOnly = true;
    gridGroupMigration = true;
    installedGridAlignment(false);
  }

  @Test @Timeout(900)
  void installedDeviceStatisticsMovesD42BetweenTwoWorkers() throws Exception {
    String artifact = System.getProperty("wp16.point-operator");
    org.junit.jupiter.api.Assumptions.assumeTrue(artifact != null, "需要正式构建的点时间设备统计算子包");
    Path root = Files.createTempDirectory("gewu-unit-migration-");
    String evidencePrefix = crashDuringDeviceCut ? "device-fault-" : "device-migration-";
    Path evidence = Files.createDirectories(SourcePolicy.root().resolve("evidence/wp16/" + evidencePrefix + UUID.randomUUID()));
    var facts = new LinkedHashMap<String, Object>();
    var processes = new ArrayList<Process>();
    try {
      var business = new B1InstallationScenario(root, evidence, UUID.randomUUID().toString(),
          Files.readAllBytes(Path.of(artifact)));
      business.enableRunControl();
      business.enableRunObservation();
      String controlAccount = business.addAccount("control-runtime", true, "DELEGATE,RUN_CONTROL");
      String workerAccount = business.addAccount("sample-worker", true, "RUN_MATERIAL_READ");
      String workerToken = UUID.randomUUID().toString();
      String bridge = UUID.randomUUID().toString();
      String user = business.userToken();
      requirePreparedContinuousSchema(evidence);
      applyCalendarMigration("task_stage_replica", "V037__task_stage_replica.sql");
      applyCalendarMigration("task_unit_migration", "V038__task_unit_migration.sql");
      applyCalendarMigration("task_time_position_completion", "V039__task_time_position_completion.sql");

      String packages = startApp("package-service", root, evidence, packageSettings(root, business), processes);
      var workbench = workbenchSettings(root, business, business, bridge, "sample-out", null);
      var bindingFile = Path.of(workbench.getProperty("gewu.graph-workbench.profile-file"));
      var planning = (tools.jackson.databind.node.ObjectNode) JSON.readTree(Files.readString(bindingFile));
      var bindings = planning.putArray("bindings");
      for (String role : List.of("source", "operator", "sink")) {
        var binding = bindings.addObject().put("spaceId", business.space()).put("packageDigest", business.digest())
            .put("configJson", JSON.writeValueAsString(Map.of("role", role))).put("role", role.toUpperCase(Locale.ROOT));
        if (!"operator".equals(role)) binding.put("connectorDescriptorDigest", business.digest())
            .put("connectorProfile", "source".equals(role) ? "sample-in" : "sample-out");
        if ("source".equals(role)) binding.put("boundedSource", true);
      }
      Files.writeString(bindingFile, JSON.writeValueAsString(planning));
      workbench.setProperty("gewu.t02.proxy-file", save(root.resolve("proxy.properties"), properties(
          "package-service-url", packages, "service-bearer", business.serviceToken())).toString());
      String workbenchOrigin = startApp("workbench-service", root, evidence, workbench, processes);
      business.install(http, workbenchOrigin, facts);
      String generation = generation(packages, business);
      String graphRoot = graphPath(workbenchOrigin, business);
      String title = "D42 设备计数与最大值迁移";
      String graph = call("POST", graphRoot, user, Map.of("requestId", UUID.randomUUID().toString(), "title", title), 201)
          .required("graphId").asText();
      var nodes = List.of(node("source", business.digest(), "example.test.counter", generation, "{\"role\":\"source\"}"),
          node("statistics", business.digest(), "example.test.counter", generation, "{\"role\":\"operator\"}"),
          node("sink", business.digest(), "example.test.counter", generation, "{\"role\":\"sink\"}"));
      var edges = List.of(edge("source-to-statistics", "source", "statistics"), edge("statistics-to-sink", "statistics", "sink"));
      var graphic = Map.of("nodes", nodes, "edges", edges, "terminals", List.of());
      var commit = Map.<String, Object>of("saveId", UUID.randomUUID().toString(), "expectedRevision", "0",
          "title", title, "graphJson", JSON.writeValueAsString(graphic), "editorStateJson", "{}");
      assertEquals("COMMITTED", saveGraph(graphRoot + "/" + graph, user, facts, commit).required("phase").asText());
      var analysis = call("GET", graphRoot + "/" + graph, user, null, 200).required("analysis");
      facts.put("analysis", analysis);
      assertEquals("VALID", analysis.required("status").asText(), analysis::toString);

      Path profile = executionProfile(root, business.digest(), "sample-out");
      String first = startApp("worker-service", root, evidence, workerSettings(root, packages, workerAccount,
          workerToken, Files.createDirectory(root.resolve("first-material")), profile), processes);
      var firstProcess = processes.get(processes.size() - 1);
      var targetRoot = Files.createDirectory(root.resolve("second-worker"));
      var target = workerSettings(targetRoot, packages, workerAccount, workerToken,
          Files.createDirectory(targetRoot.resolve("material")), profile);
      Path targetRuntime = Path.of(target.getProperty("gewu.worker-preparation.runtime-file"));
      var local = new Properties();
      try (var reader = Files.newBufferedReader(targetRuntime)) { local.load(reader); }
      local.setProperty("worker.id", "statistics-worker-b");
      save(targetRuntime, local);
      String second = startApp("worker-service", targetRoot, Files.createDirectory(evidence.resolve("second-worker")),
          target, processes);
      facts.put("workerProcessIds", List.of(firstProcess.pid(), processes.get(processes.size() - 1).pid()));
      var control = controlSettings(root, packages, workbenchOrigin, first, bridge, controlAccount, workerToken, profile, null);
      control.setProperty("gewu.stage-placement.enabled", "true");
      control.setProperty("gewu.stage-placement.worker-origins[statistics-worker-b]", second);
      control.setProperty("gewu.stage-placement.worker-origins[period-worker]", first);
      if (crashDuringDeviceCut) control.setProperty("server.port", Integer.toString(port()));
      String origin = startApp("control-service", root, evidence, control, processes);
      var originalControl = processes.get(processes.size() - 1);
      String starts = origin + "/api/control/spaces/" + business.space() + "/sample-starts";
      String request = "d42-" + UUID.randomUUID();
      var run = submitBoundedFixtureRun(starts, user, request, graph, analysis.at("/plan/planFingerprint").asText(), facts);
      String scope = run.required("runScope").asText();
      facts.put("runScope", scope);
      facts.put("operationId", run.required("operationId").asText());
      String base = starts + "/" + request;
      String input = base + "/time-input";
      String execution = input + "/execution";
      var registration = registerMigrationFixture(input, user, Map.of("dependencies", wire("1"), "partitions",
          List.of(Map.of("id", "D42", "sourceEpoch", 1), Map.of("id", "D43", "sourceEpoch", 1)),
          "analysisRange", Map.of("startMillis", ORIGIN, "endMillis", ORIGIN + 10_000)), facts);
      var lanes = new TreeMap<String, String>();
      registration.required("lanes").forEach(lane -> lanes.put(lane.required("sourcePartition").asText(),
          lane.required("laneId").asText()));
      for (int attempt = 0; attempt < 8; attempt++) {
        var response = exchange("POST", base + "/prepare", user, null);
        assertTrue(Set.of(200, 202).contains(response.statusCode()), response::body);
        if (response.statusCode() == 200) break;
      }
      recordFrozenStagePlan(facts, 3, 2, 1);
      prepareAlarmWorker(base, user, scope, facts);
      call("POST", base + "/unit-authority", user, null, 200);
      var gate = call("POST", execution + "/activate", user, null, 200);
      assertEquals("RUNNING", gate.at("/gate/mode").asText());
      var counter = new HashMap<String, Integer>();
      for (int value : List.of(10, 7, 15)) statisticsInput(input, user, lanes, counter, "D42", value);
      drainAlarm(execution, user, scope);
      statisticsInput(input, user, lanes, counter, "D43", 5);
      drainAlarm(execution, user, scope);
      String stage = stageOf(facts, "statistics");
      var initial = call("GET", base + "/unit-authority", user, null, 200);
      var device = new PublicValue.TextValue("D42");
      var workingUnit = io.gewu.platform.plan.InitialUnitPreparation.Unit.keyed(scope, run.required("runId").asText(),
          stage, "OPERATOR", gate.at("/gate/workerId").asText(), gate.at("/gate/sessionId").asText(), "devices",
          io.gewu.platform.plan.SampleState.key("devices", device)).unitId();
      assertTrue(initial.required("assignments").valueStream().anyMatch(owner -> workingUnit.equals(owner.path("unitId").asText())));
      String placement = "statistics-secondary";
      var replica = call("POST", base + "/stages/" + stage + "/replicas/" + placement, user,
          Map.of("workerId", "statistics-worker-b"), 200);
      assertEquals("READY", replica.path("state").asText());
      String migration = base + "/unit-migrations/" + UUID.randomUUID();
      call("POST", migration, user, Map.of("stageId", stage, "unitId", workingUnit, "targetPlacementId", placement,
          "expectedOwnerEpoch", 1), 200);
      assertEquals("PRECOPY", call("POST", migration + "/copy", user, null, 200).path("state").asText());
      var frozen = call("POST", migration + "/freeze", user, null, 200);
      assertEquals("FROZEN", frozen.path("state").asText());
      long freezeObservedAt = System.nanoTime();
      facts.put("frozen", frozen);
      statisticsInput(input, user, lanes, counter, "D42", 12);
      // 同一来源 Lane 的后继属于另一设备。设备归属取自事件的业务键。
      statisticsInput(input, user, lanes, counter, "D42", "D43", 8);
      drainAlarm(execution, user, scope);
      assertStatistics(results(execution, user, scope), "D42", List.of(10, 10, 15));
      assertStatistics(results(execution, user, scope), "D43", List.of(5, 8));
      statisticsInput(input, user, lanes, counter, "D42", 22);
      long signalAt = 0;
      if (crashDuringDeviceCut) {
        signalAt = System.nanoTime();
        firstProcess.destroyForcibly();
        originalControl.destroyForcibly();
        assertTrue(firstProcess.waitFor(20, TimeUnit.SECONDS));
        assertTrue(originalControl.waitFor(20, TimeUnit.SECONDS));
        assertNotEquals(0, firstProcess.exitValue());
        assertEquals(origin, startApp("control-service", root, evidence, control, processes));
        facts.put("stoppedProcesses", List.of(firstProcess.pid(), originalControl.pid()));
        facts.put("replacementControlProcess", processes.get(processes.size() - 1).pid());
        var original = readAfterControlRestart(migration, user, "UNIT_MIGRATION_RESULT_UNKNOWN", facts);
        assertEquals(frozen, original, "重启后取得原切点及复制证明");
      }

      var moved = call("POST", migration + "/switch", user, null, 200);
      assertEquals("SWITCHED", moved.path("state").asText());
      assertEquals(moved, call("GET", migration, user, null, 200));
      var current = call("GET", base + "/unit-authority", user, null, 200);
      var owner = current.required("assignments").valueStream().filter(item -> workingUnit.equals(item.path("unitId").asText()))
          .findFirst().orElseThrow();
      assertEquals(2, owner.path("ownerEpoch").asLong());
      assertEquals(replica.path("sessionId"), owner.path("sessionId"));
      assertEquals(initial.required("assignments").valueStream().filter(item -> !workingUnit.equals(item.path("unitId").asText())).toList(),
          current.required("assignments").valueStream().filter(item -> !workingUnit.equals(item.path("unitId").asText())).toList());
      var committed = call("POST", execution + "/next", user, null, 200);
      assertEquals("COMMITTED", committed.path("state").asText());
      assertEquals(workingUnit, committed.requiredAt("/binding/unitId/value").asText());
      assertEquals(2, committed.at("/binding/ownerEpoch").asLong());
      facts.put("freezeObservedToFirstCommitMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - freezeObservedAt));
      if (crashDuringDeviceCut) {
        facts.put("faultSignalToFirstCommitMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - signalAt));
      }
      var proof = Map.of("binding", committed.required("binding"), "frame", committed.at("/receipt/frame"));
      assertTrue(call("POST", execution + "/confirm", user, proof, 200).required("recoveryConfirmed").asBoolean());
      capture(execution, user, proof);
      drainAlarm(execution, user, scope);
      var output = results(execution, user, scope);
      assertStatistics(output, "D42", List.of(10, 10, 15, 15, 22));
      assertStatistics(output, "D43", List.of(5, 8));
      facts.put("freezeObservedToBacklogCapturedMillis",
          TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - freezeObservedAt));
      facts.put("switched", moved);
      facts.put("ownersAfter", current);
      facts.put("results", output);
      if (Boolean.getBoolean("wp16.scale-in") && !crashDuringDeviceCut) {
        String stageReplica = base + "/stages/" + stage + "/replicas/" + placement;
        assertEquals("DRAINING", call("POST", stageReplica + "/drain", user, null, 200).path("state").asText());
        expectCode(call("POST", stageReplica + "/close", user, null, 409), "STAGE_REPLICA_UNITS_STILL_ASSIGNED");
        statisticsInput(input, user, lanes, counter, "D42", 19);
        drainAlarm(execution, user, scope);
        assertStatistics(results(execution, user, scope), "D42", List.of(10, 10, 15, 15, 22, 22));

        String moveBack = base + "/unit-migrations/" + UUID.randomUUID();
        call("POST", moveBack, user, Map.of("stageId", stage, "unitId", workingUnit, "targetPlacementId", "initial",
            "expectedOwnerEpoch", 2), 200);
        call("POST", moveBack + "/copy", user, null, 200);
        var returned = call("POST", moveBack + "/cutover", user, null, 200);
        assertEquals("SWITCHED", returned.path("state").asText());
        facts.put("normalFreezeToAssignmentMillis",
            returned.required("switchedAtMillis").asLong() - returned.required("frozenAtMillis").asLong());
        var closed = call("POST", stageReplica + "/close", user, null, 200);
        assertEquals("CLOSED", closed.path("state").asText());
        statisticsInput(input, user, lanes, counter, "D42", 25);
        drainAlarm(execution, user, scope);
        var afterScaleIn = results(execution, user, scope);
        assertStatistics(afterScaleIn, "D42", List.of(10, 10, 15, 15, 22, 22, 25));
        assertStatistics(afterScaleIn, "D43", List.of(5, 8));
        facts.put("returned", returned);
        facts.put("releasedReplica", closed);
        facts.put("afterScaleIn", afterScaleIn);
      }
      var stop = Map.of("expectedGateRevision", gate.at("/gate/revision").asLong(), "runSpecFingerprint",
          output.required("runSpecFingerprint").asText());
      if (crashDuringDeviceCut) {
        var held = exchange("POST", execution + "/stop", user, stop);
        assertEquals(503, held.statusCode(), held::body);
        var retained = readAfterControlRestart(base, user, "START_RESULT_UNKNOWN", facts);
        assertEquals("STOPPING", retained.path("phase").asText());
        assertEquals("CLOSED", call("GET", base + "/stages/" + stage + "/replicas/" + placement, user, null, 200).path("state").asText());
        try (var connection = evidenceConnection()) {
          connection.setReadOnly(true);
          var references = column(connection, "SELECT state FROM task_run_package_reference WHERE operation_id=?",
              run.required("operationId").asText());
          assertEquals(List.of("ACQUIRED"), references);
          facts.put("referencesAfterUnknownClose", references);
        }
        facts.put("stopWithAbsentOriginalWorker", JSON.readTree(held.body()));
        facts.put("retainedOriginalRun", retained);
        assertStatistics(results(execution, user, scope), "D42", List.of(10, 10, 15, 15, 22));
        return;
      }
      assertEquals("STOPPED", call("POST", execution + "/stop", user, stop, 200).path("phase").asText());
      assertEquals("CLOSED", call("GET", base + "/stages/" + stage + "/replicas/" + placement, user, null, 200).path("state").asText());
    } finally {
      for (int i = processes.size() - 1; i >= 0; i--) stop(processes.get(i));
      Files.writeString(evidence.resolve("device-migration-facts.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(facts));
      scrubPrivateSettings(root);
    }
  }

  private JsonNode readAfterControlRestart(String uri, String actor, String retryCode, Map<String,Object> facts) throws Exception {
    var statuses = new ArrayList<Integer>();
    for (int attempt = 0; attempt < 4; attempt++) {
      var response = exchange("GET", uri, actor, null);
      statuses.add(response.statusCode());
      if (response.statusCode() == 200) {
        facts.put("originalReadAfterRestart-" + retryCode, statuses);
        return JSON.readTree(response.body());
      }
      assertEquals(503, response.statusCode(), response::body);
      assertEquals(retryCode, JSON.readTree(response.body()).path("code").asText());
      Thread.sleep(300L * (attempt + 1));
    }
    facts.put("originalReadAfterRestart-" + retryCode, statuses);
    throw new AssertionError("连接恢复后仍无法查询原控制责任");
  }

  @Test @Timeout(900)
  void acceptedDeviceInputSurvivesOldWorkerAndCoordinatorExitAtTheCut() throws Exception {
    crashDuringDeviceCut = true;
    installedDeviceStatisticsMovesD42BetweenTwoWorkers();
  }

  private void statisticsInput(String input, String user, Map<String, String> lanes, Map<String, Integer> counter,
      String device, int value) throws Exception {
    statisticsInput(input, user, lanes, counter, device, device, value);
  }

  private JsonNode registerMigrationFixture(String uri, String actor, Map<String, Object> command,
      Map<String, Object> facts) throws Exception {
    var response = exchange("POST", uri, actor, command);
    var lookupCodes = new ArrayList<Integer>();
    for (int attempt = 0; attempt < 3 && response.statusCode() == 503; attempt++) {
      String reason = JSON.readTree(response.body()).path("code").asText();
      if (!Set.of("START_UPSTREAM_RESULT_UNKNOWN", "TIME_INPUT_RESULT_UNKNOWN", "START_RESULT_UNKNOWN").contains(reason)) break;

      var original = exchange("GET", uri, actor, null);
      lookupCodes.add(original.statusCode());
      if (original.statusCode() == 200) {
        response = original;
        break;
      }
      if (original.statusCode() != 404 && original.statusCode() != 503) break;
      if (original.statusCode() == 404) response = exchange("POST", uri, actor, command);
    }
    facts.put("registrationLookupStatuses", lookupCodes);
    assertEquals(200, response.statusCode(), response::body);
    return JSON.readTree(response.body());
  }

  private void statisticsInput(String input, String user, Map<String, String> lanes, Map<String, Integer> counter,
      String partition, String device, int value) throws Exception {
    int ordinal = counter.getOrDefault(partition, 0) + 1;
    String id = "statistics-" + partition + "-" + device + "-" + ordinal;
    var payload = event(id, device, ordinal * 1000L, BigDecimal.valueOf(value), "ORIGINAL_VALID");
    call("POST", input + "/records", user, gridEnvelope(lanes, counter, partition, "DATA", id, null, payload), 200);
  }

  private static void assertStatistics(JsonNode output, String device, List<Integer> maxima) {
    var exact = new TreeMap<Long, Integer>();
    var observed = new HashSet<String>();
    for (var effect : output.required("effects")) {
      assertTrue(observed.add(effect.required("effectId").asText()), "效果不得重复");
      var record = EVENTS.decode(effect.required("eventPayload").asText());
      if (!new PublicValue.TextValue(device).equals(record.entityKey())) continue;
      var count = (PublicValue.Int64Value) record.payload().values().get("count");
      var max = (PublicValue.DecimalValue) record.payload().values().get("max");
      assertNull(exact.put(count.value(), max.value().intValueExact()));
    }
    assertEquals(java.util.stream.LongStream.rangeClosed(1, maxima.size()).boxed().toList(), List.copyOf(exact.keySet()));
    assertEquals(maxima, List.copyOf(exact.values()));
  }

  private void installedGridAlignment(boolean cancelAfterEnd) throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("wp11.grid"));
    var names = List.of("grid-measurement-source", "grid-sample", "grid-gap-fill", "grid-relation", "grid-aligned-join",
        "grid-temperature-metric", "grid-metric-capture");
    var fixtureFile = Path.of(System.getProperty("wp11.fixture", SourcePolicy.root().resolve(
        "evidence/s3/qa-wp11-wp13-prep-20261204/三模板固定夹具.json").toString()));
    var fixture = JSON.readTree(Files.readString(fixtureFile)).required("WP11");
    boolean exactAge = Boolean.getBoolean("wp11.exact-anchor-age");
    JsonNode ageVariant = exactAge ? fixture.required("variants").valueStream()
        .filter(item -> "anchorExactly15".equals(item.required("id").asText())).findFirst().orElseThrow() : null;
    var gridOverride = exactAge ? ageVariant.required("gridOverride") : null;
    long end = ORIGIN + (exactAge ? gridOverride.required("end").asLong() : 40_000);
    long step = exactAge ? gridOverride.required("step").asLong() : 10_000;
    String gridId = exactAge ? gridOverride.required("gridId").asText() : "qa-grid-10s";
    String profileId = "grid-alignment-event-time-ms-v1";
    var common = Map.<String, Object>of("gridId", gridId, "originMillis", ORIGIN, "stepMillis", step,
        "startMillis", ORIGIN, "endMillis", end, "relationId", "rel-a");
    var gap = new LinkedHashMap<>(common);
    gap.put("maxAnchorAgeMillis", 15_000);
    boolean mismatchedGrid = Boolean.getBoolean("wp11.planning-mismatches");
    var wrongConfigurations = mismatchedGrid ? gridPlanningMismatches(fixture, gap, step) : Map.<String, String>of();
    String grid = JSON.writeValueAsString(common);
    var configs = List.of("{}", grid, JSON.writeValueAsString(gap), grid, grid, "{\"allowSynthetic\":true}", "{}");
    String priorFile = System.getProperty("wp11.catalog-proof");
    JsonNode prior = priorFile == null ? null : JSON.readTree(Files.readString(Path.of(priorFile)));
    String fixtureId = UUID.randomUUID().toString();
    String organization = prior == null ? fixtureId : fixtureOrganization(prior, names.get(0));
    Path root = Files.createTempDirectory("gewu-grid-alignment-");
    String evidencePrefix = gridGroupMigration ? "evidence/wp16/group-migration-"
        : stageReplicaOnly ? "evidence/wp16/stage-placement-" : "evidence/wp11/full-app-";
    Path evidence = Files.createDirectories(SourcePolicy.root().resolve(evidencePrefix + fixtureId));
    Path packages = Path.of(required("wp11.operator-dir"));
    var business = new B1InstallationScenario(root, Files.createDirectory(evidence.resolve(names.get(0))),
        organization, Files.readAllBytes(packages.resolve("gewu-" + names.get(0) + ".zip")));
    var fixtures = new ArrayList<B1InstallationScenario>();
    fixtures.add(business);
    for (String name : names.subList(1, names.size())) {
      var existing = new HashSet<String>();
      fixtures.forEach(item -> existing.add(item.digest()));
      fixtures.add(business.trustReplacement(Files.createDirectory(evidence.resolve(name)),
          Files.readAllBytes(packages.resolve("gewu-" + name + ".zip")), existing));
    }
    business.enableRunControl();
    business.enableRunObservation();
    String controlAccount = business.addAccount("control-runtime", true, "DELEGATE,RUN_CONTROL");
    String workerAccount = business.addAccount("sample-worker", true, "RUN_MATERIAL_READ");
    String bridge = UUID.randomUUID().toString();
    String workerToken = UUID.randomUUID().toString();
    var packageConfig = packageSettings(root, business);
    var workbenchConfig = workbenchSettings(root, business, business, bridge, "sample-out", null);
    if (Boolean.getBoolean("wp11.planning-timing")) {
      workbenchConfig.setProperty("logging.level.io.gewu.platform.workbench.graph.client.HttpPackagePlanningClient", "DEBUG");
    }
    var graphBudget = Long.getLong("wp11.planning-budget-millis");
    if (graphBudget != null) {
      workbenchConfig.setProperty("gewu.graph-workbench.planning-budget-millis", graphBudget.toString());
    }
    configureGridFixture(workbenchConfig, business, fixtures, configs, profileId, wrongConfigurations.values(), gridGroupMigration);
    configureDebugTemplate(business, workbenchConfig);
    requirePreparedContinuousSchema(evidence);
    prepareStageExchangeSchema();
    applyTerminalMigration();
    if (stageReplicaOnly) {
      applyCalendarMigration("task_stage_replica", "V037__task_stage_replica.sql");
      applyCalendarMigration("task_unit_migration", "V038__task_unit_migration.sql");
      applyCalendarMigration("task_time_position_completion", "V039__task_time_position_completion.sql");
    }

    var processes = new ArrayList<Process>();
    var facts = new LinkedHashMap<String, Object>();
    try {
      String packageOrigin = startApp("package-service", root, evidence, packageConfig, processes);
      Path proxy = save(root.resolve("proxy.properties"), properties("package-service-url", packageOrigin,
          "service-bearer", business.serviceToken()));
      workbenchConfig.setProperty("gewu.t02.proxy-file", proxy.toString());
      String workbenchOrigin = startApp("workbench-service", root, evidence, workbenchConfig, processes);
      var nodes = new ArrayList<Map<String, String>>();
      var edges = new ArrayList<Map<String, Object>>();
      for (int index = 0; index < fixtures.size(); index++) {
        var operatorPackage = fixtures.get(index);
        var type = names.get(index);
        facts.put(type, requireFixturePackage(operatorPackage, packageOrigin, workbenchOrigin, prior, type));
        nodes.add(node(type, operatorPackage.digest(), "gewu.industrial." + type, generation(packageOrigin, operatorPackage),
            configs.get(index)));
        if (index > 0) edges.add(edge("grid-route-" + index, names.get(index - 1), type));
      }

      String user = business.userToken();
      String title = "多频率网格对齐与显式补齐";
      String graphRoot = graphPath(workbenchOrigin, business);
      if (prior != null) facts.put("previousInstallationEvidence", Path.of(priorFile).getParent().getFileName().toString());
      String graph = null;
      JsonNode analysis;
      boolean reuseGraph = Boolean.getBoolean("wp11.reuse-graph");
      var debugGraph = savedDebugGraph("wp11", graphRoot, user, prior);
      boolean resumeSave = Boolean.getBoolean("wp11.resume-save");
      boolean proxySaveTimeout = Boolean.getBoolean("wp11.proxy-save-timeout");
      assertFalse(exactAge && reuseGraph, "5 秒边界夹具使用独立编排配置");
      assertFalse(mismatchedGrid && (reuseGraph || exactAge), "网格准入反例使用新建的标准 10 秒图");
      assertFalse(resumeSave && (reuseGraph || exactAge || mismatchedGrid), "保存接续使用原 10 秒图及原操作");
      assertFalse(proxySaveTimeout && !resumeSave, "代理故障验收需要该测试空间自己的已提交网格图");
      if (debugGraph != null) {
        graph = debugGraph;
        analysis = call("GET",graphRoot+"/"+graph,user,null,200).required("analysis");
      } else if (reuseGraph) {
        assertNotNull(prior, "saved graph reuse requires previous live planning proof");
        analysis = prior.required("analysis");
      } else if (resumeSave) {
        assertNotNull(prior, "保存接续需要原结果未知批次的请求身份");
        String saveId = prior.has("resumedSave") ? prior.at("/resumedSave/saveId").asText()
            : prior.required("retriedInitialSaveId").asText();
        var recovered = resumeGridSave(graphRoot, user, saveId, facts);
        graph = recovered.required("graphId").asText();
        analysis = call("GET", graphRoot + "/" + graph, user, null, 200).required("analysis");
      } else {
        var created = call("POST", graphRoot, user, Map.of("requestId", UUID.randomUUID().toString(), "title", title), 201);
        graph = created.required("graphId").asText();
        String graphUrl = graphRoot + "/" + graph;
        var graphic = Map.of("nodes", nodes, "edges", edges, "terminals", List.of());
        var command = Map.<String, Object>of("saveId", UUID.randomUUID().toString(), "expectedRevision", "0",
            "title", title, "graphJson", JSON.writeValueAsString(graphic), "editorStateJson", "{}");
        try {
          var saved = saveGraph(graphUrl, user, facts, command);
          assertEquals("COMMITTED", saved.required("phase").asText());
        } catch (AssertionError failure) {
          String reason = String.valueOf(failure.getMessage());
          if (reason.contains("GRAPH_ANALYSIS_UNAVAILABLE") || reason.contains("GRAPH_CONFIGURATION_NOT_ADMITTED")) {
            var preview = exchange("POST", graphUrl + "/plan-preview", user, command);
            facts.put("plannerDiagnostic", JSON.readTree(preview.body()));
          }
          throw failure;
        }
        analysis = call("GET", graphUrl, user, null, 200).required("analysis");
      }
      facts.put("analysis", analysis);
      assertEquals("VALID", analysis.required("status").asText(), analysis::toString);
      if (proxySaveTimeout) {
        verifyGridSaveThroughProxy(root, evidence, workbenchOrigin, packageOrigin, business, graph, facts);
        return;
      }
      if (mismatchedGrid) {
        var denials = verifyStagePlanningMismatches(graphRoot + "/" + graph, user, title, nodes, edges, List.of(),
            "grid-gap-fill", "GRID_STAGE_CONFIGURATION_MISMATCH", wrongConfigurations);
        facts.put("planningMismatches", denials);
        return;
      }

      Path executionProfile = Files.writeString(root.resolve("grid-execution-profile.json"), JSON.writeValueAsString(Map.of(
          "finiteSources", List.of(connector("sample-in", fixtures.get(0).digest())),
          "captureSinks", List.of(connector("sample-out", fixtures.get(fixtures.size() - 1).digest())),
          "timeProfiles", List.of(wire(profileId)), "orderingProfiles", List.of(wire("ordered")),
          "publicationProfiles", List.of(wire("append")), "resourceClasses", List.of(wire("default")))));
      var worker = workerSettings(root, packageOrigin, workerAccount, workerToken,
          Files.createDirectory(root.resolve("worker-material")), executionProfile);
      worker.setProperty("gewu.time-execution.bounded-stages-enabled", "true");
      boolean faultTest = Boolean.getBoolean("wp11.worker-takeover");
      if (faultTest) worker.setProperty("server.port", Integer.toString(continuousPort()));
      String workerOrigin = startApp("worker-service", root, evidence, worker, processes);
      Process originalWorker = processes.get(processes.size() - 1);
      var replacement = faultTest ? boundedReplacement(root, evidence, workerOrigin, worker, packageOrigin,
          workerAccount, workerToken, executionProfile, processes) : null;
      var control = controlSettings(root, packageOrigin, workbenchOrigin, workerOrigin, bridge, controlAccount, workerToken,
          executionProfile, null);
      control.setProperty("gewu.time-execution.bounded-stages-enabled", "true");
      if (stageReplicaOnly) {
        var targetRoot = Files.createDirectory(root.resolve("second-worker"));
        var targetEvidence = Files.createDirectory(evidence.resolve("second-worker"));
        var target = workerSettings(targetRoot, packageOrigin, workerAccount, workerToken,
            Files.createDirectory(targetRoot.resolve("package-workspace")), executionProfile);
        target.setProperty("gewu.time-execution.bounded-stages-enabled", "true");
        Path targetRuntime = Path.of(target.getProperty("gewu.worker-preparation.runtime-file"));
        var local = new Properties();
        try (var reader = Files.newBufferedReader(targetRuntime)) { local.load(reader); }
        local.setProperty("worker.id", "grid-worker-b");
        save(targetRuntime, local);
        String targetOrigin = startApp("worker-service", targetRoot, targetEvidence, target, processes);
        long targetPid = processes.get(processes.size() - 1).pid();
        assertNotEquals(originalWorker.pid(), targetPid);
        facts.put("workerProcessIds", List.of(originalWorker.pid(), targetPid));
        control.setProperty("gewu.stage-placement.enabled", "true");
        control.setProperty("gewu.stage-placement.worker-origins[grid-worker-b]", targetOrigin);
      }
      Path runtimePath = Path.of(control.getProperty("gewu.run-start.runtime-file"));
      var runtime = new Properties();
      try (var reader = Files.newBufferedReader(runtimePath)) { runtime.load(reader); }
      runtime.setProperty("sample.result-fields", "entityKey,eventTime,quality,recordKind,change,trace.trigger,"
          + "payload.gridTime,payload.meanTemperature,payload.syntheticMembers,payload.expectedMembers,payload.unavailableReason");
      save(runtimePath, runtime);
      if (debugProbe != null) debugProbe.configureControl(control);
      String controlOrigin = startApp("control-service", root, evidence, control, processes);

      if (reuseGraph) {
        var first = prior.required("main");
        String original = controlOrigin + "/api/control/spaces/" + business.space() + "/sample-starts/"
            + first.required("startRequestId").asText();
        var persisted = call("GET", original, user, null, 200);
        assertEquals(first.required("runScope").asText(), persisted.required("runScope").asText());
        graph = persisted.required("graphId").asText();
        assertEquals(analysis, call("GET", graphRoot + "/" + graph, user, null, 200).required("analysis"));
      }
      String fingerprint = analysis.at("/plan/planFingerprint").asText();
      if (debugProbe != null) {
        if (cancelAfterEnd) {
          debugProbe.verifyTwoLaneCancellation(this,workbenchOrigin,business,graph,fingerprint);
        } else {
          debugProbe.verify(this,workbenchOrigin,business,graph,fingerprint,"grid",DebugIndustrialFixtures.grid(),4);
        }
        return;
      }
      if (Boolean.getBoolean("wp11.sdk-mismatch")) {
        assertTrue(reuseGraph, "SDK 失配用原已保存并运行过的规则验证");
        verifyGridSdkMismatch(controlOrigin, business, graph, fingerprint, facts);
        return;
      }
      boolean missingOnly = Boolean.getBoolean("wp11.missing-only");
      boolean qualityBoundaries = Boolean.getBoolean("wp11.quality-boundaries");
      boolean finiteEnd = Boolean.getBoolean("wp11.out-of-order-end");
      boolean sameTime = Boolean.getBoolean("wp11.same-time-order");
      if (sameTime) {
        assertFalse(faultTest || missingOnly || qualityBoundaries || finiteEnd || exactAge
            || Boolean.getBoolean("wp11.empty-finite-end"), "同刻裁决使用独立的 10 秒网格和有界输入");
        var runFacts = new LinkedHashMap<String, Object>();
        facts.put("sameTimeOrder", runFacts);
        verifyGridRun(controlOrigin, business, graph, fingerprint, end, step, fixture, gridSameTimeVariant(fixture), false,
            runFacts, originalWorker, null);
        return;
      }
      if (Boolean.getBoolean("wp11.empty-finite-end")) {
        assertNotNull(replacement, "双空来源验收需要在首个 END 后更换 Worker");
        assertFalse(missingOnly || qualityBoundaries || finiteEnd || exactAge, "双空来源使用独立的 10 秒网格夹具");
        var runFacts = new LinkedHashMap<String, Object>();
        facts.put("emptyInputWithWorkerTakeover", runFacts);
        var noSamples = JSON.readTree("""
            {"samples":[],"deliveryOrder":[]}
            """);
        verifyGridRun(controlOrigin, business, graph, fingerprint, end, step, fixture, noSamples, false,
            runFacts, originalWorker, replacement);
        return;
      }
      assertFalse(faultTest && missingOnly, "恢复锚点需要一条已经接纳的 D2 真值");
      assertFalse(exactAge && (faultTest || missingOnly), "锚点年龄验证使用固定缺失成员与正常退出路径");
      assertFalse((qualityBoundaries || finiteEnd) && (faultTest || missingOnly || exactAge), "固定变体使用自己的 10 秒输入");
      assertFalse(qualityBoundaries && finiteEnd, "两组网格边界单独复测");
      if (qualityBoundaries || finiteEnd) {
        for (String id : finiteEnd ? List.of("outOfOrderAndFiniteEnd") : List.of("offGridAndBadAreNotAnchors", "lateAfterSealedSlot")) {
          var variant = fixture.required("variants").valueStream()
              .filter(item -> id.equals(item.required("id").asText())).findFirst().orElseThrow();
          var runFacts = new LinkedHashMap<String, Object>();
          facts.put(id, runFacts);
          verifyGridRun(controlOrigin, business, graph, fingerprint, end, step, fixture, variant, false,
              runFacts, originalWorker, null);
        }
        return;
      }
      if (exactAge) facts.put("gridOverride", gridOverride);
      for (boolean neverReported : faultTest || exactAge || stageReplicaOnly ? List.of(false)
          : missingOnly ? List.of(true) : List.of(false, true)) {
        var runFacts = new LinkedHashMap<String, Object>();
        String scenario = exactAge ? "anchorExactly15" : faultTest ? "restoreAfterAnchorBeforeGroupSlot"
            : neverReported ? "memberNeverReports" : "main";
        facts.put(scenario, runFacts);
        verifyGridRun(controlOrigin, business, graph, fingerprint, end, step, fixture, ageVariant, neverReported,
            runFacts, originalWorker, replacement);
        if (Boolean.getBoolean("wp11.browser") && !neverReported) {
          var rows = new ArrayList<Map<String, Object>>();
          for (var captured : ((JsonNode) runFacts.get("results")).required("effects")) {
            var record = EVENTS.decode(captured.required("eventPayload").asText());
            var fields = record.payload().values();
            Map<String, String> displayedFields;
            String absent;
            if (fields.get("meanTemperature") instanceof DecimalValue decimal) {
              var synthetic = (Int32Value) fields.get("syntheticMembers");
              String share = synthetic.value() == 0 ? "0%" : "50%";
              displayedFields = Map.of("平均温度（℃）", decimal.value().toPlainString(), "合成比例", share);
              absent = "不可用原因";
            } else {
              displayedFields = Map.of("平均温度（℃）", "未知", "不可用原因", "成员缺失");
              absent = "合成比例";
            }
            rows.add(Map.of("effectId", captured.required("effectId").asText(), "text", List.of("G1", "机组对齐指标"),
                "fields", displayedFields, "absentText", List.of(absent)));
          }
          witnessIndustrialTemplate(root, evidence, workbenchOrigin, packageOrigin, controlOrigin, business, runFacts, rows);
        }
      }
      if (!missingOnly && !faultTest && !exactAge && !stageReplicaOnly) {
        assertNotEquals(((Map<?, ?>) facts.get("main")).get("runScope"),
            ((Map<?, ?>) facts.get("memberNeverReports")).get("runScope"));
      }
    } finally {
      Files.writeString(evidence.resolve("grid-alignment-facts.json"), JSON.writeValueAsString(facts));
      for (int index = processes.size() - 1; index >= 0; index--) {
        var process = processes.get(index);
        process.destroy();
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly();
      }
      scrubPrivateSettings(root);
    }
  }

  private void verifyGridSdkMismatch(String control, B1InstallationScenario business, String graph, String fingerprint,
      Map<String, Object> facts) throws Exception {
    String user = business.userToken();
    String request = "grid-sdk-" + UUID.randomUUID();
    String starts = control + "/api/control/spaces/" + business.space() + "/sample-starts";
    var run = submitBoundedFixtureRun(starts, user, request, graph, fingerprint, facts);
    facts.put("sdkMismatchRun", run);
    String operation = run.required("operationId").asText();
    String base = starts + "/" + request;
    try {
      var stages = new ArrayList<String>();
      facts.put("preparationPhases", stages);
      for (int i = 0; i < 7; i++) {
        var response = exchange("POST", base + "/prepare", user, null);
        assertTrue(Set.of(200, 202).contains(response.statusCode()), response::body);
        stages.add(JSON.readTree(response.body()).required("phase").asText());
        if (response.statusCode() == 200) break;
      }
      assertEquals("PREPARED", stages.get(stages.size() - 1));

      var response = exchange("POST", base + "/worker-preparation", user, null);
      var problem = JSON.readTree(response.body());
      facts.put("workerPreparationRejection", problem);
      assertEquals(409, response.statusCode(), response::body);
      expectCode(problem, "RUN_PACKAGE_SDK_MISMATCH");
      var current = call("GET", base, user, null, 200);
      assertEquals(run.required("runScope"), current.required("runScope"));
      assertEquals("PREPARED", current.required("phase").asText());
      facts.put("sourceRunAfterRejection", current);
    } finally {
      // 只关闭本试件创建的运行。算子包和原图引用仍由其原用途持有。
      var cancellations = new ArrayList<String>();
      facts.put("cancellationPhases", cancellations);
      for (int i = 0; i < 8; i++) {
        var response = exchange("POST", base + "/cancel", user, null);
        assertTrue(Set.of(200, 202).contains(response.statusCode()), response::body);
        String phase = JSON.readTree(response.body()).required("phase").asText();
        cancellations.add(phase);
        if ("ABORTED".equals(phase)) break;
      }
      assertEquals("ABORTED", cancellations.get(cancellations.size() - 1));
      try (var connection = evidenceConnection()) {
        connection.setReadOnly(true);
        var references = column(connection, "SELECT state FROM task_run_package_reference WHERE operation_id=?", operation);
        assertEquals(Collections.nCopies(7, "CLOSED"), references);
        var worker = column(connection, "SELECT state FROM task_worker_preparation WHERE operation_id=?", operation);
        assertEquals(List.of("CLOSED"), worker);
        facts.put("closedReferences", references.size());
      }
    }
  }


  private static Map<String, String> gridPlanningMismatches(JsonNode fixture, Map<String, Object> normal, long step)
      throws Exception {
    var mismatches = fixture.required("variants").valueStream()
        .filter(variant -> "wrongGridAdmission".equals(variant.required("id").asText())).findFirst().orElseThrow()
        .required("mismatches");
    var configs = new LinkedHashMap<String, String>();
    for (var mismatch : mismatches) {
      var adjusted = new LinkedHashMap<>(normal);
      if (mismatch.has("gridId")) {
        adjusted.put("gridId", mismatch.required("gridId").asText());
        configs.put("gridId", JSON.writeValueAsString(adjusted));
      } else if (mismatch.has("origin")) {
        long origin = Math.addExact(ORIGIN, mismatch.required("origin").asLong());
        // 将首槽与偏移后的原点对齐，确保单个节点自身配置合法，实际进入整图契约比对。
        adjusted.put("originMillis", origin);
        adjusted.put("startMillis", origin);
        configs.put("originShift", JSON.writeValueAsString(adjusted));
      } else {
        adjusted.put("stepMillis", mismatch.required("step").asLong());
        configs.put("stepMillis", JSON.writeValueAsString(adjusted));
      }
    }
    var originOnly = new LinkedHashMap<>(normal);
    // 移动整步长不会改变首槽与区间，单独证明原点字段本身参与契约比较。
    originOnly.put("originMillis", Math.addExact(ORIGIN, step));
    configs.put("originOnly", JSON.writeValueAsString(originOnly));
    return configs;
  }

  private Map<String, JsonNode> verifyStagePlanningMismatches(String graphUrl, String user, String title,
      List<Map<String, String>> nodes, List<Map<String, Object>> edges, List<Map<String, String>> terminals,
      String targetNode, String expectedCode, Map<String, String> alternatives) throws Exception {
    var valid = call("GET", graphUrl, user, null, 200);
    assertEquals("VALID", valid.at("/analysis/status").asText());
    var rejected = new LinkedHashMap<String, JsonNode>();
    for (var entry : alternatives.entrySet()) {
      var changedNodes = new ArrayList<Map<String, String>>();
      for (var node : nodes) {
        if (!targetNode.equals(node.get("nodeId"))) {
          changedNodes.add(node);
          continue;
        }
        var changed = new LinkedHashMap<>(node);
        changed.put("configJson", entry.getValue());
        changedNodes.add(changed);
      }
      assertNotEquals(nodes, changedNodes);
      var graphic = Map.of("nodes", changedNodes, "edges", edges, "terminals", terminals);
      var command = Map.of("saveId", UUID.randomUUID().toString(), "expectedRevision", valid.required("revision").asText(),
          "title", title, "graphJson", JSON.writeValueAsString(graphic), "editorStateJson", "{}");
      var result = call("POST", graphUrl + "/plan-preview", user, command, 200).required("analysis");
      assertEquals("INVALID", result.required("status").asText(), result::toString);
      assertTrue(result.path("plan").isMissingNode() || result.path("plan").isNull(), result::toString);
      assertEquals(nodes.size(), result.required("nodes").size(), result::toString);
      assertTrue(result.required("diagnostics").valueStream()
          .anyMatch(issue -> expectedCode.equals(issue.path("code").asText())), result::toString);
      assertEquals(valid, call("GET", graphUrl, user, null, 200));
      rejected.put(entry.getKey(), result);
    }
    return rejected;
  }

  private static void configureGridFixture(Properties settings, B1InstallationScenario business,
      List<B1InstallationScenario> fixtures, List<String> configs, String profile, Collection<String> gapAlternatives,
      boolean multipleGroups) throws Exception {
    var bindings = new ArrayList<Map<String, Object>>();
    for (int index = 0; index < fixtures.size(); index++) {
      String digest = fixtures.get(index).digest();
      boolean source = index == 0;
      boolean sink = index == fixtures.size() - 1;
      var binding = new LinkedHashMap<String, Object>(Map.of("spaceId", business.space(), "packageDigest", digest,
          "configJson", configs.get(index), "role", source ? "SOURCE" : sink ? "SINK" : "OPERATOR"));
      if (source || sink) {
        binding.put("connectorProfile", source ? "sample-in" : "sample-out");
        binding.put("connectorDescriptorDigest", digest);
      }
      if (!sink && index != 3) binding.put("retainedPartitionOutputs", List.of("out"));
      if (source) binding.put("boundedSource", true);
      bindings.add(binding);
      if (index == 2) {
        for (String config : gapAlternatives) {
          var approved = new LinkedHashMap<>(binding);
          approved.put("configJson", config);
          bindings.add(approved);
        }
      }
    }
    var policy = new LinkedHashMap<String, Object>();
    policy.put("profile", profile);
    policy.put("time", List.of(profile));
    policy.put("ordering", List.of("ordered"));
    policy.put("publication", List.of("append"));
    policy.put("resourceClasses", List.of("default"));
    policy.put("exchange", Map.of("FORWARD", List.of("ordered"), "KEY_BY", List.of("ordered")));
    policy.put("stateFormats", List.of(Map.of("kind", "VALUE", "codecId", "public-value-json", "version", "1")));
    policy.put("changes", List.of("APPEND"));
    policy.put("terminals", List.of("DISCARD_AUDITED"));
    policy.put("keyEncodings", List.of("device-key", "group-key"));
    policy.put("boundedEnd", true);
    policy.put("bindings", bindings);
    String relation = multipleGroups ? "{\"groups\":{\"G1\":[\"D1\",\"D2\"],\"G2\":[\"D3\",\"D4\"]}}"
        : "{\"groups\":{\"G1\":[\"D1\",\"D2\"]}}";
    policy.put("fixedRelations", List.of(Map.of("spaceId", business.space(), "resourceId", "rel-a",
        "descriptionJson", relation)));
    Files.writeString(Path.of(settings.getProperty("gewu.graph-workbench.profile-file")), JSON.writeValueAsString(policy));
  }

  private void verifyGridSaveThroughProxy(Path root, Path evidence, String workbenchOrigin, String packagesOrigin,
      B1InstallationScenario business, String graph, Map<String, Object> facts) throws Exception {
    String graphUrl = graphPath(workbenchOrigin, business) + "/" + graph;
    String baseRevision = call("GET", graphUrl, business.userToken(), null, 200).required("revision").asText();
    String resultRevision = new BigInteger(baseRevision).add(BigInteger.ONE).toString();
    int managementPort = port();
    int pluginPort = port();
    String management = "http://localhost:" + managementPort;
    String plugin = "http://127.0.0.1:" + pluginPort;
    Path proxyRoot = Files.createDirectory(root.resolve("nginx-grid-save"));
    String nginxBinary = required("t09.nginx");
    String faultPath = URI.create(graphUrl + "/saves").getPath();
    var nginx = new CatalogLifecycleNginxIT().startNginx(nginxBinary, proxyRoot, managementPort, pluginPort,
        URI.create(workbenchOrigin).getPort(), URI.create(packagesOrigin).getPort(), plugin, null, faultPath);
    Path browserFacts = evidence.resolve("grid-save-timeout-browser.json");
    Path browserPrivate = root.resolve("grid-save-timeout-browser-private.json");
    Path privateFailure = root.resolve("grid-save-timeout-browser-private-error.txt");
    Process browser = null;
    try {
      awaitHttp(http, management, nginx);
      Files.writeString(browserPrivate, JSON.writeValueAsString(Map.of(
          "managementOrigin", management, "spaceId", business.space(), "graphId", graph, "baseRevision", baseRevision,
          "userToken", business.userToken(), "caseId", evidence.getFileName().toString(),
          "evidenceFile", browserFacts.toString(), "privateFailureFile", privateFailure.toString(),
          "screenshot", evidence.resolve("grid-save-timeout-recovered.png").toString())));
      var ui = Path.of(required("t04.ui-root"));
      browser = new ProcessBuilder(required("t07.node"), ui.resolve("tests/acceptance/grid-save-timeout-nginx.mjs").toString(),
          browserPrivate.toString()).directory(ui.toFile()).redirectErrorStream(true)
          .redirectOutput(evidence.resolve("grid-save-timeout-browser.log").toFile()).start();
      assertTrue(browser.waitFor(380, TimeUnit.SECONDS), "等待浏览器保存结果超时");
      var observation = JSON.readTree(Files.readString(browserFacts));
      facts.put("proxySaveTimeout", observation);
      assertEquals(0, browser.exitValue(), () -> "浏览器保存验收停止在 " + observation.path("failedStage").asText());

      // 从服务端重查权威修订，保存请求和页面新编辑的隔离由 Chrome 自己验证。
      var committed = call("GET", graphUrl, business.userToken(), null, 200);
      assertEquals(resultRevision, committed.required("revision").asText());
      assertEquals(observation.required("committedTitle"), committed.required("title"));
      assertEquals(facts.get("analysis"), committed.required("analysis"));
      facts.put("committedGraphRevision", committed.required("revision"));
    } finally {
      if (browser != null) stop(browser);
      CatalogLifecycleNginxIT.stopNginx(nginx, nginxBinary, proxyRoot, root);
      Files.copy(proxyRoot.resolve("logs/error.log"), evidence.resolve("grid-save-timeout-nginx-error.log"));
      Files.deleteIfExists(browserPrivate);
      Files.deleteIfExists(privateFailure);
    }
  }

  private JsonNode resumeGridSave(String graphRoot, String user, String saveId, Map<String, Object> facts) throws Exception {
    String operationUrl = graphRoot.substring(0, graphRoot.lastIndexOf("/graphs")) + "/graph-save-requests/" + saveId;
    var current = call("GET", operationUrl, user, null, 200);
    var originalOperation = current.required("operationId");
    facts.put("originalSave", current);
    var progress = new ArrayList<JsonNode>();
    facts.put("saveResumeProgress", progress);
    for (int step = 0; step < 3 && "PREPARING".equals(current.required("phase").asText()); step++) {
      // 用户身份续接原引用。响应未知时，下一条请求先查询原意图，不再提交图或触发分析。
      try {
        var attempt = exchange("POST", operationUrl + "/resume", user, null);
        assertTrue(Set.of(200, 202, 503).contains(attempt.statusCode()), attempt::body);
      } catch (java.net.http.HttpTimeoutException unknown) {
        facts.put("saveResumeResponseUnknown", true);
      }
      current = call("GET", operationUrl, user, null, 200);
      assertEquals(originalOperation, current.required("operationId"));
      assertEquals(saveId, current.required("saveId").asText());
      progress.add(current);
    }
    assertEquals("COMMITTED", current.required("phase").asText(), current::toString);
    assertEquals("1", current.required("resultRevision").asText());
    facts.put("resumedSave", current);
    return current;
  }

  private static JsonNode gridSameTimeVariant(JsonNode fixture) {
    var variant = JSON.createObjectNode();
    var samples = variant.putArray("samples");
    fixture.required("samples").forEach(samples::add);
    samples.addArray().add("d2-t0-z").add("D2").add(0).add("30").add("GOOD");
    samples.addArray().add("d2-t20-z").add("D2").add(20_000).add("34").add("GOOD");

    // 同一来源在两个槽交替先送较小和较大的身份，排除按到达顺序裁决。
    var order = variant.putArray("deliveryOrder");
    List.of("d1-t0", "d1-t10", "d1-t20", "d1-t30", "d2-t0", "d2-t0-z", "d2-t20-z", "d2-t20")
        .forEach(order::add);
    variant.putArray("expectedMeans").add("20").add("21").add("24").add("25");
    variant.putArray("expectedD2AnchorIds").add("d2-t0-z").add("d2-t0-z").add("d2-t20-z").add("d2-t20-z");
    return variant;
  }

  private void verifyGridRun(String origin, B1InstallationScenario business, String graph, String plan, long end,
      long step, JsonNode fixture, JsonNode variant, boolean neverReported, Map<String, Object> facts,
      Process originalWorker, ReplacementWorker replacement) throws Exception {
    String user = business.userToken();
    String request = "grid-" + UUID.randomUUID();
    String starts = origin + "/api/control/spaces/" + business.space() + "/sample-starts";
    var run = submitBoundedFixtureRun(starts, user, request, graph, plan, facts);
    String scope = run.required("runScope").asText();
    facts.put("runScope", scope);
    facts.put("operationId", run.required("operationId").asText());
    String base = starts + "/" + request;
    String input = base + "/time-input";
    String execution = input + "/execution";
    var devices = gridGroupMigration ? List.of("D1", "D2", "D3", "D4") : List.of("D1", "D2");
    var registration = call("POST", input, user, Map.of("dependencies", wire("1"), "partitions",
        devices.stream().map(id -> Map.of("id", id, "sourceEpoch", 1)).toList(),
        "analysisRange", Map.of("startMillis", ORIGIN, "endMillis", end)), 200);
    assertEquals(scope, registration.at("/binding/runScope").asText());
    var lanes = new TreeMap<String, String>();
    registration.required("lanes").forEach(lane -> lanes.put(lane.required("sourcePartition").asText(),
        lane.required("laneId").asText()));
    assertEquals(Set.copyOf(devices), lanes.keySet());
    facts.put("registration", registration);
    JsonNode prepared = null;
    for (int attempt = 0; attempt < 8; attempt++) {
      var response = exchange("POST", base + "/prepare", user, null);
      assertTrue(Set.of(200, 202).contains(response.statusCode()), response::body);
      prepared = JSON.readTree(response.body());
      if (response.statusCode() == 200) break;
    }
    assertNotNull(prepared);
    assertEquals("PREPARED", prepared.required("phase").asText());
    recordFrozenStagePlan(facts, 7, 6, 3);
    assertEquals("OPERATORS_PREPARED", prepareAlarmWorker(base, user, scope, facts).required("state").asText());
    facts.put("authority", call("POST", base + "/unit-authority", user, null, 200));
    var running = call("POST", execution + "/activate", user, null, 200);
    assertEquals("RUNNING", running.at("/gate/mode").asText());
    String replicaPath = null;
    if (stageReplicaOnly) {
      var selectedStage = stageOf(facts, gridGroupMigration ? "grid-aligned-join" : "grid-gap-fill");
      replicaPath = base + "/stages/" + selectedStage + "/replicas/second-placement";
      var requestBody = Map.of("workerId", "grid-worker-b");
      var replica = call("POST", replicaPath, user, requestBody, 200);
      assertEquals("READY", replica.required("state").asText());
      assertEquals(selectedStage, replica.required("stageId").asText());
      assertNotEquals(running.at("/gate/sessionId"), replica.required("sessionId"));
      assertEquals(replica, call("GET", replicaPath, user, null, 200));
      assertEquals(replica, call("POST", replicaPath, user, requestBody, 200));
      expectCode(call("POST", replicaPath, user, Map.of("workerId", "different-worker"), 409),
          "STAGE_REPLICA_REQUEST_CONFLICT");
      assertEquals(running, call("GET", base + "/unit-authority", user, null, 200));
      facts.put("placedStageReplica", replica);
      if (gridGroupMigration) {
        verifyGridGroupMigration(run, base, input, execution, user, lanes, running, selectedStage, replicaPath, facts);
        return;
      }
    }

    var counters = new HashMap<String, Integer>();
    Object anchorInput = null;
    JsonNode anchorReceipt = null;
    boolean endOnly = variant != null && variant.has("deliveryOrder");
    var admitted = new LinkedHashMap<String, JsonNode>();
    var samples = new ArrayList<JsonNode>();
    if (variant != null && variant.has("samples")) {
      variant.required("samples").forEach(samples::add);
    } else {
      fixture.required("samples").forEach(samples::add);
      if (variant != null) {
        for (var dropped : variant.path("drop")) {
          assertTrue(samples.removeIf(sample -> dropped.asText().equals(sample.get(0).asText())));
        }
        variant.path("add").forEach(samples::add);
      }
    }
    if (endOnly) {
      var byId = new HashMap<String, JsonNode>();
      samples.forEach(sample -> assertNull(byId.put(sample.get(0).asText(), sample)));
      samples.clear();
      for (var identifier : variant.required("deliveryOrder")) {
        var sample = byId.remove(identifier.asText());
        assertNotNull(sample, identifier::asText);
        samples.add(sample);
      }
      assertTrue(byId.isEmpty(), "乱序夹具应包含完整的原始样本集");
    }
    for (var sample : samples) {
      String device = sample.get(1).asText();
      if (neverReported && "D2".equals(device)) continue;
      String id = sample.get(0).asText();
      if (replacement != null && "d2-t20".equals(id)) continue;
      var body = gridEnvelope(lanes, counters, device, "DATA", id, null,
          event(id, device, sample.get(2).asLong(), new BigDecimal(sample.get(3).asText()), sample.get(4).asText()));
      var receipt = call("POST", input + "/records", user, body, 200);
      if (variant != null) admitted.put(id, receipt);
      if ("d2-t0".equals(id)) {
        anchorInput = body;
        anchorReceipt = receipt;
      }
    }
    if (variant != null) facts.put("sampleReceipts", admitted);
    boolean emptyFiniteInput = endOnly && samples.isEmpty();
    // 有限结束变体只用 INPUT_END 证明进度，单个 Lane 的结束不能替代全体来源封闭。
    String progressKind = endOnly ? "INPUT_END" : "WATERMARK";
    Object progressValue = endOnly ? null : stampAbsolute(end);
    var firstProgress = gridEnvelope(lanes, counters, "D1", progressKind, endOnly ? "D1-end" : "d1-w", progressValue, null);
    var firstReceipt = call("POST", input + "/records", user, firstProgress, 200);
    drainAlarm(execution, user, scope);
    var waiting = results(execution, user, scope);
    assertEquals(0, waiting.required("totalEffects").asInt(), waiting::toString);
    facts.put(endOnly ? "waitingForSecondMemberEnd" : "waitingForSecondMemberProgress", waiting);
    if (emptyFiniteInput) {
      verifyEmptyGridTakeover(base, input, execution, user, scope, firstProgress, firstReceipt, originalWorker,
          replacement, facts);
    }
    gridInput(input, user, lanes, counters, "D2", progressKind, endOnly ? "D2-end" : "d2-w", progressValue, null);
    if (replacement != null && !emptyFiniteInput) {
      String operation = run.required("operationId").asText();
      String gapFill = stageOf(facts, "grid-gap-fill");
      var checkpoint = advanceUntilConfirmedFrame(execution, user, scope, operation, gapFill, frame ->
          frame.stateChanges().stream().anyMatch(change -> "last-original-anchor".equals(change.key().stateName().value())
              && change.value() != null && change.value().contains("\"d2-t0\"")));
      facts.put("anchorConfirmedBeforeGroupSlot", checkpoint);
      assertEquals(0, storedOutputCount(operation, stageOf(facts, "grid-temperature-metric"), "grid-temperature-metric"),
          "原始锚点已受保护，机组尚未产生正式结果");
      var atCut = results(execution, user, scope);
      for (var effect : atCut.required("effects")) {
        var value = EVENTS.decode(effect.required("eventPayload").asText()).payload().values().get("gridTime");
        assertEquals(absoluteTime(ORIGIN), value, "待验证的补齐槽尚未捕获");
      }
      facts.put("captureAtCut", atCut);
      facts.put("recovery", replaceBoundedWorker(base, execution, user, scope, originalWorker, replacement));
      assertEquals(checkpoint, storedFrame(operation, checkpoint.reference().digest().value()));
      assertNotNull(anchorReceipt);
      assertEquals(anchorReceipt.required("digest"),
          call("POST", input + "/records", user, anchorInput, 200).required("digest"));
    }
    drainAlarm(execution, user, scope);
    if (variant != null && variant.has("late")) {
      String operation = facts.get("operationId").toString();
      var original = results(execution, user, scope);
      assertEquals(4, original.required("totalEffects").asInt());
      var front = call("GET", input, user, null, 200);
      long expectedWatermark = ORIGIN + variant.required("afterSealingAllTo").asLong();
      assertEquals(expectedWatermark, front.at("/binding/safeWatermarkMillis").asLong());
      var late = variant.required("late").get(0);
      String lateId = late.get(0).asText();
      var lateInput = gridEnvelope(lanes, counters, late.get(1).asText(), "DATA", lateId, null,
          event(lateId, late.get(1).asText(), late.get(2).asLong(), new BigDecimal(late.get(3).asText()), late.get(4).asText()));
      var accepted = call("POST", input + "/records", user, lateInput, 200);
      drainAlarm(execution, user, scope);
      var reread = call("POST", input + "/records", user, lateInput, 200);
      assertEquals(accepted.required("digest"), reread.required("digest"));
      var afterLate = results(execution, user, scope);
      assertEquals(projectedResults(original), projectedResults(afterLate));
      try (var connection = evidenceConnection()) {
        connection.setReadOnly(true);
        var discards = column(connection, "SELECT CONCAT(delivery_id, ':', reason) FROM task_time_input_discard "
            + "WHERE operation_id=?", operation);
        assertEquals(List.of(lateId + ":LATE"), discards);
        facts.put("sourceDiscards", discards);
      }
      facts.put("lateReceipt", reread);
      facts.put("beforeLate", original);
      facts.put("sealedWatermarkMillis", expectedWatermark);
    }
    if (!endOnly) {
      for (String device : lanes.keySet()) gridInput(input, user, lanes, counters, device, "INPUT_END", device + "-end", null, null);
      drainAlarm(execution, user, scope);
    }
    var captured = results(execution, user, scope);
    facts.put("results", captured);
    if (emptyFiniteInput) verifyEmptyGridCaptured(captured, step, facts);
    else verifyGridCaptured(captured, fixture, variant, step, neverReported, replacement != null, facts);
    if (endOnly) {
      facts.put("finiteEndEvidence", verifyGridTerminalPublications(run.required("operationId").asText(), end, counters, facts));
    }
    if (facts.get("beforeLate") instanceof JsonNode beforeLate) {
      assertEquals(projectedResults(beforeLate), projectedResults(captured));
    }
    finishAfterBoundedFixture(execution, user, scope, run.required("operationId").asText(), 7, replacement, facts);
    if (replicaPath != null) {
      var closed = call("GET", replicaPath, user, null, 200);
      assertEquals("CLOSED", closed.required("state").asText());
      assertEquals(facts.get("placedStageReplica") instanceof JsonNode ready ? ready.required("commandId") : null,
          closed.required("commandId"));
      facts.put("closedStageReplica", closed);
    }
  }

  private void verifyGridGroupMigration(JsonNode run, String base, String input, String execution, String user,
      Map<String, String> lanes, JsonNode running, String stage, String replicaPath, Map<String, Object> facts) throws Exception {
    String scope = run.required("runScope").asText();
    var counters = new HashMap<String, Integer>();
    gridGroupRound(input, user, lanes, counters, 0, 20, 30);
    drainAlarm(execution, user, scope);
    assertGridGroups(results(execution, user, scope), Map.of("G1", List.of(20), "G2", List.of(30)));
    var plan = ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(
        new PackageDigest(((Map<?, ?>) facts.get("frozenPlan")).get("digest").toString()),
        ((Map<?, ?>) facts.get("frozenPlan")).get("payload").toString()));
    var stageSpec = plan.stages().stream().filter(item -> stage.equals(item.stageId().value())).findFirst().orElseThrow();
    String domain = stageSpec.demands().partition().keyDomain().value();
    String moving = gridGroupUnit(run, running, stage, domain, "G1");
    String staying = gridGroupUnit(run, running, stage, domain, "G2");
    String operation = run.required("operationId").asText();
    long g2Before = confirmedUnitSequence(operation, staying);
    assertTrue(g2Before > 0);
    String migration = base + "/unit-migrations/" + UUID.randomUUID();
    call("POST", migration, user, Map.of("stageId", stage, "unitId", moving, "targetPlacementId", "second-placement",
        "expectedOwnerEpoch", 1), 200);
    call("POST", migration + "/copy", user, null, 200);
    var freeze = call("POST", migration + "/freeze", user, null, 200);
    assertEquals("FROZEN", freeze.path("state").asText());
    var cut = JSON.readTree(freeze.required("frozenEvidence").asText());
    assertTrue(cut.required("exchangeSettled").isObject() && !cut.required("exchangeSettled").isEmpty());
    long frozenSequence = confirmedUnitSequence(operation, moving);

    gridGroupRound(input, user, lanes, counters, 10_000, 22, 32);
    drainAlarm(execution, user, scope);
    long g2During = confirmedUnitSequence(operation, staying);
    assertTrue(g2During > g2Before, "另一机组在同一交换上应继续提交到 R");
    assertEquals(frozenSequence, confirmedUnitSequence(operation, moving));

    var switched = call("POST", migration + "/switch", user, null, 200);
    assertEquals("SWITCHED", switched.path("state").asText());
    drainAlarm(execution, user, scope);
    var result = results(execution, user, scope);
    assertGridGroups(result, Map.of("G1", List.of(20, 22), "G2", List.of(30, 32)));
    facts.put("G1Cut", cut);
    facts.put("G1Switched", switched);
    facts.put("G2ConfirmedAcrossCut", List.of(g2Before, g2During));
    facts.put("result", result);
    var stop = Map.of("expectedGateRevision", running.at("/gate/revision").asLong(),
        "runSpecFingerprint", result.required("runSpecFingerprint").asText());
    assertEquals("STOPPED", call("POST", execution + "/stop", user, stop, 200).path("phase").asText());
    assertEquals("CLOSED", call("GET", replicaPath, user, null, 200).path("state").asText());
  }

  private void gridGroupRound(String input, String user, Map<String, String> lanes, Map<String, Integer> counters,
      long offsetMillis, int firstMean, int secondMean) throws Exception {
    for (String device : lanes.keySet()) {
      int value = Set.of("D1", "D2").contains(device) ? firstMean : secondMean;
      String id = "group-" + device + "-" + offsetMillis;
      gridInput(input, user, lanes, counters, device, "DATA", id, null,
          event(id, device, offsetMillis, BigDecimal.valueOf(value), "GOOD"));
    }
    for (String device : lanes.keySet()) {
      gridInput(input, user, lanes, counters, device, "WATERMARK", "group-w-" + device + "-" + offsetMillis,
          stamp(offsetMillis + 10_000), null);
    }
  }

  private static String gridGroupUnit(JsonNode run, JsonNode running, String stage, String domain, String group) {
    var key = io.gewu.platform.plan.SampleState.key(domain, new TextValue(group));
    return io.gewu.platform.plan.InitialUnitPreparation.Unit.keyed(run.required("runScope").asText(),
        run.required("runId").asText(), stage, "OPERATOR", running.at("/gate/workerId").asText(),
        running.at("/gate/sessionId").asText(), domain, key).unitId();
  }

  private void addIndustrialReplica(Path root, Path evidence, String packages, String workerAccount, String credential,
      Path profile, Properties control, List<Process> processes, boolean bounded) throws Exception {
    applyCalendarMigration("task_stage_replica", "V037__task_stage_replica.sql");
    applyCalendarMigration("task_unit_migration", "V038__task_unit_migration.sql");
    applyCalendarMigration("task_time_position_completion", "V039__task_time_position_completion.sql");
    var isolated = Files.createDirectory(root.resolve("industrial-standby"));
    var confidential = workerSettings(isolated, packages, workerAccount, credential,
        Files.createDirectory(isolated.resolve("material")), profile);
    if (bounded) confidential.setProperty("gewu.time-execution.bounded-stages-enabled", "true");
    Path workerRuntime = Path.of(confidential.getProperty("gewu.worker-preparation.runtime-file"));
    var startup = new Properties();
    try (var reader = Files.newBufferedReader(workerRuntime)) { startup.load(reader); }
    startup.setProperty("worker.id", "industrial-worker-b");
    save(workerRuntime, startup);
    String destination = startApp("worker-service", isolated, Files.createDirectory(evidence.resolve("worker-b")),
        confidential, processes);
    control.setProperty("gewu.stage-placement.enabled", "true");
    control.setProperty("gewu.stage-placement.worker-origins[industrial-worker-b]", destination);
  }

  private void migrateIndustrialKey(JsonNode run, String base, String user, String node, String key, Map<String,Object> facts)
      throws Exception {
    var authority = call("GET", base + "/unit-authority", user, null, 200);
    String stage = stageOf(facts, node);
    var frozenPlan = (Map<?, ?>) facts.get("frozenPlan");
    var plan = ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(new PackageDigest(frozenPlan.get("digest").toString()),
        frozenPlan.get("payload").toString()));
    var partition = plan.stages().stream().filter(spec -> stage.equals(spec.stageId().value())).findFirst().orElseThrow()
        .demands().partition().keyDomain().value();
    String unit = gridGroupUnit(run, authority, stage, partition, key);
    String operation = run.required("operationId").asText();
    long recoveryFrontier = confirmedUnitSequence(operation, unit);
    assertTrue(recoveryFrontier > 0, "该工业用例在已提交业务材料上验证迁移");

    String placement = "industrial-standby";
    var target = prepareIndustrialReplica(base + "/stages/" + stage + "/replicas/" + placement, user, facts);
    assertEquals("READY", target.path("state").asText());
    String move = base + "/unit-migrations/" + UUID.randomUUID();
    call("POST", move, user, Map.of("stageId", stage, "unitId", unit, "targetPlacementId", placement,
        "expectedOwnerEpoch", 1), 200);
    call("POST", move + "/copy", user, null, 200);
    var frozen = call("POST", move + "/freeze", user, null, 200);
    assertEquals("FROZEN", frozen.path("state").asText());
    call("POST", move + "/copy", user, null, 200);
    var switched = call("POST", move + "/switch", user, null, 200);
    assertEquals("SWITCHED", switched.path("state").asText());
    assertEquals(recoveryFrontier, confirmedUnitSequence(operation, unit));
    var current = call("GET", base + "/unit-authority", user, null, 200);
    var changed = current.required("assignments").valueStream().filter(item -> unit.equals(item.path("unitId").asText()))
        .findFirst().orElseThrow();
    assertEquals(target.path("sessionId"), changed.path("sessionId"));
    assertEquals(2, changed.path("ownerEpoch").asLong());
    assertEquals(authority.required("assignments").valueStream().filter(item -> !unit.equals(item.path("unitId").asText())).toList(),
        current.required("assignments").valueStream().filter(item -> !unit.equals(item.path("unitId").asText())).toList());
    facts.put("migration", Map.of("frozen", frozen, "switched", switched, "confirmedSeq", recoveryFrontier,
        "freezeToAssignmentMillis", switched.required("switchedAtMillis").asLong() - frozen.required("frozenAtMillis").asLong()));
  }

  private JsonNode prepareIndustrialReplica(String uri, String actor, Map<String,Object> facts) throws Exception {
    var attempts = new ArrayList<Integer>();
    for (int retry = 0; retry < 4; retry++) {
      var response = exchange("POST", uri, actor, Map.of("workerId", "industrial-worker-b"));
      attempts.add(response.statusCode());
      var reply = JSON.readTree(response.body());
      if (response.statusCode() == 200) {
        facts.put("stagePreparationStatuses", attempts);
        return reply;
      }
      String code = reply.path("code").asText();
      assertTrue(response.statusCode() == 409 && "WORKER_PACKAGE_NOT_AVAILABLE".equals(code)
          || response.statusCode() == 503 && Set.of("STAGE_REPLICA_RESULT_UNKNOWN",
              "WORKER_PREPARATION_RESULT_UNKNOWN").contains(code), response::body);

      var prior = exchange("GET", uri, actor, null);
      if (prior.statusCode() == 200) {
        var prepared = JSON.readTree(prior.body());
        if ("READY".equals(prepared.path("state").asText())) {
          facts.put("stagePreparationStatuses", attempts);
          return prepared;
        }
        assertEquals("PREPARING", prepared.path("state").asText(), prior::body);
      } else {
        assertTrue(Set.of(404, 503).contains(prior.statusCode()), prior::body);
      }
      Thread.sleep(500L * (retry + 1));
    }
    facts.put("stagePreparationStatuses", attempts);
    throw new AssertionError("原副本准备在重试范围内未取得真实就绪证明");
  }

  private static long confirmedUnitSequence(String operation, String unit) throws Exception {
    try (var connection = evidenceConnection(); var query = connection.prepareStatement(
        "SELECT confirmed_seq FROM task_time_execution_head WHERE operation_id=? AND unit_id=?")) {
      connection.setReadOnly(true);
      query.setString(1, operation);
      query.setString(2, unit);
      try (var rows = query.executeQuery()) { return rows.next() ? rows.getLong(1) : 0; }
    }
  }

  private static void assertGridGroups(JsonNode payload, Map<String, List<Integer>> expected) {
    var grouped = new TreeMap<String, TreeMap<Instant, Integer>>();
    for (var effect : payload.required("effects")) {
      var record = EVENTS.decode(effect.required("eventPayload").asText());
      var key = ((TextValue) record.entityKey()).value();
      var fields = record.payload().values();
      var time = ((TimestampValue) fields.get("gridTime")).instant();
      var average = ((DecimalValue) fields.get("meanTemperature")).value().intValueExact();
      assertNull(grouped.computeIfAbsent(key, ignored -> new TreeMap<>()).put(time, average));
    }
    assertEquals(expected.keySet(), grouped.keySet());
    expected.forEach((group, averages) -> assertEquals(averages, List.copyOf(grouped.get(group).values())));
  }

  private void verifyEmptyGridTakeover(String base, String input, String execution, String user, String scope,
      Object firstProgress, JsonNode firstReceipt, Process originalWorker, ReplacementWorker replacement,
      Map<String, Object> facts) throws Exception {
    var original = call("GET", input, user, null, 200);
    var settledModes = new TreeMap<String, String>();
    original.required("lanes").forEach(lane -> settledModes.put(lane.required("sourcePartition").asText(),
        lane.required("settledMode").asText()));
    assertEquals(Map.of("D1", "ENDED", "D2", "ACTIVE"), settledModes);

    // 两个成员从未上报，接管只能依据冻结关系和原来源进度重建 Unit。
    var before = call("GET", base + "/unit-authority", user, null, 200);
    assertTrue(before.required("assignments").size() > 2, "两个端点之外应已有按固定关系初始化的执行单元");
    facts.put("authorityBeforeEmptyTakeover", before);
    facts.put("recovery", replaceBoundedWorker(base, execution, user, scope, originalWorker, replacement));
    assertEquals(original, call("GET", input, user, null, 200));
    var replay = call("POST", input + "/records", user, firstProgress, 200);
    assertEquals(firstReceipt.required("digest"), replay.required("digest"));
    assertEquals(0, results(execution, user, scope).required("totalEffects").asInt());
    facts.put("inputAtEmptyTakeover", original);
    facts.put("replayedFirstEnd", replay);
    facts.put("authorityAfterEmptyTakeover", call("GET", base + "/unit-authority", user, null, 200));
  }

  private static void verifyEmptyGridCaptured(JsonNode captured, long step, Map<String, Object> facts) throws Exception {
    assertEquals(4, captured.required("totalEffects").asInt());
    var original = storedCapturedRecords(facts.get("operationId").toString());
    assertEquals(4, original.size());
    var gridTimes = new TreeSet<Long>();
    var identities = new HashSet<PublicValue>();
    for (var record : original) {
      assertEquals(new TextValue("G1"), record.entityKey());
      var fields = record.payload().values();
      assertTrue(gridTimes.add(((TimestampValue) fields.get("gridTime")).instant().toEpochMilli() - ORIGIN));
      assertEquals(NullValue.INSTANCE, fields.get("meanTemperature"));
      assertEquals(new TextValue("MEMBER_MISSING"), fields.get("unavailableReason"));
      assertEquals(new Int32Value(0), fields.get("syntheticMembers"));
      assertEquals(new Int32Value(2), fields.get("expectedMembers"));
      var devices = new HashSet<PublicValue>();
      for (var value : ((ListValue) fields.get("members")).values()) {
        var member = ((ObjectValue) value).values();
        assertTrue(devices.add(member.get("deviceId")));
        assertTrue(identities.add(member.get("slotId")), "每个固定设备每槽只记录一次缺失责任");
        assertEquals(new TextValue("MISSING"), member.get("slotQuality"));
        assertEquals(new TextValue("NO_ORIGINAL_ANCHOR"), member.get("reason"));
        assertEquals(NullValue.INSTANCE, member.get("anchorTime"));
        assertEquals(NullValue.INSTANCE, member.get("value"));
      }
      assertEquals(Set.of(new TextValue("D1"), new TextValue("D2")), devices);
    }
    assertEquals(List.of(0L, step, 2 * step, 3 * step), List.copyOf(gridTimes));
    assertEquals(8, identities.size());
    facts.put("missingMemberSlotCount", identities.size());
    facts.put("emptyGridTimesMillis", gridTimes);
  }

  private static Map<String, Object> verifyGridTerminalPublications(String operation, long end,
      Map<String, Integer> expectedLanePositions, Map<String, Object> facts)
      throws Exception {
    var expectedExchanges = new HashSet<String>();
    String source = stageOf(facts, "grid-measurement-source");
    for (var edge : capturedExecutionPlan(facts).exchanges()) {
      if (!source.equals(edge.fromStage().value())) expectedExchanges.add(edge.exchangeId().value());
    }
    var markers = new ArrayList<Map<String, Object>>();
    var actualExchanges = new HashSet<String>();
    var lanes = new TreeMap<String, Integer>();
    try (var connection = evidenceConnection(); var query = connection.prepareStatement(
        "SELECT exchange_id,delivery_id,analysis_end_millis,publication_millis,target_millis,evidence_digest "
            + "FROM task_stage_terminal_publication WHERE operation_id=? ORDER BY exchange_id");
        var ingress = connection.prepareStatement(
            "SELECT source_partition,admitted,settled,admitted_mode,settled_mode,settled_watermark_millis "
                + "FROM task_time_input_lane WHERE operation_id=?")) {
      connection.setReadOnly(true);
      query.setString(1, operation);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          assertTrue(actualExchanges.add(rows.getString(1)));
          long horizon = rows.getLong(3);
          long publication = rows.getLong(4);
          long target = rows.getLong(5);
          assertEquals(end, horizon);
          assertTrue(horizon <= publication && publication <= target);
          markers.add(Map.of("exchangeId", rows.getString(1), "deliveryId", rows.getString(2), "horizon", horizon,
              "publication", publication, "target", target, "evidenceDigest", rows.getString(6)));
        }
      }

      // 冻结图的首段直接消费来源 Lane，来源结束证据以接管和结算记录为准。
      ingress.setString(1, operation);
      try (var rows = ingress.executeQuery()) {
        while (rows.next()) {
          int count = rows.getInt(2);
          assertEquals(count, rows.getInt(3));
          assertEquals("ENDED", rows.getString(4));
          assertEquals("ENDED", rows.getString(5));
          assertNull(rows.getObject(6), "本变体没有提交普通来源水位线");
          assertNull(lanes.put(rows.getString(1), count));
        }
      }
    }
    assertEquals(expectedLanePositions, lanes);
    assertEquals(expectedExchanges, actualExchanges, "每条由计算阶段发出的交换边均应持久化结束证据");
    return Map.of("endedSourceLanes", lanes, "terminalPublications", markers);
  }

  private static void verifyGridCaptured(JsonNode captured, JsonNode fixture, JsonNode variant, long step,
      boolean neverReported, boolean restored, Map<String, Object> facts) throws Exception {
    boolean exactAge = variant != null && variant.has("ageMs");
    var expectedMeans = variant != null && variant.has("expectedMeans")
        ? variant.required("expectedMeans") : fixture.at("/expected/means");
    assertEquals(4, captured.required("totalEffects").asInt(), captured::toString);
    var byGrid = new TreeMap<Long, OutputRecord>();
    for (var row : captured.required("effects")) {
      var output = EVENTS.decode(row.required("eventPayload").asText()).value();
      long time = ((TimestampValue) output.payload().values().get("gridTime")).instant().toEpochMilli();
      assertNull(byGrid.put(time, output), "同机组同网格只捕获一次");
    }
    assertEquals(List.of(ORIGIN, ORIGIN + step, ORIGIN + 2 * step, ORIGIN + 3 * step), List.copyOf(byGrid.keySet()));
    int index = 0;
    for (var output : byGrid.values()) {
      var fields = output.payload().values();
      assertEquals(new TextValue("G1"), output.entityKey());
      assertEquals(new Int32Value(2), fields.get("expectedMembers"));
      if (exactAge || neverReported || restored && index >= 2 || expectedMeans.get(index).isNull()) {
        assertEquals(NullValue.INSTANCE, fields.get("meanTemperature"));
        assertEquals(new TextValue("MEMBER_MISSING"), fields.get("unavailableReason"));
      } else {
        assertDecimal(expectedMeans.get(index).asText(), fields.get("meanTemperature"));
        assertEquals(new Int32Value(index % 2), fields.get("syntheticMembers"));
      }
      index++;
    }

    if (variant != null || neverReported || restored) {
      // 成员数组按结果白名单保留在原捕获中。用本次隔离运行的只读证据核对，不扩大用户结果投影权限。
      var original = storedCapturedRecords(facts.get("operationId").toString());
      assertEquals(4, original.size());
      var qualities = new TreeMap<Long, String>();
      var reasons = new TreeMap<Long, String>();
      boolean endOnly = variant != null && variant.has("deliveryOrder");
      var expectedAnchors = variant != null && variant.has("expectedD2AnchorIds")
          ? variant.required("expectedD2AnchorIds") : fixture.at("/expected/d2AnchorIds");
      var anchorIds = new TreeMap<Long, String>();
      var memberSlots = new HashSet<PublicValue>();
      for (var record : original) {
        var fields = record.payload().values();
        var members = ((ListValue) fields.get("members")).values();
        var member = ((ObjectValue) members.get(1)).values();
        assertEquals(new TextValue("D2"), member.get("deviceId"));
        long offset = ((TimestampValue) fields.get("gridTime")).instant().toEpochMilli() - ORIGIN;
        String quality = ((TextValue) member.get("slotQuality")).value();
        if (endOnly) {
          int slot = Math.toIntExact(offset / step);
          assertEquals(2, members.size());
          for (var item : members) {
            var memberFields = ((ObjectValue) item).values();
            assertTrue(memberSlots.add(memberFields.get("slotId")), "每设备和槽只分配一个结果身份");
          }
          assertEquals(fixture.at("/expected/d2Quality").get(slot).asText(), quality);
          String expectedId = expectedAnchors.get(slot).asText();
          assertEquals(new TextValue(expectedId), member.get("anchorId"));
          long originOffset = offset - ("HOLD".equals(quality) ? step : 0);
          assertEquals(absoluteTime(ORIGIN + originOffset), member.get("anchorTime"));
          assertNull(anchorIds.put(offset, expectedId));
          assertNull(qualities.put(offset, quality));
          continue;
        }
        long expiresAt = exactAge ? variant.required("ageMs").asLong() : 20_000;
        String expected = neverReported || offset >= expiresAt ? "MISSING" : offset == 0 ? "ORIGINAL" : "HOLD";
        assertEquals(expected, quality);
        if (!"MISSING".equals(quality)) assertEquals(absoluteTime(ORIGIN), member.get("anchorTime"));
        if (member.get("reason") instanceof TextValue reason) assertNull(reasons.put(offset, reason.value()));
        assertNull(qualities.put(offset, quality));
      }
      if (exactAge) {
        assertEquals(variant.required("expectedQuality").asText(), qualities.get(variant.required("gridTime").asLong()));
      }
      if (variant != null && variant.has("add")) {
        assertEquals("BAD_MEASUREMENT", reasons.get(20_000L));
        assertEquals("ORIGINAL_ANCHOR_EXPIRED", reasons.get(30_000L));
        facts.put("originalD2MissingReasons", reasons);
      }
      if (endOnly) {
        assertEquals(fixture.at("/expected/memberSlotCount").asInt(), memberSlots.size());
        facts.put("originalD2AnchorIds", anchorIds);
        facts.put("memberSlotCount", memberSlots.size());
      }
      facts.put("originalD2SlotQualities", qualities);
    }
  }

  private void gridInput(String input, String user, Map<String, String> lanes, Map<String, Integer> counters,
      String device, String kind, String id, Object watermark, String payload) throws Exception {
    call("POST", input + "/records", user, gridEnvelope(lanes, counters, device, kind, id, watermark, payload), 200);
  }

  private static Map<String, Object> gridEnvelope(Map<String, String> lanes, Map<String, Integer> counters,
      String device, String kind, String id, Object watermark, String payload) {
    int sequence = counters.merge(device, 1, Integer::sum);
    var body = new LinkedHashMap<String, Object>();
    body.put("kind", kind);
    body.put("position", Map.of("sourcePartition", wire(device), "sourceEpoch", 1, "sourcePosition", sequence,
        "laneId", wire(lanes.get(device)), "laneSequence", sequence));
    body.put("deliveryId", wire(id));
    body.put("watermark", watermark);
    body.put("eventPayload", payload);
    return Map.of("dependencies", wire("1"), "input", body);
  }

  private JsonNode submitBoundedFixtureRun(String starts, String user, String request, String graph, String plan,
      Map<String, Object> facts) throws Exception {
    var command = Map.of("requestId", request, "taskId", request, "graphId", graph, "graphRevision", "1",
        "planFingerprint", plan);
    facts.put("startRequestId", request);
    var response = exchange("POST", starts, user, command);
    var lookups = new ArrayList<Integer>();
    for (int attempt = 0; attempt < 3; attempt++) {
      if (response.statusCode() == 200 || response.statusCode() == 202) return JSON.readTree(response.body());
      assertEquals(503, response.statusCode(), response::body);
      expectCode(JSON.readTree(response.body()), "START_RESULT_UNKNOWN");

      // 先按原身份查询持久操作。只有明确不存在时才重试原命令。
      var lookup = exchange("GET", starts + "/" + request, user, null);
      lookups.add(lookup.statusCode());
      facts.put("originalStartLookupStatuses", lookups);
      if (lookup.statusCode() == 200) return JSON.readTree(lookup.body());
      if (lookup.statusCode() == 404) response = exchange("POST", starts, user, command);
      else assertEquals(503, lookup.statusCode(), lookup::body);
    }
    assertTrue(Set.of(200, 202).contains(response.statusCode()), response::body);
    return JSON.readTree(response.body());
  }

  private JsonNode finishBoundedFixtureRun(String execution, String user, String scope, Map<String, Object> facts)
      throws Exception {
    var progress = new ArrayList<String>();
    facts.put("completionProgress", progress);
    for (int i = 0; i < 8; i++) {
      var receipt = migrateIndustrialState ? finishWithOriginalQuery(execution, user, facts)
          : call("POST", execution + "/finish", user, null, 200);
      assertEquals(scope, receipt.required("runScope").asText());
      String phase = receipt.required("phase").asText();
      progress.add(phase);
      if ("COMPLETED".equals(phase)) return receipt;

      // 每次只释放有限包引用，使用原运行继续推进直至真实资源均已释放。
      assertTrue("STOPPING".equals(phase) || migrateIndustrialState && "PREPARED".equals(phase), receipt::toString);
    }
    throw new AssertionError("bounded fixture did not finish releasing references: " + progress);
  }

  private JsonNode finishWithOriginalQuery(String execution, String user, Map<String, Object> facts) throws Exception {
    try {
      var finish = exchange("POST", execution + "/finish", user, null);
      if (finish.statusCode() == 200) return JSON.readTree(finish.body());
      assertEquals(503, finish.statusCode(), finish::body);
      facts.put("unknownFinishReceipt", JSON.readTree(finish.body()).path("code").asText());
    } catch (java.net.http.HttpTimeoutException unavailable) {
      facts.put("unknownFinishReceipt", "HTTP_TIMEOUT");
    }

    String runPath = execution.substring(0, execution.length() - "/time-input/execution".length());
    return readAfterControlRestart(runPath, user, "START_RESULT_UNKNOWN", facts);
  }

  private static JsonNode projectedResults(JsonNode source) throws Exception {
    JsonNode copy = source.deepCopy();
    for (var effect : copy.required("effects")) {
      // 展示投影允许对象属性顺序变化，效果身份、帧序号及解析后的业务值必须一致。
      var payload = JSON.readTree(effect.required("eventPayload").asText());
      ((tools.jackson.databind.node.ObjectNode) effect).set("eventPayload", payload);
    }
    return copy;
  }

  private void verifyAlarmPackagePage(Browser browser, B1InstallationScenario installed, Map<String, Object> facts)
      throws Exception {
    String user = installed.userToken();
    String base = browser.managementOrigin() + "/api/workbench/spaces/" + installed.space();
    var session = call("POST", base + "/preview-sessions", user, Map.of("requestId", UUID.randomUUID().toString(),
        "packageDigest", installed.digest(), "expectedGeneration", generation(browser.managementOrigin(), installed)), 200);
    assertEquals("ACTIVE", session.required("phase").asText());
    String sessionId = session.required("sessionId").asText();
    var page = URI.create(session.required("resourceBase").asText() + "frontend/index.html");
    assertEquals(URI.create(browser.pluginOrigin()).getAuthority(), page.getAuthority());
    try {
      var response = http.send(HttpRequest.newBuilder(page).timeout(Duration.ofSeconds(10)).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, response.statusCode());
      assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
      assertTrue(response.body().contains("机组持续告警") || response.body().contains("bridge.js"));
    } finally {
      call("POST", base + "/preview-sessions/" + sessionId + "/close", user, null, 202);
    }

    String phase = null;
    for (int attempt = 0; attempt < 30; attempt++) {
      phase = call("GET", base + "/preview-sessions/" + sessionId, user, null, 200).required("phase").asText();
      if ("CLOSED".equals(phase)) break;
      Thread.sleep(250);
    }
    assertEquals("CLOSED", phase);
    var preview = new LinkedHashMap<String, Object>();
    verifyPreviewFacts(sessionId, installed.space(), preview);
    preview.put("sessionId", sessionId);
    preview.put("packageDigest", installed.digest());
    preview.put("crossOriginPageLoaded", true);
    facts.put("alarmPackagePreview", preview);
  }

  private static void prepareStageExchangeSchema() throws Exception {
    // 仅在已经确认的专用夹具库应用当前业务迁移，其他运行的表保持原样。
    try (var connection = evidenceConnection()) {
      assertEquals("gewu_it", connection.getCatalog());
      var requiredTables = Set.of("task_stage_exchange_lane", "task_stage_exchange_delivery", "task_stage_exchange_revision",
          "task_stage_exchange_terminal", "task_stage_watermark_publication");
      var existing = new HashSet<String>();
      try (var tables = connection.getMetaData().getTables(connection.getCatalog(), null, "task_stage_%", new String[]{"TABLE"})) {
        while (tables.next()) existing.add(tables.getString("TABLE_NAME"));
      }
      if (existing.containsAll(requiredTables)) return;

      var runner = new org.apache.ibatis.jdbc.ScriptRunner(connection);
      runner.setLogWriter(null);
      runner.setErrorLogWriter(null);
      runner.setStopOnError(true);
      for (var migration : List.of("V028__task_stage_exchange.sql", "V029__task_stage_watermark_publication.sql")) {
        try (var reader = Files.newBufferedReader(SourcePolicy.root()
            .resolve("control-service/src/main/resources/db/migration/" + migration))) {
          runner.runScript(reader);
        }
      }
    }
  }

  private static void configureAlarmPlanner(Properties settings, B1InstallationScenario business,
      List<B1InstallationScenario> fixtures) throws Exception {
    var bindings = new ArrayList<Map<String, Object>>();
    for (int i = 0; i < fixtures.size(); i++) {
      String digest = fixtures.get(i).digest();
      var binding = new LinkedHashMap<String, Object>(Map.of("spaceId", business.space(), "packageDigest", digest,
          "configJson", ALARM_CONFIGS.get(i), "role", i == 0 ? "SOURCE" : i == 7 ? "SINK" : "OPERATOR"));
      if (i == 0 || i == 7) {
        binding.put("connectorProfile", i == 0 ? "sample-in" : "sample-out");
        binding.put("connectorDescriptorDigest", digest);
        if (i == 0) binding.put("retainedPartitionOutputs", List.of("out"));
      } else if (i <= 3) {
        binding.put("fusionSafe", true);
        if (i < 3) binding.put("retainedPartitionOutputs", List.of("out"));
      } else if (i == 4 || i == 6) {
        binding.put("independentScaling", true);
        binding.put("retainedPartitionOutputs", List.of("out"));
      } else {
        binding.put("retainedPartitionOutputs", List.of("out"));
      }
      bindings.add(binding);
    }
    var plan = new LinkedHashMap<String, Object>();
    plan.put("profile", "group-temperature-alarm-v1");
    plan.put("ordering", List.of("ordered", "unordered"));
    plan.put("time", List.of(STAGE_TIME));
    plan.put("publication", List.of("append", "complete-upsert"));
    plan.put("resourceClasses", List.of("default"));
    plan.put("exchange", Map.of("KEY_BY", List.of("ordered"), "FORWARD", List.of("ordered")));
    plan.put("changes", List.of("APPEND", "UPSERT"));
    plan.put("terminals", List.of("DISCARD_AUDITED"));
    plan.put("keyEncodings", List.of("device-key", "group-key"));
    plan.put("stateFormats", List.of(Map.of("kind", "VALUE", "codecId", "public-value-json", "version", "1")));
    plan.put("fixedRelations", List.of(Map.of("spaceId", business.space(), "resourceId", "rel-a",
        "descriptionJson", "{\"groups\":{\"G1\":[\"D1\",\"D2\"]}}")));
    plan.put("bindings", bindings);
    Files.writeString(Path.of(settings.getProperty("gewu.graph-workbench.profile-file")), JSON.writeValueAsString(plan));
  }

  private Map<String, Object> alarmGraph(String packageOrigin, List<B1InstallationScenario> fixtures) throws Exception {
    var nodes = new ArrayList<Map<String, String>>();
    var edges = new ArrayList<Map<String, Object>>();
    var terminals = List.of(Map.of("nodeId", ALARM_PACKAGES.get(1), "portId", "quality-error", "mode", "DISCARD_AUDITED"),
        Map.of("nodeId", ALARM_PACKAGES.get(3), "portId", "relation-error", "mode", "DISCARD_AUDITED"));
    for (int i = 0; i < fixtures.size(); i++) {
      String name = ALARM_PACKAGES.get(i);
      var fixture = fixtures.get(i);
      nodes.add(node(name, fixture.digest(), "gewu.industrial." + name, generation(packageOrigin, fixture),
          ALARM_CONFIGS.get(i)));
      if (i > 0) edges.add(edge("route-" + i, ALARM_PACKAGES.get(i - 1), name));
    }
    return Map.of("saveId", UUID.randomUUID().toString(), "expectedRevision", "0", "title", "机组持续温度告警",
        "graphJson", JSON.writeValueAsString(Map.of("nodes", nodes, "edges", edges, "terminals", terminals)),
        "editorStateJson", "{}");
  }

  private static Path alarmExecutionProfile(Path root, List<B1InstallationScenario> fixtures) throws Exception {
    return Files.writeString(root.resolve("execution-profile.json"), JSON.writeValueAsString(Map.of(
        "finiteSources", List.of(connector("sample-in", fixtures.get(0).digest())),
        "captureSinks", List.of(connector("sample-out", fixtures.get(7).digest())),
        "timeProfiles", List.of(wire(STAGE_TIME)), "orderingProfiles", List.of(wire("ordered"), wire("unordered")),
        "publicationProfiles", List.of(wire("append"), wire("complete-upsert")), "resourceClasses", List.of(wire("default")))));
  }

  @FunctionalInterface
  private interface ReplacementWorker {
    void start() throws Exception;
  }

  private record AlarmBoundary(JsonNode example, JsonNode pairs, String first) {}

  private JsonNode readAlarmContinuationGraph(String graphUrl, String user, Map<String, Object> facts) throws Exception {
    var reads = new ArrayList<Integer>();
    facts.put("continuationGraphReadStatuses", reads);
    for (int attempt = 0; attempt < 3; attempt++) {
      var response = exchange("GET", graphUrl, user, null);
      reads.add(response.statusCode());
      var body = JSON.readTree(response.body());
      if (response.statusCode() == 200) return body;

      // 查询失败后只重读原图，不保存新修订，也不据错误响应准备新的运行。
      assertEquals(503, response.statusCode(), response::body);
      assertEquals("GRAPH_RESULT_UNKNOWN", body.required("code").asText(), response::body);
      if (attempt < 2) TimeUnit.SECONDS.sleep(2);
    }
    throw new AssertionError("原告警图读取仍未取得结果: " + reads);
  }

  private void verifyAlarmRun(String origin, B1InstallationScenario business, String graph, String plan,
      String request, Map<String, Object> facts, boolean quotaOnly, Process original, ReplacementWorker replacement,
      Boolean splitWatermark, AlarmBoundary boundary)
      throws Exception {
    String user = business.userToken();
    String starts = origin + "/api/control/spaces/" + business.space() + "/sample-starts";
    var command = Map.of("requestId", request, "taskId", request, "graphId", graph,
        "graphRevision", "1", "planFingerprint", plan);
    facts.put("startRequestId", request);
    var started = exchange("POST", starts, user, command);
    if (started.statusCode() == 503 && "START_RESULT_UNKNOWN".equals(JSON.readTree(started.body()).path("code").asText())) {
      var priorStart = exchange("GET", starts + "/" + request, user, null);
      facts.put("originalStartQueryAfterUnknown", priorStart.statusCode());
      if (priorStart.statusCode() == 200) started = priorStart;
      else if (priorStart.statusCode() == 404) started = exchange("POST", starts, user, command);
    }
    assertTrue(Set.of(200, 202).contains(started.statusCode()), started::body);
    var run = JSON.readTree(started.body());
    facts.put("runId", run.required("runId"));
    facts.put("runScope", run.required("runScope"));
    facts.put("operationId", run.required("operationId").asText());
    String scope = run.required("runScope").asText();
    String base = starts + "/" + request;
    String input = base + "/time-input";
    String execution = input + "/execution";
    var registration = call("POST", input, user, Map.of("dependencies", wire("1"), "partitions",
        List.of(Map.of("id", "D1", "sourceEpoch", 1), Map.of("id", "D2", "sourceEpoch", 1)),
        "continuous", Map.of("segmentSize", 16, "maxRetainedPositions", 64)), 200);
    assertEquals(scope, registration.at("/binding/runScope").asText());
    var lanes = new TreeMap<String, String>();
    registration.required("lanes").forEach(lane -> lanes.put(lane.required("sourcePartition").asText(),
        lane.required("laneId").asText()));
    facts.put("registration", registration);
    JsonNode prepared = null;
    // 每轮引用预算有限，八个独立包需要续接原运行后才进入 PREPARED。
    for (int batch = 0; batch < ALARM_PACKAGES.size(); batch++) {
      var response = exchange("POST", base + "/prepare", user, null);
      prepared = JSON.readTree(response.body());
      if (response.statusCode() == 200) {
        assertEquals("PREPARED", prepared.required("phase").asText(), prepared::toString);
        break;
      }
      assertEquals(202, response.statusCode(), response::body);
      assertEquals("PREPARING", prepared.required("phase").asText(), prepared::toString);
    }
    assertNotNull(prepared);
    assertEquals("PREPARED", prepared.required("phase").asText());
    facts.put("preparedRun", prepared);
    recordFrozenAlarmPlan(facts);
    assertEquals("OPERATORS_PREPARED", prepareAlarmWorker(base, user, scope, facts).required("state").asText());
    var initial = call("POST", base + "/unit-authority", user, null, 200);
    assertEquals(2, initial.required("assignments").size(), "只有来源及捕获端点在首条 DATA 前持有固定 Unit");
    facts.put("initialEndpointAuthority", initial);
    assertEquals("RUNNING", call("POST", execution + "/activate", user, null, 200).at("/gate/mode").asText());

    if (boundary != null) {
      if (Boolean.getBoolean("wp10.condition-boundaries")) {
        verifyAlarmConditionBoundary(base, input, execution, user, scope, lanes, prepared, boundary, facts);
      } else {
        verifyAlarmTimingBoundary(base, input, execution, user, scope, lanes, prepared, boundary, facts);
      }
      return;
    }
    if (quotaOnly) {
      verifyAlarmExchangeLifetimeLimit(input, execution, user, scope, lanes, facts);
      var authority = call("GET", base + "/unit-authority", user, null, 200);
      var stopped = call("POST", execution + "/stop", user, Map.of(
          "runSpecFingerprint", prepared.required("runSpecFingerprint").asText(),
          "expectedGateRevision", authority.at("/gate/revision").asLong()), 200);
      assertEquals("STOPPED", stopped.required("phase").asText());
      // 有未到 R 的帧时仍按可续跑停止保存责任，夹具只关闭当前执行资源。
      facts.put("retainedQuotaRun", stopped);
      return;
    }

    if (splitWatermark != null) {
      verifyStandardAlarmWatermarks(base, input, execution, user, scope, lanes, prepared, splitWatermark, facts, null);
      return;
    }
    if (Boolean.getBoolean("wp10.active-alarm-takeover")) {
      assertNotNull(replacement, "告警恢复验收必须启动替代 Worker 进程");
      verifyStandardAlarmWatermarks(base, input, execution, user, scope, lanes, prepared, true, facts,
          () -> recoverAlarmWorker(base, execution, user, scope, original, replacement, facts));
      return;
    }
    if (Boolean.getBoolean("wp10.single-member-recovery")) {
      verifyPartialAlarmRecovery(base, input, execution, user, scope, lanes, prepared, facts);
      return;
    }

    // 缺少 D2 来源进度时，已有 D1 的 W 不能让整个机组提前结算。
    alarmInput(input, user, lanes, "D1", 1, "DATA", 0, "363.15", "GOOD");
    alarmInput(input, user, lanes, "D1", 2, "WATERMARK", 151_000, null, null);
    drainAlarm(execution, user, scope);
    var missing = call("GET", input, user, null, 200);
    var d2 = java.util.stream.StreamSupport.stream(missing.required("lanes").spliterator(), false)
        .filter(lane -> "D2".equals(lane.required("sourcePartition").asText())).findFirst().orElseThrow();
    assertEquals(0, d2.required("admitted").asLong());
    assertTrue(d2.path("settledWatermarkMillis").isNull() || d2.path("settledWatermarkMillis").isMissingNode());
    assertTrue(missing.at("/binding/safeWatermarkMillis").isNull()
        || missing.at("/binding/safeWatermarkMillis").isMissingNode());
    assertEquals(0, results(execution, user, scope).required("totalEffects").asInt());
    facts.put("registeredDependencyNeverReported", missing);

    alarmInput(input, user, lanes, "D2", 1, "DATA", 0, "361.15", "GOOD");
    drainAlarm(execution, user, scope);
    assertEquals(0, results(execution, user, scope).required("totalEffects").asInt());

    // W 到 151 秒分别确认 60 秒触发与 150 秒过期。过期只改变条件，保留活动告警。
    alarmInput(input, user, lanes, "D2", 2, "WATERMARK", 151_000, null, null);
    drainAlarm(execution, user, scope);
    var expired = results(execution, user, scope);
    assertEquals(1, expired.required("totalEffects").asInt(), expired::toString);
    var raised = EVENTS.decode(expired.at("/effects/0/eventPayload").asText()).payload().values();
    assertEquals(new TextValue("TRIGGERED"), raised.get("transition"));
    assertEquals(time(60_000), raised.get("effectiveTime"));
    facts.put("expiredButActive", expired);

    // 留下已提交而未到 R 的上游帧。换主必须从事务库接续该帧，不能重新接纳或提前发布。
    var accepted = alarmInput(input, user, lanes, "D1", 3, "DATA", 210_000, "363.15", "GOOD");
    assertEquals(accepted, alarmInput(input, user, lanes, "D1", 3, "DATA", 210_000, "363.15", "GOOD"));
    var interrupted = call("POST", execution + "/next", user, null, 200);
    assertEquals("COMMITTED", interrupted.required("state").asText(), interrupted::toString);
    var interruptedFrame = interrupted.at("/receipt/frame");
    var interruptedProof = Map.of("binding", interrupted.required("binding"), "frame", interruptedFrame);
    expectCode(call("POST", execution + "/capture", user, interruptedProof, 409),
        "TIME_EXECUTION_RECOVERY_CONFIRMATION_REQUIRED");
    facts.put("interruptedBeforeR", interrupted);

    if (migrateIndustrialState) {
      migrateIndustrialKey(run, base, user, "temperature-alarm-lifecycle", "G1", facts);
    } else {
      recoverAlarmWorker(base, execution, user, scope, original, replacement, facts);
    }
    assertEquals(expired, results(execution, user, scope));
    var replayed = call("POST", execution + "/next", user, null, 200);
    assertEquals("AWAITING_CONFIRMATION", replayed.required("state").asText(), replayed::toString);
    assertEquals(interruptedFrame, replayed.at("/receipt/frame"));
    var recoveredProof = Map.of("binding", replayed.required("binding"), "frame", interruptedFrame);
    assertTrue(call("POST", execution + "/confirm", user, recoveredProof, 200).required("recoveryConfirmed").asBoolean());
    facts.put("originalFrameConfirmedUnderNewAuthority", replayed);

    alarmInput(input, user, lanes, "D2", 3, "DATA", 210_000, "361.15", "GOOD");
    alarmInput(input, user, lanes, "D1", 4, "DATA", 220_000, "353.15", "GOOD");
    alarmInput(input, user, lanes, "D2", 4, "DATA", 220_000, "355.15", "GOOD");
    alarmInput(input, user, lanes, "D1", 5, "DATA", 221_000, "500", "BAD");
    alarmInput(input, user, lanes, "D2", 5, "DATA", 221_000, "350", "GOOD", "D3");
    alarmInput(input, user, lanes, "D1", 6, "WATERMARK", 230_000, null, null);
    alarmInput(input, user, lanes, "D2", 6, "WATERMARK", 230_000, null, null);
    drainAlarm(execution, user, scope);
    alarmInput(input, user, lanes, "D1", 7, "DATA", 100_000, "340", "GOOD");
    drainAlarm(execution, user, scope);
    var finalResults = results(execution, user, scope);
    assertEquals(2, finalResults.required("totalEffects").asInt(), finalResults::toString);
    var recovered = EVENTS.decode(finalResults.at("/effects/1/eventPayload").asText()).payload().values();
    assertEquals(new TextValue("RECOVERED"), recovered.get("transition"));
    assertEquals(time(220_000), recovered.get("effectiveTime"));
    assertEquals(new TextValue("G1"), recovered.get("groupId"));
    assertEquals(raised.get("episodeId"), recovered.get("episodeId"));
    assertNotEquals(raised.get("eventId"), recovered.get("eventId"));
    facts.put("results", finalResults);
    describeAlarmJournals(facts);

    var beforeStop = call("GET", base + "/unit-authority", user, null, 200);
    String spec = finalResults.required("runSpecFingerprint").asText();
    var stopped = call("POST", execution + "/stop", user, Map.of("runSpecFingerprint", spec,
        "expectedGateRevision", beforeStop.at("/gate/revision").asLong()), 200);
    assertEquals("STOPPED", stopped.required("phase").asText());
    facts.put("stop", stopped);
    try (var connection = evidenceConnection()) {
      connection.setReadOnly(true);
      var states = column(connection, "SELECT state FROM task_run_package_reference WHERE operation_id=?",
          facts.get("operationId").toString());
      // 暂停式停止只关闭宿主执行资源，原范围仍可恢复，因此继续保护包和帧。
      assertEquals(Collections.nCopies(8, "ACQUIRED"), states);
      assertEquals(List.of("CLOSED"), column(connection, "SELECT state FROM task_worker_preparation WHERE operation_id=?",
          facts.get("operationId").toString()));
      facts.put("retainedScopeReferences", states);
    }
  }

  private void recoverAlarmWorker(String base, String execution, String user, String scope, Process original,
      ReplacementWorker replacement, Map<String, Object> facts) throws Exception {
    var before = call("GET", base + "/unit-authority", user, null, 200);
    long originalPid = original.pid();
    original.destroyForcibly();
    assertTrue(original.waitFor(10, TimeUnit.SECONDS));
    replacement.start();
    facts.put("exitedWorkerPid", originalPid);
    activateAlarmRecovery(base, execution, user, scope, before, facts);
  }

  private void activateAlarmRecovery(String base, String execution, String user, String scope, JsonNode before,
      Map<String, Object> facts) throws Exception {
    String recoveryId = "alarm-takeover-" + UUID.randomUUID();
    var fenced = call("POST", execution + "/recoveries", user, Map.of("recoveryId", recoveryId,
        "expectedGateRevision", before.at("/gate/revision").asLong()), 200);
    assertEquals("FENCED", fenced.required("state").asText(), fenced::toString);
    var active = call("POST", execution + "/recoveries/" + recoveryId + "/advance", user, null, 200);
    assertEquals("ACTIVE", active.required("state").asText(), active::toString);
    assertEquals(scope, active.required("runScope").asText());

    var after = call("GET", base + "/unit-authority", user, null, 200);
    assertNotEquals(before.at("/gate/sessionId"), after.at("/gate/sessionId"));
    facts.put("fence", fenced);
    facts.put("recovery", active);
    facts.put("authorityBeforeRecovery", before);
    facts.put("authorityAfterRecovery", after);
  }

  private void verifyAlarmTimingBoundary(String base, String input, String execution, String user, String scope,
      Map<String, String> lanes, JsonNode prepared, AlarmBoundary boundary, Map<String, Object> facts) throws Exception {
    var initial = boundary.example().required("data").get(0);
    var transition = boundary.example().required("data").get(1);
    var high = boundary.pairs().required(initial.get(2).asText());
    var low = boundary.pairs().required(transition.get(2).asText());
    long at = transition.get(1).asLong() * 1000;
    var order = "D1".equals(boundary.first()) ? List.of("D1", "D2") : List.of("D2", "D1");
    var positions = new HashMap<String, Integer>();
    String operation = facts.get("operationId").toString();
    for (String device : order) {
      alarmInput(input, user, lanes, device, positions.merge(device, 1, Integer::sum), "DATA",
          initial.get(1).asLong() * 1000, high.required(device).asText(), "GOOD");
    }

    // 过期同刻先给一个成员，水位线相等时仍允许另一成员补齐；截止同刻则先观察一次精确水位线。
    if (at == 150_000) alarmInput(input, user, lanes, boundary.first(),
        positions.merge(boundary.first(), 1, Integer::sum), "DATA", at, low.required(boundary.first()).asText(), "GOOD");
    if (at >= 60_000) {
      for (String device : order) alarmInput(input, user, lanes, device, positions.merge(device, 1, Integer::sum),
          "WATERMARK", at, null, null);
      drainAlarm(execution, user, scope);
      var progress = call("GET", input, user, null, 200);
      assertEquals(ORIGIN + at, progress.at("/binding/safeWatermarkMillis").asLong());
      var atBoundary = results(execution, user, scope);
      assertEquals(at == 60_000 ? 0 : 1, atBoundary.required("totalEffects").asInt());
      assertFalse(storedStageInputs(operation).stream().anyMatch(event ->
          "group-temperature-condition".equals(event.recordKind()) && time(at).equals(event.eventTime())));
      facts.put("atEqualWatermark", Map.of("progress", progress, "captured", atBoundary));
    }
    for (String device : at == 150_000 ? order.subList(1, 2) : order) {
      alarmInput(input, user, lanes, device, positions.merge(device, 1, Integer::sum), "DATA", at,
          low.required(device).asText(), "GOOD");
    }

    long closeAt = at >= 60_000 ? at + 1 : 200_000;
    for (String device : order) alarmInput(input, user, lanes, device, positions.merge(device, 1, Integer::sum),
        "WATERMARK", closeAt, null, null);
    drainAlarm(execution, user, scope);
    var conditions = new LinkedHashMap<Long, String>();
    for (var expected : boundary.example().required("expectedConditions")) {
      long effective = expected.get(0).asLong() * 1000;
      var fields = storedAlarmCondition(operation, effective).payload().values();
      assertEquals(new BooleanValue(true), fields.get("membersComplete"));
      var observed = ((TextValue) fields.get("condition")).value();
      assertEquals(expected.get(1).asText(), observed);
      conditions.put(effective, observed);
    }
    facts.put("conditionChanges", conditions);
    facts.put("sealedThroughMillis", closeAt);
    facts.put("arrivalOrder", order);

    assertAlarmBoundaryResultsAndStop(base, execution, user, scope, prepared, boundary.example().required("events"), facts);
  }

  private void verifyAlarmConditionBoundary(String base, String input, String execution, String user, String scope,
      Map<String, String> lanes, JsonNode prepared, AlarmBoundary boundary, Map<String, Object> facts) throws Exception {
    var scenario = boundary.example();
    String operation = facts.get("operationId").toString();
    var pairs = new HashMap<String, JsonNode>();
    var singles = new HashMap<String, JsonNode>();
    scenario.required("data").forEach(row -> pairs.put(row.get(0).asText(), row));
    scenario.path("singleData").forEach(row -> singles.put(row.get(0).asText(), row));
    var positions = new HashMap<String, Integer>();
    var submitted = new LinkedHashMap<String, JsonNode>();
    JsonNode beforeLate = null;
    Map<Long, EventRecord> beforeLateConditions = null;
    for (var step : scenario.required("steps")) {
      String action = step.get(0).asText();
      if ("ADVANCE_ALL".equals(action)) {
        long watermark = step.get(1).asLong() * 1000;
        for (String device : lanes.keySet()) {
          alarmInput(input, user, lanes, device, positions.merge(device, 1, Integer::sum), "WATERMARK", watermark, null, null);
        }
        drainAlarm(execution, user, scope);
        assertEquals(ORIGIN + watermark, call("GET", input, user, null, 200).at("/binding/safeWatermarkMillis").asLong());
        facts.put("sealedThroughMillis", watermark);
        continue;
      }

      assertEquals("DATA", action);
      String sample = step.get(1).asText();
      if ("lateFalse".equals(sample)) {
        assertEquals(ORIGIN + 200_000,
            call("GET", input, user, null, 200).at("/binding/safeWatermarkMillis").asLong());
        beforeLate = results(execution, user, scope);
        assertEquals(1, beforeLate.required("totalEffects").asInt());
        beforeLateConditions = storedAlarmConditions(operation);
      }
      if (singles.containsKey(sample)) {
        var row = singles.get(sample);
        String device = row.get(2).asText();
        submitted.put(sample, alarmInput(input, user, lanes, device, positions.merge(device, 1, Integer::sum), "DATA",
            row.get(1).asLong() * 1000, row.get(3).asText(), row.get(4).asText()));
      } else {
        var row = pairs.get(sample);
        var values = boundary.pairs().required(row.get(2).asText());
        for (String device : lanes.keySet()) {
          submitted.put(sample + "-" + device, alarmInput(input, user, lanes, device, positions.merge(device, 1, Integer::sum),
              "DATA", row.get(1).asLong() * 1000, values.required(device).asText(), "GOOD"));
        }
      }
    }
    facts.put("sourceReceipts", submitted);

    if (beforeLate != null) {
      verifyNoRevisionAfterSealedAlarm(input, execution, user, scope, operation, lanes, positions,
          boundary.pairs().required("low"), submitted, beforeLate, beforeLateConditions, facts);
    }
    var conditions = storedAlarmConditions(operation);
    var observations = new ArrayList<Map<String, Object>>();
    for (var expected : scenario.required("expectedConditions")) {
      long at = expected.get(0).asLong() * 1000;
      String condition = expected.get(1).asText();
      // 坏值时刻的 TRUE 是持续状态的观察点，不能由坏样本改写最后一个有效修订。
      long revisionTime = singles.containsKey("badLow") && at == 90_000 ? 0 : at;
      var entry = conditions.floorEntry(at);
      assertNotNull(entry, "找不到已结算的机组条件");
      assertEquals(revisionTime, entry.getKey());
      var fields = entry.getValue().payload().values();
      assertEquals(new TextValue(condition), fields.get("condition"));
      assertEquals(new BooleanValue(!"UNKNOWN".equals(condition)), fields.get("membersComplete"));
      if (pairs.containsKey("eq")) assertDecimal("85", fields.get("meanTemperature"));
      observations.add(Map.of("observedAtMillis", at, "effectiveMillis", revisionTime, "condition", condition));
    }
    facts.put("conditionObservations", observations);
    try (var connection = evidenceConnection()) {
      connection.setReadOnly(true);
      var audits = column(connection, "SELECT payload FROM task_stage_exchange_terminal WHERE operation_id=?", operation);
      assertEquals(singles.containsKey("badLow") ? 1 : 0, audits.size());
      for (var payload : audits) {
        var record = EVENTS.decode(payload);
        assertEquals(time(90_000), record.eventTime());
        assertEquals(new TextValue("D1"), record.payload().values().get("deviceId"));
        assertEquals(new TextValue("D1-2"), record.payload().values().get("sourceEventId"));
        assertEquals(new TextValue("BAD_QUALITY"), record.payload().values().get("reason"));
      }
      facts.put("auditedTerminals", audits.stream().map(JSON::readTree).toList());
    }
    assertAlarmBoundaryResultsAndStop(base, execution, user, scope, prepared, scenario.required("events"), facts);
  }

  private void verifyNoRevisionAfterSealedAlarm(String input, String execution, String user, String scope,
      String operation, Map<String, String> lanes, Map<String, Integer> positions, JsonNode low,
      Map<String, JsonNode> submitted, JsonNode beforeLate, Map<Long, EventRecord> beforeLateConditions,
      Map<String, Object> facts) throws Exception {
    var replays = new TreeMap<String, JsonNode>();
    var expectedDiscards = new TreeSet<String>();
    var atClosedBoundary = new TreeMap<String, JsonNode>();

    // W240 已证明 t=200 封闭。重传 t=100 原身份，再以新的输入身份补报 t=200。
    assertEquals(ORIGIN + 240_000, call("GET", input, user, null, 200).at("/binding/safeWatermarkMillis").asLong());
    for (String device : lanes.keySet()) {
      var original = submitted.get("lateFalse-" + device);
      int position = original.required("laneSequence").asInt();
      var replayed = alarmInput(input, user, lanes, device, position, "DATA", 100_000, low.required(device).asText(), "GOOD");
      assertEquals(original.required("digest"), replayed.required("digest"));
      expectedDiscards.add(device + "-" + position + ":LATE");
      replays.put(device, replayed);

      int boundaryPosition = positions.merge(device, 1, Integer::sum);
      atClosedBoundary.put(device, alarmInput(input, user, lanes, device, boundaryPosition, "DATA",
          200_000, low.required(device).asText(), "GOOD"));
      expectedDiscards.add(device + "-" + boundaryPosition + ":LATE");
    }
    drainAlarm(execution, user, scope);

    var after = results(execution, user, scope);
    assertEquals(projectedResults(beforeLate), projectedResults(after));
    assertEquals(beforeLateConditions, storedAlarmConditions(operation));
    try (var connection = evidenceConnection()) {
      connection.setReadOnly(true);
      var discards = column(connection, "SELECT CONCAT(delivery_id, ':', reason) FROM task_time_input_discard"
          + " WHERE operation_id=? ORDER BY delivery_id", operation);
      assertEquals(List.copyOf(expectedDiscards), discards);
      facts.put("sourceDiscards", discards);
    }
    facts.put("beforeLate", beforeLate);
    facts.put("lateReplayReceipts", replays);
    facts.put("closedBoundaryReceipts", atClosedBoundary);
    facts.put("unchangedConditionChanges", beforeLateConditions.keySet());
  }

  private static NavigableMap<Long, EventRecord> storedAlarmConditions(String operation) throws Exception {
    var conditions = new TreeMap<Long, EventRecord>();
    for (var event : storedStageInputs(operation)) {
      if ("group-temperature-condition".equals(event.recordKind())) {
        assertNull(conditions.put(event.eventTime().instant().toEpochMilli() - ORIGIN, event));
      }
    }
    return conditions;
  }

  private void assertAlarmBoundaryResultsAndStop(String base, String execution, String user, String scope,
      JsonNode prepared, JsonNode expectedEvents, Map<String, Object> facts) throws Exception {
    var captured = results(execution, user, scope);
    assertEquals(expectedEvents.size(), captured.required("totalEffects").asInt());
    var identities = new HashSet<PublicValue>();
    var episodes = new HashSet<PublicValue>();
    for (int index = 0; index < expectedEvents.size(); index++) {
      var expected = expectedEvents.get(index);
      var fields = EVENTS.decode(captured.required("effects").get(index).required("eventPayload").asText()).payload().values();
      assertEquals(new TextValue(expected.get(0).asText()), fields.get("transition"));
      assertEquals(time(expected.get(1).asLong() * 1000), fields.get("effectiveTime"));
      assertTrue(identities.add(fields.get("eventId")), "同一有效时间的触发和恢复仍有不同业务身份");
      episodes.add(fields.get("episodeId"));
    }
    assertEquals(expectedEvents.isEmpty() ? 0 : 1, episodes.size());
    facts.put("results", captured);
    var authority = call("GET", base + "/unit-authority", user, null, 200);
    var stopped = call("POST", execution + "/stop", user, Map.of(
        "runSpecFingerprint", prepared.required("runSpecFingerprint").asText(),
        "expectedGateRevision", authority.at("/gate/revision").asLong()), 200);
    assertEquals("STOPPED", stopped.required("phase").asText());
    facts.put("stopped", stopped);
  }

  private void verifyStandardAlarmWatermarks(String base, String input, String execution, String user, String scope,
      Map<String, String> lanes, JsonNode prepared, boolean split, Map<String, Object> facts,
      ReplacementWorker takeover) throws Exception {
    alarmInput(input, user, lanes, "D1", 1, "DATA", 0, "363.15", "GOOD");
    alarmInput(input, user, lanes, "D2", 1, "DATA", 0, "361.15", "GOOD");
    int nextPosition = 2;
    JsonNode firstEffect = null;
    Map<String, Object> originalFrame = null;
    if (split) {
      for (String lane : lanes.keySet()) alarmInput(input, user, lanes, lane, nextPosition, "WATERMARK", 61_000, null, null);
      nextPosition++;
      drainAlarm(execution, user, scope);
      var first = results(execution, user, scope);
      assertEquals(1, first.required("totalEffects").asInt());
      facts.put("capturedAtW61", first);
      firstEffect = first.at("/effects/0");
      if (takeover != null) {
        // 先从权威捕获取回已到 R 的触发帧，随后真实退出，替代 Worker 才接收低温条件。
        String operation = facts.get("operationId").toString();
        String effect = firstEffect.required("effectId").asText();
        originalFrame = confirmedCaptureFrame(operation, effect);
        takeover.start();
        var afterTakeover = results(execution, user, scope);
        assertEquals(1, afterTakeover.required("totalEffects").asInt());
        assertEquals(firstEffect, afterTakeover.at("/effects/0"));
        assertEquals(originalFrame, confirmedCaptureFrame(operation, effect));
        facts.put("captureAfterTakeover", afterTakeover);
        facts.put("triggerFrameAtTakeover", originalFrame);
      }
    }

    alarmInput(input, user, lanes, "D1", nextPosition, "DATA", 70_000, "353.15", "GOOD");
    alarmInput(input, user, lanes, "D2", nextPosition, "DATA", 70_000, "355.15", "GOOD");
    for (String lane : lanes.keySet()) alarmInput(input, user, lanes, lane, nextPosition + 1, "WATERMARK", 200_000, null, null);
    drainAlarm(execution, user, scope);
    var captured = results(execution, user, scope);
    verifyStandardAlarmOutputs(captured);
    if (firstEffect != null) assertEquals(firstEffect, captured.at("/effects/0"));
    if (takeover != null) {
      String operation = facts.get("operationId").toString();
      assertEquals(originalFrame, confirmedCaptureFrame(operation, firstEffect.required("effectId").asText()));
      facts.put("recoveryCaptureFrame", confirmedCaptureFrame(operation,
          captured.at("/effects/1/effectId").asText()));
    }
    facts.put("results", captured);
    stopStandardAlarmRun(base, execution, user, prepared, facts);
  }

  private void stopStandardAlarmRun(String base, String execution, String user, JsonNode prepared,
      Map<String, Object> facts) throws Exception {
    var beforeStop = call("GET", base + "/unit-authority", user, null, 200);
    var stopped = call("POST", execution + "/stop", user, Map.of(
        "runSpecFingerprint", prepared.required("runSpecFingerprint").asText(),
        "expectedGateRevision", beforeStop.at("/gate/revision").asLong()), 200);
    assertEquals("STOPPED", stopped.required("phase").asText());
    facts.put("stopped", stopped);
  }

  private static void verifyStandardAlarmOutputs(JsonNode captured) {
    assertEquals(2, captured.required("totalEffects").asInt());
    var trigger = EVENTS.decode(captured.at("/effects/0/eventPayload").asText()).payload().values();
    var recovery = EVENTS.decode(captured.at("/effects/1/eventPayload").asText()).payload().values();
    assertEquals(new TextValue("TRIGGERED"), trigger.get("transition"));
    assertEquals(new TextValue("RECOVERED"), recovery.get("transition"));
    assertEquals(time(60_000), trigger.get("effectiveTime"));
    assertEquals(time(70_000), recovery.get("effectiveTime"));
    assertEquals(trigger.get("episodeId"), recovery.get("episodeId"));
    assertNotEquals(trigger.get("eventId"), recovery.get("eventId"));
    assertNotEquals(captured.at("/effects/0/effectId"), captured.at("/effects/1/effectId"));
  }

  private static Map<String, Object> confirmedCaptureFrame(String operation, String effect) throws Exception {
    try (var connection = evidenceConnection()) {
      connection.setReadOnly(true);
      try (var capture = connection.prepareStatement("SELECT stage_id,unit_id,state_seq,frame_digest"
          + " FROM task_time_capture WHERE operation_id=? AND effect_id=?")) {
        capture.setString(1, operation);
        capture.setString(2, effect);
        try (var row = capture.executeQuery()) {
          assertTrue(row.next(), "已捕获效果应能定位原状态帧");
          String stage = row.getString("stage_id");
          String unit = row.getString("unit_id");
          String sequence = row.getString("state_seq");
          String digest = row.getString("frame_digest");
          assertFalse(row.next());

          assertEquals(List.of(digest), column(connection, "SELECT frame_digest FROM task_time_execution_frame"
              + " WHERE operation_id=? AND stage_id=? AND unit_id=? AND state_seq=?", operation, stage, unit, sequence));
          var confirmed = column(connection, "SELECT confirmed_seq FROM task_time_execution_head"
              + " WHERE operation_id=? AND stage_id=? AND unit_id=?", operation, stage, unit);
          assertEquals(1, confirmed.size());
          assertTrue(Long.parseLong(confirmed.get(0)) >= Long.parseLong(sequence), "捕获不得越过恢复确认前沿 R");
          return Map.of("stageId", stage, "unitId", unit, "stateSeq", Long.parseLong(sequence),
              "frameDigest", digest, "effectId", effect);
        }
      }
    }
  }

  private void verifyPartialAlarmRecovery(String base, String input, String execution, String user, String scope,
      Map<String, String> lanes, JsonNode prepared, Map<String, Object> facts) throws Exception {
    var operation = facts.get("operationId").toString();
    alarmInput(input, user, lanes, "D1", 1, "DATA", 0, "363.15", "GOOD");
    alarmInput(input, user, lanes, "D2", 1, "DATA", 0, "361.15", "GOOD");
    for (String lane : lanes.keySet()) alarmInput(input, user, lanes, lane, 2, "WATERMARK", 200_000, null, null);
    drainAlarm(execution, user, scope);
    var expired = results(execution, user, scope);
    assertEquals(1, expired.required("totalEffects").asInt());
    var raisedEffect = expired.at("/effects/0");
    var raised = EVENTS.decode(raisedEffect.required("eventPayload").asText()).payload().values();
    assertEquals(time(60_000), raised.get("effectiveTime"));
    assertEquals(new TextValue("TRIGGERED"), raised.get("transition"));
    assertEquals(new TextValue("UNKNOWN"), storedAlarmCondition(operation, 150_000).payload().values().get("condition"));
    facts.put("expiredButActive", expired);

    // D1 已有低温证据，D2 仍过期。两个 Lane 都推进，排除等待水位线造成的假阴性。
    alarmInput(input, user, lanes, "D1", 3, "DATA", 210_000, "353.15", "GOOD");
    alarmInput(input, user, lanes, "D1", 4, "WATERMARK", 211_000, null, null);
    alarmInput(input, user, lanes, "D2", 3, "WATERMARK", 211_000, null, null);
    drainAlarm(execution, user, scope);
    var afterOne = results(execution, user, scope);
    assertEquals(1, afterOne.required("totalEffects").asInt());
    assertEquals(raisedEffect, afterOne.at("/effects/0"));
    var condition = storedAlarmCondition(operation, 210_000);
    var fields = condition.payload().values();
    assertEquals(new TextValue("UNKNOWN"), fields.get("condition"));
    assertEquals(new BooleanValue(false), fields.get("membersComplete"));
    assertEquals(NullValue.INSTANCE, fields.get("meanTemperature"));
    var members = new TreeMap<String, String>();
    for (var value : ((ListValue) fields.get("members")).values()) {
      var member = ((ObjectValue) value).values();
      members.put(((TextValue) member.get("deviceId")).value(), ((TextValue) member.get("status")).value());
    }
    assertEquals(Map.of("D1", "GOOD", "D2", "EXPIRED"), members);
    facts.put("singleRecoveredMember", Map.of("effectiveMillis", 210_000, "condition", "UNKNOWN",
        "members", members, "capturedEffects", afterOne));

    alarmInput(input, user, lanes, "D1", 5, "DATA", 220_000, "353.15", "GOOD");
    alarmInput(input, user, lanes, "D2", 4, "DATA", 220_000, "355.15", "GOOD");
    alarmInput(input, user, lanes, "D1", 6, "WATERMARK", 230_000, null, null);
    alarmInput(input, user, lanes, "D2", 5, "WATERMARK", 230_000, null, null);
    drainAlarm(execution, user, scope);
    var finalResults = results(execution, user, scope);
    assertEquals(2, finalResults.required("totalEffects").asInt());
    assertEquals(raisedEffect, finalResults.at("/effects/0"));
    var recovered = EVENTS.decode(finalResults.at("/effects/1/eventPayload").asText()).payload().values();
    assertEquals(new TextValue("RECOVERED"), recovered.get("transition"));
    assertEquals(time(220_000), recovered.get("effectiveTime"));
    assertEquals(raised.get("episodeId"), recovered.get("episodeId"));
    facts.put("results", finalResults);

    var beforeStop = call("GET", base + "/unit-authority", user, null, 200);
    var stopped = call("POST", execution + "/stop", user, Map.of(
        "runSpecFingerprint", prepared.required("runSpecFingerprint").asText(),
        "expectedGateRevision", beforeStop.at("/gate/revision").asLong()), 200);
    assertEquals("STOPPED", stopped.required("phase").asText());
    facts.put("stopped", stopped);
  }

  private static EventRecord storedAlarmCondition(String operation, long at) throws Exception {
    var matching = storedStageInputs(operation).stream()
        .filter(event -> "group-temperature-condition".equals(event.recordKind()) && time(at).equals(event.eventTime()))
        .toList();
    assertEquals(1, matching.size(), "同一有效时间应只有一项已接管的机组条件修订");
    return matching.get(0);
  }

  private static List<EventRecord> storedStageInputs(String operation) throws Exception {
    var events = new ArrayList<EventRecord>();
    var codec = new EventRecordJsonCodec();
    try (var connection = evidenceConnection()) {
      connection.setReadOnly(true);
      for (String payload : column(connection,
          "SELECT input_payload FROM task_stage_exchange_delivery WHERE operation_id=?", operation)) {
        var input = JSON.readTree(payload).path("eventPayload");
        if (input.isString()) events.add(codec.decode(input.asText()));
      }
    }
    return events;
  }

  private void verifyAlarmExchangeLifetimeLimit(String input, String execution, String user, String scope,
      Map<String, String> lanes, Map<String, Object> facts) throws Exception {
    // 用真实 DATA 到正式交换填满一格。即使下游已处理，累计位置仍需保留用来核对原帧。
    alarmInput(input, user, lanes, "D1", 1, "DATA", 0, "363.15", "GOOD");
    drainAlarm(execution, user, scope);
    alarmInput(input, user, lanes, "D1", 2, "DATA", 1, "361.15", "GOOD");
    var committed = call("POST", execution + "/next", user, null, 200);
    assertEquals("COMMITTED", committed.required("state").asText(), committed::toString);
    var frame = committed.at("/receipt/frame");
    var proof = Map.of("binding", committed.required("binding"), "frame", frame);
    expectCode(call("POST", execution + "/confirm", user, proof, 429), "STAGE_EXCHANGE_RETENTION_QUOTA");
    var replay = call("POST", execution + "/next", user, null, 200);
    assertEquals("AWAITING_CONFIRMATION", replay.required("state").asText(), replay::toString);
    assertEquals(frame, replay.at("/receipt/frame"));
    expectCode(call("POST", execution + "/capture", user, proof, 409),
        "TIME_EXECUTION_RECOVERY_CONFIRMATION_REQUIRED");
    assertEquals(0, results(execution, user, scope).required("totalEffects").asInt());

    var operation = facts.get("operationId").toString();
    try (var connection = evidenceConnection()) {
      connection.setReadOnly(true);
      assertEquals(1, column(connection, "SELECT delivery_id FROM task_stage_exchange_delivery WHERE operation_id=?",
          operation).size());
      assertEquals(List.of("1"), column(connection, "SELECT admitted FROM task_stage_exchange_lane WHERE operation_id=?",
          operation));
      assertEquals(List.of("1"), column(connection, "SELECT settled FROM task_stage_exchange_lane WHERE operation_id=?",
          operation));
      String unit = proof.get("binding").at("/unitId/value").asText();
      try (var query = connection.prepareStatement(
          "SELECT state_seq,confirmed_seq FROM task_time_execution_head WHERE operation_id=? AND unit_id=?")) {
        query.setString(1, operation);
        query.setString(2, unit);
        try (var rows = query.executeQuery()) {
          assertTrue(rows.next());
          assertEquals(2, rows.getLong(1));
          assertEquals(1, rows.getLong(2));
        }
      }
    }
    facts.put("exchangeQuota", Map.of("configuredLifetimeLimit", 1, "admitted", 1, "settled", 1,
        "originalFrame", frame, "stateSeq", 2, "recoveryConfirmedSeq", 1, "capturedEffects", 0));
  }


  private JsonNode alarmInput(String input, String user, Map<String, String> lanes, String partition, int sequence,
      String kind, long millis, String value, String quality) throws Exception {
    return alarmInput(input, user, lanes, partition, sequence, kind, millis, value, quality, partition);
  }

  private JsonNode prepareAlarmWorker(String base, String user, String scope, Map<String, Object> facts) throws Exception {
    var url = base + "/worker-preparation";
    for (int attempt = 0; ; attempt++) {
      var response = exchange("POST", url, user, null);
      var body = JSON.readTree(response.body());
      if (response.statusCode() == 200) return body;
      String code = body.path("code").asText();
      assertTrue(attempt < 3 && Set.of("WORKER_PACKAGE_NOT_AVAILABLE", "WORKER_PREPARATION_RESULT_UNKNOWN").contains(code),
          response::body);

      // 瞬时材料读取失败只复用原启动。控制面仍按原 preparation 命令身份查证 Worker。
      var prior = call("GET", base, user, null, 200);
      assertEquals(scope, prior.required("runScope").asText());
      assertEquals("PREPARED", prior.required("phase").asText());
      facts.put("workerPreparationRetriedOnOriginalRun", attempt + 1);
      Thread.sleep(500);
    }
  }

  private static void recordFrozenAlarmPlan(Map<String, Object> facts) throws Exception {
    recordFrozenStagePlan(facts, 6, 5, 2);
  }

  private static void recordFrozenStagePlan(Map<String, Object> facts, int stages, int exchanges, int stateful) throws Exception {
    try (var connection = evidenceConnection(); var query = connection.prepareStatement(
        "SELECT plan_payload_digest,plan_payload,run_spec_fingerprint FROM task_run_start WHERE operation_id=?")) {
      connection.setReadOnly(true);
      query.setString(1, facts.get("operationId").toString());
      try (var rows = query.executeQuery()) {
        assertTrue(rows.next());
        var frozen = new ExecutionPlanCodec.Frozen(new PackageDigest(rows.getString(1)), rows.getString(2));
        var plan = ExecutionPlanCodec.read(frozen);
        assertEquals(stages, plan.stages().size());
        assertEquals(exchanges, plan.exchanges().size());
        assertEquals(stateful, plan.nodes().stream().filter(node -> !node.resolved().stateDescriptors().isEmpty()).count());
        assertEquals(frozen, ExecutionPlanCodec.freeze(plan));
        facts.put("frozenPlan", Map.of("digest", frozen.digest().value(), "payload", frozen.payload(),
            "runSpecFingerprint", rows.getString(3)));
        assertFalse(rows.next());
      }
    }
  }

  private JsonNode alarmInput(String input, String user, Map<String, String> lanes, String partition, int sequence,
      String kind, long millis, String value, String quality, String device) throws Exception {
    var position = Map.of("sourcePartition", wire(partition), "sourceEpoch", 1, "sourcePosition", sequence,
        "laneId", wire(lanes.get(partition)), "laneSequence", sequence);
    var record = new LinkedHashMap<String, Object>();
    String identity = partition + "-" + sequence;
    record.put("kind", kind);
    record.put("position", position);
    record.put("deliveryId", wire(identity));
    record.put("watermark", "WATERMARK".equals(kind) ? stamp(millis) : null);
    record.put("eventPayload", value == null ? null : event(identity, device, millis, new BigDecimal(value), quality));
    return call("POST", input + "/records", user, Map.of("dependencies", wire("1"), "input", record), 200);
  }

  private void drainAlarm(String execution, String user, String scope) throws Exception {
    var confirmed = new LinkedHashMap<String, Map<String, JsonNode>>();
    for (int rounds = 0; rounds < 160; rounds++) {
      var next = call("POST", execution + "/next", user, null, 200);
      String state = next.required("state").asText();
      if ("WAITING".equals(state)) {
        for (var proof : confirmed.values()) capture(execution, user, proof);
        return;
      }
      if ("SOURCE_PROGRESS_SETTLED".equals(state)) continue;
      assertTrue(Set.of("COMMITTED", "AWAITING_CONFIRMATION").contains(state), next::toString);
      var binding = next.required("binding");
      var frame = next.at("/receipt/frame");
      assertEquals(scope, binding.at("/runScope/value").asText());
      var proof = Map.of("binding", binding, "frame", frame);
      expectCode(call("POST", execution + "/capture", user, proof, 409),
          "TIME_EXECUTION_RECOVERY_CONFIRMATION_REQUIRED");
      assertTrue(call("POST", execution + "/confirm", user, proof, 200).required("recoveryConfirmed").asBoolean());
      assertNull(confirmed.put(frame.at("/digest/value").asText(), proof), "同一帧只能推进一次");
    }
    fail("机组告警夹具在约定轮次内未结算");
  }

  private static void describeAlarmJournals(Map<String, Object> facts) throws Exception {
    String operation = facts.get("operationId").toString();
    try (var connection = evidenceConnection()) {
      connection.setReadOnly(true);
      var terminals = column(connection, "SELECT payload FROM task_stage_exchange_terminal WHERE operation_id=?", operation);
      assertEquals(2, terminals.size());
      facts.put("auditedTerminals", terminals.stream().map(JSON::readTree).toList());
      var discards = column(connection, "SELECT reason FROM task_time_input_discard WHERE operation_id=?", operation);
      assertEquals(List.of("LATE"), discards);
      facts.put("sourceDiscards", discards);
      var fronts = new ArrayList<Map<String, Object>>();
      try (var query = connection.prepareStatement("SELECT exchange_id,admitted,settled,settled_watermark"
          + " FROM task_stage_exchange_lane WHERE operation_id=? ORDER BY exchange_id")) {
        query.setString(1, operation);
        try (var rows = query.executeQuery()) {
          while (rows.next()) {
            assertEquals(rows.getLong(2), rows.getLong(3));
            assertEquals(ORIGIN + 230_000, rows.getLong(4));
            fronts.add(Map.of("exchange", rows.getString(1), "admitted", rows.getLong(2), "settled", rows.getLong(3),
                "watermark", rows.getLong(4)));
          }
        }
      }
      assertTrue(fronts.size() >= 3);
      facts.put("stageExchangeFrontiers", fronts);

      var publications = new TreeMap<Long, List<Integer>>();
      try (var query = connection.prepareStatement("SELECT watermark_millis,acknowledged_units"
          + " FROM task_stage_watermark_publication WHERE operation_id=? ORDER BY watermark_millis,acknowledged_units")) {
        query.setString(1, operation);
        try (var rows = query.executeQuery()) {
          while (rows.next()) publications.computeIfAbsent(rows.getLong(1) - ORIGIN, ignored -> new ArrayList<>())
              .add(rows.getInt(2));
        }
      }
      assertEquals(Map.of(151_000L, List.of(1, 1, 1, 2), 230_000L, List.of(1, 1, 1, 3)), publications);
      facts.put("stageWatermarkPublicationCohorts", publications);

      var confirmedUnits = new ArrayList<Map<String, Object>>();
      try (var query = connection.prepareStatement("SELECT stage_id,unit_id,state_seq,confirmed_seq,confirmed_digest"
          + " FROM task_time_execution_head WHERE operation_id=? ORDER BY stage_id,unit_id")) {
        query.setString(1, operation);
        try (var rows = query.executeQuery()) {
          while (rows.next()) {
            assertEquals(rows.getLong(3), rows.getLong(4));
            confirmedUnits.add(Map.of("stageId", rows.getString(1), "unitId", rows.getString(2),
                "stateSeq", rows.getLong(3), "recoveryConfirmedSeq", rows.getLong(4), "frameDigest", rows.getString(5)));
          }
        }
      }
      assertTrue(confirmedUnits.size() >= 6);
      facts.put("confirmedStageUnits", confirmedUnits);
      var original = new HashSet<>(column(connection,
          "SELECT frame_digest FROM task_time_execution_frame WHERE operation_id=?", operation));
      assertTrue(original.size() > 15);
      var exchangePayloads = new ArrayList<Map<String, Object>>();
      var conditions = new LinkedHashMap<Long, String>();
      var completeRevisions = new LinkedHashMap<String, Long>();
      var stageEvents = new EventRecordJsonCodec();
      try (var query = connection.prepareStatement("SELECT exchange_id,position,producer_digest,input_payload"
          + " FROM task_stage_exchange_delivery WHERE operation_id=? ORDER BY exchange_id,position")) {
        query.setString(1, operation);
        try (var rows = query.executeQuery()) {
          while (rows.next()) {
            String producer = rows.getString(3);
            assertTrue(original.contains(producer), "此夹具每个交换消息均有实际生产帧");
            var input = JSON.readTree(rows.getString(4));
            exchangePayloads.add(Map.of("exchange", rows.getString(1), "position", rows.getLong(2),
                "producerFrameDigest", producer, "input", input));
            if (input.hasNonNull("eventPayload")) {
              var event = stageEvents.decode(input.required("eventPayload").asText());
              if (event.change() instanceof RecordChange.Upsert update) {
                assertEquals("G1", update.resultKey().value());
                assertEquals(new TextValue("G1"), event.entityKey());
                assertEquals(event.eventTime(), event.payload().values().get("effectiveTime"));
                long revision = Long.parseLong(update.revision().value());
                assertEquals(completeRevisions.getOrDefault(rows.getString(1), 0L) + 1, revision);
                completeRevisions.put(rows.getString(1), revision);
              }
              if ("group-temperature-condition".equals(event.recordKind())) {
                long effective = event.eventTime().instant().toEpochMilli() - ORIGIN;
                var value = (TextValue) event.payload().values().get("condition");
                assertNull(conditions.put(effective, value.value()), "条件同一业务时间只能产生一条完整修订");
              }
            }
          }
        }
      }
      assertFalse(exchangePayloads.isEmpty());
      facts.put("exchangeOriginals", exchangePayloads);
      assertEquals(List.of(4L, 4L), completeRevisions.values().stream().sorted().toList());
      facts.put("completeRevisions", completeRevisions);
      assertEquals(Map.of(0L, "TRUE", 150_000L, "UNKNOWN", 210_000L, "TRUE", 220_000L, "FALSE"), conditions);
      facts.put("conditionChanges", conditions);
    }
  }

  private void installedPeriodApplications() throws Exception {
    String priorGraph = System.getProperty("t05.saved-graph-proof");
    var savedProof = priorGraph == null ? null : JSON.readTree(Files.readString(Path.of(priorGraph)));
    boolean verifySavedContinuousRead = continuous && Boolean.getBoolean("t07.verify-saved-source-read");
    if (verifySavedContinuousRead) {
      assertNotNull(savedProof, "持续来源读取复验必须指定本夹具已写下的原运行证据");
      assertTrue(Boolean.getBoolean("t07.prepared-test-schema"));
    }
    String suffix = savedProof == null ? UUID.randomUUID().toString() : originalTestOrganization(savedProof);
    Path root = Files.createTempDirectory("gewu-period-chain-");
    String evidencePrefix = kafkaSource ? "evidence/wp17/kafka-chain-" : continuous ? "evidence/wp09/t07/continuous-"
        : noTargetLookup ? "evidence/wp09/t05/delivery-no-lookup-"
        : observeTime ? "evidence/wp09/t06/browser-" : externalDelivery ? "evidence/wp09/t05/delivery-"
        : timeRecovery ? "evidence/wp09/t05/recovery-" : "evidence/wp09/t04/chain-";
    String evidenceId = savedProof == null ? suffix : "new-run-" + UUID.randomUUID();
    Path evidence = Files.createDirectories(SourcePolicy.root().resolve(evidencePrefix + evidenceId));
    byte[] periodBytes = Files.readAllBytes(Path.of(required("t04.package")));
    boolean closeFault = Boolean.getBoolean("t04.close-fault");
    if (closeFault) periodBytes = periodWithFault(periodBytes);
    byte[] endpointBytes = Files.readAllBytes(SourcePolicy.root().resolve("package-service/target/point-temperature-endpoints.zip"));
    var endpoints = new B1InstallationScenario(root, Files.createDirectory(evidence.resolve("endpoints")), suffix, endpointBytes);
    if (savedProof != null) assertEquals(savedProof.required("space").asText(), endpoints.space());
    var period = endpoints.trustReplacement(Files.createDirectory(evidence.resolve("period-package")), periodBytes);
    endpoints.enableRunControl();
    String controlAccount = endpoints.addAccount("control-runtime", true, "DELEGATE,RUN_CONTROL");
    String workerAccount = endpoints.addAccount("sample-worker", true, "RUN_MATERIAL_READ");
    String reader = endpoints.addReadOnlyAccount();
    String observer = observeTime ? endpoints.addAccount("time-observer", false, "READ,RUN_VIEW") : null;
    var peer = observeTime ? endpoints.isolatePeer(Files.createDirectory(evidence.resolve("peer")), suffix,
        List.of(endpoints.serviceActor(), "control-runtime", "sample-worker")) : null;
    var peerPeriod = observeTime && captureQuota
        ? peer.trustReplacement(Files.createDirectory(evidence.resolve("peer-period")), periodBytes) : null;
    if (observeTime || continuous) endpoints.enableRunObservation();
    if (peer != null) peer.enableRunObservation();

    int management = port();
    int plugin = port();
    assertNotEquals(management, plugin);
    var browser = new Browser(management, plugin, "http://localhost:" + management, "http://127.0.0.1:" + plugin,
        periodBytes, Files.createDirectory(root.resolve("nginx")), required("t09.nginx"));
    String bridgeToken = UUID.randomUUID().toString();
    var packageSettings = packageSettings(root, endpoints);
    var workbenchSettings = workbenchSettings(root, endpoints, period, bridgeToken, sinkProfile(),
        peerPeriod == null ? null : peer);
    if (kafkaBackup) {
      packageSettings.setProperty("server.port", Integer.toString(port()));
      workbenchSettings.setProperty("server.port", Integer.toString(port()));
    }
    configurePreview(root, browser, endpoints, packageSettings, workbenchSettings);
    if (continuous && Boolean.getBoolean("t07.prepared-test-schema")) {
      requirePreparedContinuousSchema(evidence);
    } else {
      applyPlanningMigration();
      preparePreviewSchema();
      ControlStartScenario.migrate();
      migrateTime();
    }

    var processes = new ArrayList<Process>();
    Process nginx = null;
    PeriodWorkerReplyFixture workerReplies = null;
    KafkaBackupHandoff kafkaHandoff = null;
    var facts = new LinkedHashMap<String, Object>();
    facts.put("complete", false);
    facts.put("space", endpoints.space());
    facts.put("periodDigest", period.digest());
    try {
      String packageOrigin = startApp("package-service", root, evidence, packageSettings, processes);
      var originalPackages = processes.get(processes.size() - 1);
      var proxy = properties("package-service-url", packageOrigin, "service-bearer", endpoints.serviceToken());
      workbenchSettings.setProperty("gewu.t02.proxy-file", save(root.resolve("proxy.properties"), proxy).toString());
      String workbenchOrigin = startApp("workbench-service", root, evidence, workbenchSettings, processes);
      var originalWorkbench = processes.get(processes.size() - 1);
      String user = endpoints.userToken();
      String graph;
      if (savedProof == null) {
        var endpointInstall = new LinkedHashMap<String, Object>();
        endpoints.install(http, workbenchOrigin, endpointInstall);
        endpoints.verifyPersistentFacts(endpointInstall);
        facts.put("endpointInstallation", endpointInstall);
        var periodInstall = new LinkedHashMap<String, Object>();
        period.install(http, workbenchOrigin, periodInstall);
        period.verifyPersistentFacts(periodInstall);
        facts.put("periodInstallation", periodInstall);
        graph = createGraph(workbenchOrigin, endpoints, period, generation(packageOrigin, endpoints),
            generation(packageOrigin, period), facts);
      } else {
        graph = savedProof.required("graphId").asText();
        facts.put("previousGraphOperation", savedProof.required("operationId").asText());
      }
      String graphUrl = graphPath(workbenchOrigin, endpoints) + "/" + graph;
      JsonNode browserFacts = null;
      if (savedProof != null) {
        assertTrue(timeRecovery || continuous || kafkaSource, "既有图只用于隔离接管、持续来源或 Kafka 复测");
      } else if (noTargetLookup || timeRecovery || continuous) {
        saveFixedOrigin(graphUrl, user, facts);
      } else {
        nginx = new CatalogLifecycleNginxIT().startNginx(browser.nginxBinary(), browser.nginxPrefix(), browser.managementPort(),
            browser.pluginPort(), URI.create(workbenchOrigin).getPort(), URI.create(packageOrigin).getPort(), browser.pluginOrigin());
        awaitHttp(http, browser.managementOrigin(), nginx);
        browserFacts = configureInBrowser(root, evidence, browser, endpoints, graph, observer);
        facts.put("browser", browserFacts);
      }
      var saved = call("GET", graphUrl, user, null, 200);
      assertEquals("2", saved.required("revision").asText());
      assertEquals("VALID", saved.at("/analysis/status").asText(), () -> saved.at("/analysis/diagnostics").toString());
      String fingerprint = saved.at("/analysis/plan/planFingerprint").asText();
      assertTrue(fingerprint.startsWith("sha256:"));
      if (savedProof != null) assertEquals(savedProof.required("planFingerprint").asText(), fingerprint);
      facts.put("graphId", graph);
      facts.put("graphRevision", "2");
      facts.put("planFingerprint", fingerprint);
      var modes = new HashSet<String>();
      saved.at("/analysis/plan/exchanges").forEach(exchange -> modes.add(exchange.required("mode").asText()));
      assertEquals(Set.of("KEY_BY", "REBALANCE"), modes);

      Path executionProfile = executionProfile(root, endpoints.digest(), sinkProfile());
      Path workerWorkspace = Files.createDirectory(root.resolve("worker-package-workspace"));
      String workerToken = UUID.randomUUID().toString();
      var startingWorker = workerSettings(root, packageOrigin, workerAccount, workerToken, workerWorkspace, executionProfile);
      int workerPort = continuous ? continuousPort() : timeRecovery || kafkaBackup ? port() : 0;
      if (workerPort != 0) startingWorker.setProperty("server.port", Integer.toString(workerPort));
      String workerOrigin = startApp("worker-service", root, evidence, startingWorker, processes);
      if (kafkaBackup) {
        kafkaHandoff = new KafkaBackupHandoff(root, evidence, List.of(
            new KafkaBackupHandoff.Service("package-service", packageOrigin, packageSettings, originalPackages),
            new KafkaBackupHandoff.Service("workbench-service", workbenchOrigin, workbenchSettings, originalWorkbench),
            new KafkaBackupHandoff.Service("worker-service", workerOrigin, startingWorker, processes.get(processes.size() - 1))));
      }
      var liveWorkspace = new java.util.concurrent.atomic.AtomicReference<>(workerWorkspace);
      var workerRestart = new PeriodDeliveryVerifier.Restart() {
        private Process current = processes.get(processes.size() - 1);

        @Override public Map<String, Long> restart() throws Exception {
          long previous = current.pid();
          current.destroyForcibly();
          assertTrue(current.waitFor(10, TimeUnit.SECONDS));
          var directory = Files.createTempDirectory(root, "replacement-worker-");
          var settings = workerSettings(root, packageOrigin, workerAccount, workerToken, directory, executionProfile);
          settings.setProperty("server.port", Integer.toString(workerPort));
          assertEquals(workerOrigin, startApp("worker-service", root, evidence, settings, processes));
          current = processes.get(processes.size() - 1);
          liveWorkspace.set(directory);
          assertNotEquals(previous, current.pid());
          return Map.of("previous", previous, "current", current.pid());
        }
      };
      var delivery = externalDelivery && !verifySavedContinuousRead
          ? new ReceiptTargetFixture(http, root, evidence, processes) : null;
      workerReplies = timeRecovery || holdKafkaWorkerReply || kafkaDataBatch
          ? new PeriodWorkerReplyFixture(workerOrigin) : null;
      String workerAddress = workerReplies == null ? workerOrigin : workerReplies.origin();
      var control = controlSettings(root, packageOrigin, workbenchOrigin, workerAddress, bridgeToken, controlAccount,
          workerToken, executionProfile, delivery);
      if (externalDelivery || timeRecovery || continuous) {
        control.setProperty("server.port", Integer.toString(continuous || kafkaSource ? continuousPort() : port()));
      }
      if (timeRecovery || continuous) {
        control.setProperty("logging.level.org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver",
            "DEBUG");
      }
      if (captureQuota) control.setProperty("gewu.run-start.sample-capture-max-effects", "1");
      if (continuousStop) control.setProperty("gewu.run-start.sample-capture-max-effects", "8");
      if (continuousStop && observeTime) control.setProperty("gewu.time-observation.max-frame-details", "8");
      if (retiredCaptureReplay) control.setProperty("gewu.run-start.sample-capture-max-effects", "1");
      if (kafkaAutoReleaseCaptures) control.setProperty("gewu.run-start.sample-capture-max-effects", "3");
      String controlOrigin = startApp("control-service", root, evidence, control, processes);
      if (observeTime) {
        timeBrowser = new TimeObservationBrowser(http, root, evidence, workbenchOrigin, packageOrigin, controlOrigin,
            endpoints, peer, observer);
      }
      var controlRestart = new PeriodDeliveryVerifier.Restart() {
        private Process current = processes.get(processes.size() - 1);

        @Override public Map<String, Long> restart() throws Exception {
          long previous = current.pid();
          current.destroyForcibly();
          assertTrue(current.waitFor(10, TimeUnit.SECONDS));
          assertEquals(controlOrigin, startApp("control-service", root, evidence, control, processes));
          current = processes.get(processes.size() - 1);
          assertNotEquals(previous, current.pid());
          return Map.of("previous", previous, "current", current.pid());
        }
      };
      if (continuous && !kafkaSource) {
        if (verifySavedContinuousRead) {
          facts.put("validationMode", "SOURCE_READ_RECHECK");
          verifySavedContinuousRead(controlOrigin, endpoints, user, savedProof, facts, evidence);
        } else {
          facts.put("validationMode", "CONTINUOUS_EXECUTION");
          executeContinuous(controlOrigin, endpoints, user, graph, fingerprint, facts, evidence, delivery,
              controlRestart, workerRestart);
        }
        facts.put("complete", true);
        String result = verifySavedContinuousRead ? "PERIOD_CONTINUOUS_READ_RECHECK_PASS" : "PERIOD_CONTINUOUS_PASS";
        System.out.println(result + " scope=" + facts.get("runScope"));
        return;
      }
      if (kafkaSource) {
        executeKafkaPeriod(controlOrigin, endpoints, user, graph, fingerprint, facts, delivery, control, root, controlRestart,
            kafkaHandoff, evidence, processes, workerReplies);
        if (!kafkaSustained && !kafkaCalibration && kafkaHandoff == null) checkRelease(facts, endpoints.space(), false, true);
        facts.put("complete", true);
        return;
      }
      execute(controlOrigin, endpoints, user, reader, graph, fingerprint, facts, closeFault, workerWorkspace,
          delivery, controlRestart, workerRestart, workerReplies);
      if (noTargetLookup) {
        try (var files = Files.list(liveWorkspace.get()); var connection = evidenceConnection()) {
          connection.setReadOnly(true);
          assertTrue(files.findAny().isPresent(), "交付待查证时须持有 Worker 材料");
          var references = column(connection,
              "SELECT state FROM package_run_reference WHERE run_id=? AND space_id=? ORDER BY digest",
              facts.get("runId").toString(), endpoints.space());
          assertEquals(List.of("ACTIVE", "ACTIVE"), references);
          facts.put("blockedReferences", references);
        }
        facts.put("complete", true);
        System.out.println("PERIOD_DELIVERY_NO_LOOKUP_PASS scope=" + facts.get("runScope") + " retained=UNKNOWN");
        return;
      }
      if (captureQuota) {
        try (var files = Files.list(liveWorkspace.get())) {
          assertTrue(files.findAny().isPresent(), "捕获不足时须保留 Worker 材料");
        }
        if (peerPeriod != null) verifySpaceIndependence(packageOrigin, workbenchOrigin, controlOrigin,
            endpoints, peer, peerPeriod, facts);
        facts.put("complete", true);
        System.out.println("TIME_OBSERVATION_QUOTA_PASS scope=" + facts.get("runScope"));
        return;
      }
      try (var files = Files.list(liveWorkspace.get())) {
        assertEquals(0, files.count(), "真实 Worker 仍持有类加载或包材料目录");
      }
      if (closeFault) verifyCloseCallback(evidence, facts);
      checkRelease(facts, endpoints.space(), timeRecovery && !eofOnly);
      if (browserFacts != null) {
        var preview = new LinkedHashMap<String, Object>();
        verifyPreviewFacts(browserFacts.required("session").asText(), endpoints.space(), preview);
        facts.put("previewRelease", preview);
      }
      if (!closeFault && !externalDelivery && !timeRecovery && !observeTime)
        verifyPublicationBoundaries(controlOrigin, endpoints, graph, fingerprint, facts);
      facts.put("complete", true);
      System.out.println("PERIOD_APPLICATIONS_PASS scope=" + facts.get("runScope") + " results=4");
    } finally {
      if (timeBrowser != null) timeBrowser.close();
      if (workerReplies != null) workerReplies.close();
      CatalogLifecycleNginxIT.stopNginx(nginx, browser.nginxBinary(), browser.nginxPrefix(), root);
      for (int i = processes.size() - 1; i >= 0; i--) stop(processes.get(i));
      if (kafkaHandoff != null) kafkaHandoff.restoreTestConfiguration();
      Files.writeString(evidence.resolve("facts.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(facts));
      scrubPrivateSettings(root);
    }
  }

  private void executeKafkaPeriod(String origin, B1InstallationScenario endpoints, String user, String graph,
      String fingerprint, Map<String, Object> facts, ReceiptTargetFixture target, Properties control, Path root,
      PeriodDeliveryVerifier.Restart restart, KafkaBackupHandoff handoff, Path evidence, List<Process> processes,
      PeriodWorkerReplyFixture workerReplies) throws Exception {
    applyCalendarMigration("task_kafka_source_checkpoint", "V040__task_kafka_source_checkpoint.sql");
    if (kafkaSustained) {
      applyCalendarMigration("task_kafka_source_key_budget", "V041__task_kafka_source_key_budget.sql");
    }
    String starts = origin + "/api/control/spaces/" + endpoints.space() + "/sample-starts";
    String request = "kafka-period-" + UUID.randomUUID();
    facts.put("requestId", request);
    var accepted = call("POST", starts, user, Map.of("requestId", request, "taskId", request,
        "graphId", graph, "graphRevision", "2", "planFingerprint", fingerprint), 202);
    String base = starts + "/" + request;
    String execution = base + "/time-input/execution";
    String scope = accepted.required("runScope").asText();
    String runId = accepted.required("runId").asText();
    facts.put("runId", runId);
    facts.put("runScope", scope);
    facts.put("operationId", accepted.required("operationId").asText());

    var prepared = call("POST", base + "/prepare", user, null, 200);
    assertEquals("PREPARED", prepared.required("phase").asText());
    assertEquals("OPERATORS_PREPARED", prepareOriginalWorker(base, user, facts).required("state").asText());
    call("POST", base + "/unit-authority", user, null, 200);

    int sourcePartitions = kafkaCalibration ? Integer.getInteger("wp17.kafka-calibration-partitions", 1) : 1;
    try (var kafka = new KafkaRunFixture(required("kafka.fixture.bootstrap"), sourcePartitions)) {
      int retention = !kafkaSustained ? 0 : kafkaOfferedRate == 0 && !kafkaExpandedKeys
          ? PeriodKafkaSustainedVerifier.CAPACITY : PeriodKafkaSustainedVerifier.RATE_RETENTION;
      if (kafkaCapacityWindow) retention = PeriodKafkaSustainedVerifier.CAPACITY_WINDOW_RETENTION;
      else if (kafkaAutoReleaseCaptures) retention = PeriodKafkaSustainedVerifier.CAPACITY + PeriodKafkaSustainedVerifier.SEGMENT;
      kafka.configure(control, root.resolve("kafka-source-private.properties"), user, endpoints.space(),
          request, prepared.required("runSpecFingerprint").asText(), ORIGIN, ORIGIN + 90_000, retention);
      if (kafkaAutoCompact) control.setProperty("gewu.kafka-source.auto-compact-input", "true");
      if (kafkaAutoReleaseCaptures) control.setProperty("gewu.kafka-source.auto-release-delivered-results", "true");
      if (kafkaDataBatch) control.setProperty("gewu.kafka-source.data-batch-size", "8");
      if (kafkaCapacityWindow) {
        control.setProperty("gewu.kafka-source.max-source-keys", Integer.toString(PeriodKafkaSustainedVerifier.CAPACITY_WINDOW_KEYS));
      } else if (kafkaExpandedKeys) {
        assertTrue(expandedKeyCount >= PeriodKafkaSustainedVerifier.EXPANDED_KEYS
            && expandedKeyCount <= PeriodKafkaSustainedVerifier.RATE_RETENTION - 2);
        control.setProperty("gewu.kafka-source.max-source-keys", Integer.toString(expandedKeyCount));
      }
      facts.put("restartedControl", restart.restart());
      waitForKafkaRegistration(base + "/time-input", user, sourcePartitions);
      if (kafkaSustained) {
        var verifier = new PeriodKafkaSustainedVerifier(this::call, base, user, facts, kafka, target, restart);
        if (baseline != null) verifier.measureWindow(baseline, workerReplies);
        else if (kafkaCapacityWindow) verifier.verifyCapacityWindow(kafkaOfferedRate);
        else if (kafkaAutoReleaseCaptures) verifier.verifyAutomaticCaptureRelease();
        else if (kafkaAutoCompact) verifier.verifyAutomaticCompaction();
        else if (kafkaExpandedKeys) {
          if (kafkaDataBatch) workerReplies.dropNext("event-time-data-batch");
          verifier.verifyExpandedKeys(expandedKeyCount);
          if (kafkaDataBatch) {
            var lost = workerReplies.dropped();
            assertNotNull(lost);
            var lostFrames = lost.required("frames");
            assertTrue(lostFrames.size() >= 2);
            assertTrue(workerReplies.dataBatchReplies() > 1);
            assertTrue(workerReplies.dataBatchFrames() > workerReplies.dataBatchReplies());
            assertTrue(workerReplies.dataBatchFrames() + workerReplies.singleDataReplies()
                >= expandedKeyCount + 1 + lostFrames.size());
            assertTrue(workerReplies.dataBatchReplies() + workerReplies.singleDataReplies() < expandedKeyCount + 1);
            facts.put("kafkaDataBatchWorker", Map.of("successfulWorkerReplies", workerReplies.dataBatchReplies(),
                "workerCandidateFrames", workerReplies.dataBatchFrames(), "discardedReplyFrames", lostFrames.size(),
                "singleDataReplies", workerReplies.singleDataReplies()));
          }
        }
        else if (kafkaOfferedRate == 0) verifier.verify();
        else verifier.verifyOfferedRate(kafkaOfferedRate);
        return;
      }
      assertEquals("RUNNING", call("POST", execution + "/activate", user, null, 200).at("/gate/mode").asText());
      if (kafkaCalibration) {
        calibrateKafkaPath(base, execution, user, runId, scope, kafka, sourcePartitions, target, facts);
        return;
      }
      if (handoff != null) target.stopForFailure();
      long last;
      if (holdKafkaWorkerReply) {
        assertNull(handoff);
        last = admitKafkaTailWhileFirstWorkIsHeld(base, user, kafka, runId, target, facts, workerReplies, control, restart);
      } else {
        kafkaSample(kafka, "e1", "D1", 0, 20, "GOOD");
        publishKafkaBeforeWatermark(kafka);
        if (Boolean.getBoolean("wp17.kafka-hold-target-receipt")) {
          assertNull(handoff);
          last = settleKafkaTailWhileFirstReceiptIsHeld(base, execution, user, kafka, runId, target, facts, restart);
        } else {
          kafka.send("WATERMARK", stamp(60_000), null);
          assertTrue(handoff != null || !kafka.archivesOnHandoff(), "Kafka 归档需等待控制与 Worker 冻结");
          last = handoff == null ? publishKafkaTail(kafka)
              : restorePendingKafkaPeriod(handoff, base, execution, user, scope, kafka, runId, target,
                  facts, control, root, evidence, processes);
        }
      }

      String finalPhase = handoff == null ? "COMPLETED" : "FINISHED_HELD";
      var state = call("GET", base, user, null, 200);
      long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
      while (!finalPhase.equals(state.path("phase").asText()) && System.nanoTime() < deadline) {
        Thread.sleep(400);
        state = call("GET", base, user, null, 200);
      }
      var results = results(execution, user, scope);
      facts.put("kafkaRunState", state);
      facts.put("afterH90", results);
      facts.put("targetPuts", target.puts());
      facts.put("targetQueries", target.queries());
      facts.put("kafkaAcknowledgedOffset", kafka.brokerOffset(runId));
      assertEquals(finalPhase, state.path("phase").asText(), state::toString);
      assertEquals(last + 1, kafka.brokerOffset(runId));
      assertEquals(14, call("GET", base + "/time-input", user, null, 200).at("/lanes/0/settled").asInt());
      assertEquals(4, results.required("totalEffects").asInt());
      verifyResults(results, true);
      assertEquals(4, target.appliedEffects());
      assertEquals(4, target.puts().size(), "原确认丢失后应按效果身份查询，保持四次实际派发");
      assertFalse(target.queries().isEmpty(), "目标已经接收但丢确认后须实际查询");
      for (var effect : results.required("effects")) {
        assertFalse(target.applied(effect.required("effectId").asText()).isBlank());
      }
      if (Boolean.getBoolean("wp17.kafka-repair-terminal-checkpoint")) {
        assertNull(handoff);
        verifyTerminalKafkaCheckpoint(base, user, kafka, runId, scope, last, target, facts, restart);
      }
      if (handoff != null) {
        assertEquals("TIME_WORKER_RELEASE_UNPROVEN", state.required("reason").asText());
        facts.put("heldResources", retirementFacts(state.required("operationId").asText(), 2));
      }
      System.out.printf("WP17_KAFKA_TARGET_PRECISE_RESULTS scope=%s source=%d target=4%n", scope, last + 1);
    }
  }

  private void verifyTerminalKafkaCheckpoint(String base, String user, KafkaRunFixture kafka, String runId,
      String scope, long last, ReceiptTargetFixture target, Map<String, Object> facts,
      PeriodDeliveryVerifier.Restart restart) throws Exception {
    kafka.simulateLostTailAcknowledgement(runId, last);
    long later = kafka.send("DATA", null, event("after-terminal", "D1", 92_000, BigDecimal.ONE, "GOOD"));
    facts.put("terminalSourceRestart", restart.restart());
    long committed;
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    do {
      committed = kafka.brokerOffset(runId);
      if (committed >= last + 1) break;
      Thread.sleep(200);
    } while (System.nanoTime() < deadline);

    var run = call("GET", base, user, null, 200);
    var lanes = call("GET", base + "/time-input", user, null, 200).required("lanes");
    long latestSourceAdmitted = totalLanePositions(lanes, "admitted");
    long latestSourceSettled = totalLanePositions(lanes, "settled");
    facts.put("terminalCheckpointRepair", Map.of("regressedBrokerOffset", last, "laterOffset", later,
        "brokerOffset", committed, "admitted", latestSourceAdmitted, "settled", latestSourceSettled,
        "targetWrites", target.puts().size()));
    assertEquals(last + 1, later);
    assertEquals(last + 1, committed, "终态只补交已接管位置，后续 Kafka 消息仍由 broker 保管");
    assertEquals(last + 1, latestSourceAdmitted);
    assertEquals(last + 1, latestSourceSettled);
    assertEquals(4, target.puts().size());
    assertEquals(scope, run.required("runScope").asText());
    assertEquals("COMPLETED", run.required("phase").asText());
    kafka.awaitGroupInactive(runId);
  }

  private long admitKafkaTailWhileFirstWorkIsHeld(String base, String user, KafkaRunFixture kafka, String runId,
      ReceiptTargetFixture target, Map<String, Object> facts, PeriodWorkerReplyFixture workerReplies,
      Properties control, PeriodDeliveryVerifier.Restart restart) throws Exception {
    try (var hold = workerReplies.holdNextSuccess("event-time-round")) {
      kafkaSample(kafka, "e1", "D1", 0, 20, "GOOD");
      assertTrue(hold.await(Duration.ofSeconds(30)), "Worker 须实际执行首轮，代理暂扣成功响应");

      publishKafkaBeforeWatermark(kafka);
      kafka.send("WATERMARK", stamp(60_000), null);
      long last = publishKafkaTail(kafka);
      long deadline = System.nanoTime() + Duration.ofSeconds(18).toNanos();
      long admitted;
      long settled;
      long committed;
      do {
        var lanes = call("GET", base + "/time-input", user, null, 200).required("lanes");
        admitted = totalLanePositions(lanes, "admitted");
        settled = totalLanePositions(lanes, "settled");
        committed = kafka.brokerOffsets(runId).getOrDefault(0, 0L);
        if (admitted >= last + 1 && committed >= last + 1) break;
        Thread.sleep(200);
      } while (System.nanoTime() < deadline);

      int writes = target.puts().size();
      facts.put("whileWorkerReplyHeld", Map.of("admitted", admitted, "settled", settled,
          "kafkaCommitted", committed, "targetWrites", writes));
      assertEquals(last + 1, admitted, "Worker 回执暂扣期间，后续 Kafka 位置仍须持久接管");
      assertEquals(last + 1, committed);
      assertEquals(0, settled, "候选帧尚未提交，不能提前结算输入");
      assertEquals(0, writes);
      if (Boolean.getBoolean("wp17.kafka-restart-with-source-offline")) {
        // 原 Broker 保留作验收读回。仅切断新控制进程的来源连接，迫使其从持久入箱恢复。
        control.setProperty("gewu.kafka-source.bootstrap-servers", "127.0.0.1:" + continuousPort());
        facts.put("controlRestartWithSourceOffline", restart.restart());
        assertEquals(last + 1, kafka.brokerOffset(runId));
        assertEquals(0, target.puts().size());
      }
      return last;
    }
  }

  private static void publishKafkaBeforeWatermark(KafkaRunFixture kafka) throws Exception {
    kafkaSample(kafka, "e2", "D2", 0, 10, "GOOD");
    kafkaSample(kafka, "e3", "D1", 50_000, 30, "GOOD");
    kafkaSample(kafka, "e4", "D1", 20_000, 22, "GOOD");
    kafkaSample(kafka, "e5", "D1", 20_000, 24, "GOOD");
    kafkaSample(kafka, "e6", "D2", 59_999, 14, "GOOD");
    kafkaSample(kafka, "e7", "D1", 40_000, 999, "BAD");
    kafkaSample(kafka, "e8", "D1", 60_000, 40, "GOOD");
  }

  private long settleKafkaTailWhileFirstReceiptIsHeld(String base, String execution, String user,
      KafkaRunFixture kafka, String runId, ReceiptTargetFixture target, Map<String, Object> facts,
      PeriodDeliveryVerifier.Restart restart) throws Exception {
    target.holdFirstReceipt();
    try {
      kafka.send("WATERMARK", stamp(60_000), null);
      long holdDeadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
      while (!target.firstReceiptHeld() && System.nanoTime() < holdDeadline) Thread.sleep(100);
      assertTrue(target.firstReceiptHeld(), "目标须实际写入队首效果并暂停返回确认");

      long last = publishKafkaTail(kafka);
      long deadline = System.nanoTime() + Duration.ofSeconds(28).toNanos();
      long settled;
      do {
        settled = totalLanePositions(call("GET", base + "/time-input", user, null, 200).required("lanes"), "settled");
        if (settled >= last + 1) break;
        Thread.sleep(200);
      } while (System.nanoTime() < deadline);

      var delivery = call("GET", execution + "/delivery", user, null, 200);
      long committed = kafka.brokerOffset(runId);
      int writes = target.puts().size();
      facts.put("whileTargetHeld", Map.of("settled", settled, "kafkaCommitted", committed,
          "targetWrites", writes, "targetUnknown", delivery.required("unknown").asLong(),
          "targetAcknowledged", delivery.required("acknowledged").asLong()));
      assertEquals(last + 1, settled, "队首在途时，已发送的尾部数据和结束位置仍须结算");
      assertEquals(last + 1, committed);
      assertEquals(1, writes, "效果后继必须继续等待队首查证");
      assertEquals(1, delivery.required("unknown").asLong());
      assertEquals(0, delivery.required("acknowledged").asLong());
      if (Boolean.getBoolean("wp17.kafka-restart-with-target-receipt-held")) {
        facts.put("controlRestartWhileTargetHeld", restart.restart());
        assertTrue(target.firstReceiptHeld(), "控制服务重启后原目标响应仍在等待放行");
        var restored = call("GET", execution + "/delivery", user, null, 200);
        assertEquals(delivery.required("firstPendingEffectId"), restored.required("firstPendingEffectId"));
        assertEquals(1, restored.required("unknown").asLong());
        assertEquals(0, restored.required("acknowledged").asLong());
        assertEquals(last + 1, kafka.brokerOffset(runId));
        assertEquals(1, target.puts().size());
        facts.put("whileTargetHeldAfterRestart", restored);
      }
      return last;
    } finally {
      target.releaseFirstReceipt();
    }
  }

  private long restorePendingKafkaPeriod(KafkaBackupHandoff handoff, String base, String execution, String user,
      String scope, KafkaRunFixture kafka, String runId, ReceiptTargetFixture target, Map<String, Object> facts,
      Properties control, Path root, Path evidence, List<Process> processes) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
    JsonNode partial;
    do {
      partial = results(execution, user, scope);
      if (partial.required("totalEffects").asInt() == 2) break;
      Thread.sleep(250);
    } while (System.nanoTime() < deadline);
    assertEquals(2, partial.required("totalEffects").asInt());
    verifyResults(partial, false);
    assertEquals(9, kafka.brokerOffset(runId));
    var pending = call("GET", execution + "/delivery", user, null, 200);
    assertEquals(0, pending.required("acknowledged").asInt());
    assertEquals(2, pending.path("pending").asInt() + pending.path("unknown").asInt());
    var oldGate = call("GET", base + "/unit-authority", user, null, 200).required("gate");
    facts.put("capturedBeforeSnapshot", partial);
    facts.put("pendingDeliveryBeforeSnapshot", pending);

    String origin = URI.create(base).getScheme() + "://" + URI.create(base).getAuthority();
    long failureStarted = System.nanoTime();
    var frozenDelivery = handoff.restore(processes.get(processes.size() - 1), (String) facts.get("operationId"), () -> {
      if (Boolean.getBoolean("wp17.backup-restore-objects")) {
        facts.put("objectRestore", handoff.restorePackageMaterials((String) facts.get("space"), runId));
      }
      if (kafka.archivesOnHandoff()) {
        long last = publishKafkaTail(kafka);
        var position = kafka.position(runId);
        assertEquals(0, position.start());
        assertEquals(14, position.end());
        assertEquals(last + 1, position.end());
        assertEquals(9, position.checkpoint(), "尾部五条当时只由 Kafka 保管");
        facts.put("brokerArchive", kafka.restoreBrokerArchive(runId, position, evidence));
      }
    });
    assertEquals(0, frozenDelivery.acknowledged());
    assertEquals(2, frozenDelivery.pending() + frozenDelivery.unknown());
    assertEquals(pending.required("firstPendingEffectId").asText(), frozenDelivery.firstPendingEffectId());
    facts.put("pendingDeliveryAtSnapshot", frozenDelivery);
    handoff.restartApplications((name, settings) -> startApp(name, root, evidence, settings, processes));
    control.setProperty("gewu.kafka-source.enabled", "false");
    assertEquals(origin, startApp("control-service", root, evidence, control, processes));
    assertEquals(partial, results(execution, user, scope));
    assertEquals(JSON.valueToTree(frozenDelivery), call("GET", execution + "/delivery", user, null, 200));

    String recovery = "restore-kafka-" + UUID.randomUUID();
    var fenced = call("POST", execution + "/recoveries", user,
        Map.of("recoveryId", recovery, "expectedGateRevision", oldGate.required("revision").asLong()), 200);
    assertEquals("FENCED", fenced.path("state").asText());
    var resumed = call("POST", execution + "/recoveries/" + recovery + "/advance", user, null, 200);
    assertEquals("ACTIVE", resumed.path("state").asText());
    assertEquals(scope, resumed.required("runScope").asText());
    var newGate = call("GET", base + "/unit-authority", user, null, 200).required("gate");
    assertNotEquals(oldGate.required("sessionId"), newGate.required("sessionId"));
    facts.put("restoreRecovery", resumed);
    facts.put("timeFromSnapshotFreezeToNewAuthorityMillis",
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - failureStarted));

    var recoveringControl = processes.get(processes.size() - 1);
    recoveringControl.destroyForcibly();
    assertTrue(recoveringControl.waitFor(10, TimeUnit.SECONDS));
    target.start();
    control.setProperty("gewu.kafka-source.enabled", "true");
    assertEquals(origin, startApp("control-service", root, evidence, control, processes));
    return kafka.archivesOnHandoff() ? kafka.position(runId).end() - 1 : publishKafkaTail(kafka);
  }

  private static long publishKafkaTail(KafkaRunFixture kafka) throws Exception {
    kafkaSample(kafka, "e9", "D1", 30_000, 100, "GOOD");
    kafkaSample(kafka, "e10", "D1", 70_000, 44, "GOOD");
    kafkaSample(kafka, "e11", "D2", 80_000, 18, "GOOD");
    kafkaSample(kafka, "outside-h", "D1", 90_000, 900, "GOOD");
    return kafka.send("INPUT_END", null, null);
  }

  private void calibrateKafkaPath(String base, String execution, String user, String runId, String scope,
      KafkaRunFixture kafka, int partitions, ReceiptTargetFixture target, Map<String, Object> facts) throws Exception {
    int devices = Integer.getInteger("wp17.kafka-calibration-devices", 96);
    // 每个分区独立保留两条时间控制记录。其余位置由同键的两条样本填充。
    assertTrue(devices >= partitions && devices <= 127 * partitions, "每个分区至多容纳 127 台双样本设备");
    var workload = new ArrayList<KafkaRunFixture.Input>();
    var expected = new TreeMap<String, String>();
    for (int index = 0; index < devices; index++) {
      String key = "device-" + index;
      int partition = index % partitions;
      workload.add(new KafkaRunFixture.Input(partition, "DATA", null,
          event("first-" + index, key, 0, BigDecimal.valueOf(index), "GOOD")));
      workload.add(new KafkaRunFixture.Input(partition, "DATA", null,
          event("second-" + index, key, 30_000, BigDecimal.valueOf(index + 2), "GOOD")));
      expected.put(key, Integer.toString(index + 1));
    }
    for (int partition = 0; partition < partitions; partition++) {
      workload.add(new KafkaRunFixture.Input(partition, "WATERMARK", stamp(60_000), null));
      workload.add(new KafkaRunFixture.Input(partition, "INPUT_END", null, null));
    }
    long started = System.nanoTime();
    var publishedOffsets = kafka.sendBatch(workload);
    long produced = System.nanoTime();

    var state = call("GET", base, user, null, 200);
    var observations = new ArrayList<Map<String, Object>>();
    facts.put("calibrationObservations", observations);
    long nextObservation = produced;
    // 延长观察用于测量尾部收尾。六分钟基线仍独立保留，不因延长观察变成达标。
    int observationMinutes = Boolean.getBoolean("wp17.kafka-calibration-extended") ? 8 : 6;
    long deadline = started + Duration.ofMinutes(observationMinutes).toNanos();
    while (!"COMPLETED".equals(state.path("phase").asText()) && System.nanoTime() < deadline) {
      if (System.nanoTime() >= nextObservation) {
        var lanes = call("GET", base + "/time-input", user, null, 200).required("lanes");
        long sourceObserved = System.nanoTime();
        var delivery = call("GET", execution + "/delivery", user, null, 200);
        long deliveryObserved = System.nanoTime();
        // 两条查询分别反映来源和目标的持久前沿，时间预算使用同一测试进程的单调时钟。
        observations.add(Map.of(
            "sourceObservedMillis", TimeUnit.NANOSECONDS.toMillis(sourceObserved - started),
            "admitted", totalLanePositions(lanes, "admitted"),
            "settled", totalLanePositions(lanes, "settled"),
            "deliveryObservedMillis", TimeUnit.NANOSECONDS.toMillis(deliveryObserved - started),
            "targetAcknowledged", delivery.required("acknowledged").asLong()));
        nextObservation = deliveryObserved + Duration.ofSeconds(5).toNanos();
      }
      Thread.sleep(500);
      state = call("GET", base, user, null, 200);
    }
    long completed = System.nanoTime();
    var lanes = call("GET", base + "/time-input", user, null, 200).required("lanes");
    var brokerOffsets = kafka.brokerOffsets(runId);
    var output = call("GET", execution + "/results/1", user, null, 200);
    long applied = target.appliedEffects();
    facts.put("calibration", Map.ofEntries(Map.entry("devices", devices), Map.entry("sourcePartitions", partitions),
        Map.entry("sourceInputRecords", workload.size()), Map.entry("sourceBytes", kafka.publishedBytes()),
        Map.entry("observationMinutes", observationMinutes),
        Map.entry("productionMillis", TimeUnit.NANOSECONDS.toMillis(produced - started)),
        Map.entry("completionMillis", TimeUnit.NANOSECONDS.toMillis(completed - started)),
        Map.entry("nativeOffset", brokerOffsets.values().stream().mapToLong(Long::longValue).sum()),
        Map.entry("nativeOffsets", brokerOffsets), Map.entry("publishedOffsets", publishedOffsets),
        Map.entry("settled", totalLanePositions(lanes, "settled")),
        Map.entry("captured", output.required("totalEffects").asLong()), Map.entry("targetEffects", applied),
        Map.entry("targetPuts", target.puts().size()), Map.entry("phase", state.required("phase").asText())));

    assertEquals("COMPLETED", state.path("phase").asText(), state::toString);
    assertEquals(scope, output.required("runScope").asText());
    assertEquals(workload.size(), publishedOffsets.values().stream().mapToLong(Long::longValue).sum());
    assertEquals(publishedOffsets, brokerOffsets);
    assertEquals(partitions, lanes.size());
    assertEquals(workload.size(), totalLanePositions(lanes, "settled"));
    assertEquals(devices, output.required("totalEffects").asInt());
    assertEquals(devices, applied);
    assertEquals(devices, target.puts().size());
    var actual = new TreeMap<String, String>();
    for (String put : target.puts()) {
      var delivered = EVENTS.decode(target.applied(put.split(" ", 2)[0]));
      assertEquals(new Int64Value(2), delivered.payload().values().get("count"));
      var mean = (DecimalValue) delivered.payload().values().get("avg");
      assertNull(actual.put(((TextValue) delivered.entityKey()).value(), mean.value().stripTrailingZeros().toPlainString()));
    }
    assertEquals(expected, actual);
    System.out.printf("WP17_KAFKA_CALIBRATION devices=%d source=%d target=%d%n", devices, workload.size(), devices);
  }

  private static long totalLanePositions(JsonNode lanes, String field) {
    long total = 0;
    for (var lane : lanes) total += lane.required(field).asLong();
    return total;
  }

  private void waitForKafkaRegistration(String input, String user, int partitions) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
    do {
      var response = exchange("GET", input, user, null);
      if (response.statusCode() == 200) {
        var lanes = JSON.readTree(response.body()).required("lanes");
        assertEquals(partitions, lanes.size());
        for (var lane : lanes) assertTrue(lane.required("sourcePartition").asText().startsWith("kafka-partition-"));
        return;
      }
      if (response.statusCode() == 404) {
        expectCode(JSON.readTree(response.body()), "TIME_INPUT_NOT_REGISTERED");
      } else {
        assertTrue(Set.of(409, 503).contains(response.statusCode()), response::body);
      }
      Thread.sleep(400);
    } while (System.nanoTime() < deadline);
    fail("Kafka 来源未在准备门下完成登记");
  }

  private static void kafkaSample(KafkaRunFixture kafka, String id, String device, long millis, int value, String quality)
      throws Exception {
    kafka.send("DATA", null, event(id, device, millis, BigDecimal.valueOf(value), quality));
  }

  private static String originalTestOrganization(JsonNode proof) throws Exception {
    try (var connection = evidenceConnection(); var query = connection.prepareStatement(
        "SELECT org_id FROM task_run_start WHERE operation_id=? AND run_scope=? AND space_id=? AND graph_id=?")) {
      connection.setReadOnly(true);
      query.setString(1, proof.required("operationId").asText());
      query.setString(2, proof.required("runScope").asText());
      query.setString(3, proof.required("space").asText());
      query.setString(4, proof.required("graphId").asText());
      try (var row = query.executeQuery()) {
        assertTrue(row.next(), "必须匹配已存在的接受运行、空间和规则图");
        String org = row.getString(1);
        assertTrue(org.matches("b1-[0-9a-f-]{36}"), "只允许夹具创建的隔离空间");
        return org.substring(3);
      }
    }
  }

  private String sinkProfile() { return externalDelivery ? "sample-receipt-out" : "sample-out"; }

  static Properties packageSettings(Path root, B1InstallationScenario business) throws Exception {
    var settings = base(0);
    business.configure(settings);
    settings.setProperty("gewu.graph-references.enabled", "true");
    settings.setProperty("gewu.run-references.enabled", "true");
    settings.setProperty("gewu.run-materials.enabled", "true");
    settings.setProperty("gewu.run-materials.workspace", Files.createDirectory(root.resolve("run-materials")).toString());
    settings.setProperty("gewu.package-planning.enabled", "true");
    settings.setProperty("gewu.package-planning.rpc-enabled", "true");
    settings.setProperty("gewu.package-planning.rpc-timeout-millis", "30000");
    settings.setProperty("gewu.package-planning.rpc-workspace", Files.createDirectory(root.resolve("planning-scratch")).toString());
    settings.setProperty("gewu.package-planning.runtime-file", planningRuntime(root).toString());
    return settings;
  }

  static Properties workbenchSettings(Path root, B1InstallationScenario endpoints, B1InstallationScenario period,
      String bridgeToken, String sinkProfile, B1InstallationScenario peer) throws Exception {
    var graph = properties("connections.file", required("t02.connections"), "service.actor", endpoints.serviceActor());
    var settings = base(0);
    settings.putAll(properties("gewu.t02.proxy-enabled", "true", "gewu.t05.proxy-enabled", "true",
        "gewu.graph-saves.enabled", "true", "gewu.graph-saves.runtime-file", save(root.resolve("graph.properties"), graph).toString(),
        "gewu.graph-planning.enabled", "true", "gewu.graph-workbench.enabled", "true", "gewu.run-preparation.enabled", "true",
        "gewu.graph-planning.request-timeout-millis", "35000", "gewu.graph-workbench.planning-budget-millis", "45000",
        "gewu.run-preparation.control-token", bridgeToken));
    var bindings = new ArrayList<Map<String, Object>>();
    for (var config : List.of("{\"role\":\"source\"}", "{\"role\":\"source\",\"kelvin\":true}")) {
      bindings.add(Map.of("spaceId", endpoints.space(), "packageDigest", endpoints.digest(), "configJson", config,
          "role", "SOURCE", "connectorProfile", "sample-in", "connectorDescriptorDigest", endpoints.digest(),
          "boundedSource", !continuousPlan()));
    }
    bindings.add(Map.of("spaceId", endpoints.space(), "packageDigest", endpoints.digest(), "configJson", "{\"role\":\"sink\"}",
        "role", "SINK", "connectorProfile", sinkProfile, "connectorDescriptorDigest", endpoints.digest()));
    for (long origin : List.of(ORIGIN, ORIGIN + 1_000)) {
      bindings.add(Map.of("spaceId", endpoints.space(), "packageDigest", period.digest(),
          "configJson", periodConfig(origin), "role", "OPERATOR"));
    }
    if (peer != null) {
      // 另一测试空间须显式登记自身规划证据。相同摘要不能替代空间绑定。
      var declaredForPeer = bindings.stream().<Map<String, Object>>map(binding -> {
        var scoped = new LinkedHashMap<>(binding);
        scoped.put("spaceId", peer.space());
        return scoped;
      }).toList();
      bindings.addAll(declaredForPeer);
    }
    var profile = Map.of("profile", PROFILE, "ordering", List.of("ordered", "unordered"), "time", List.of(TIME),
        "publication", List.of("append"), "resourceClasses", List.of("default"), "boundedEnd", true,
        "exchange", Map.of("KEY_BY", List.of("ordered"), "REBALANCE", List.of("unordered")),
        "keyEncodings", List.of("device-key"), "stateFormats", List.of(Map.of("kind", "VALUE",
            "codecId", "public-value-json", "version", "1")), "bindings", bindings);
    Path file = Files.writeString(root.resolve("graph-planning.json"), JSON.writeValueAsString(profile));
    settings.setProperty("gewu.graph-workbench.profile-file", file.toString());
    return settings;
  }

  private static Path executionProfile(Path root, String endpointDigest, String sinkProfile) throws Exception {
    return Files.writeString(root.resolve("execution-profile.json"), JSON.writeValueAsString(Map.of(
        "finiteSources", List.of(connector("sample-in", endpointDigest)),
        "captureSinks", List.of(connector(sinkProfile, endpointDigest)),
        "timeProfiles", List.of(wire(TIME)), "orderingProfiles", List.of(wire("ordered"), wire("unordered")),
        "publicationProfiles", List.of(wire("append")), "resourceClasses", List.of(wire("default")))));
  }

  private static Map<String, Object> connector(String profile, String digest) {
    return Map.of("profile", wire(profile), "descriptorDigest", wire(digest));
  }

  static Properties workerSettings(Path root, String packages, String packageToken, String controlToken,
      Path workspace, Path profile) throws Exception {
    var runtime = properties("worker.id", "period-worker", "control.token", controlToken, "packages.origin", packages,
        "packages.token", packageToken, "workspace.directory", workspace.toString(), "sample.profile-file", profile.toString());
    var settings = base(0);
    settings.putAll(properties("gewu.worker-preparation.enabled", "true", "gewu.time-execution.enabled", "true",
        "gewu.worker-preparation.runtime-file", save(root.resolve("worker-private.properties"), runtime).toString()));
    return settings;
  }

  static Properties controlSettings(Path root, String packages, String workbench, String worker,
      String bridgeToken, String packageToken, String workerToken, Path profile, ReceiptTargetFixture delivery) throws Exception {
    var runtime = properties("service.actor", "control-runtime", "connections.file", required("t02.connections"),
        "packages.origin", packages, "packages.token", packageToken, "workbench.origin", workbench,
        "workbench.token", bridgeToken, "worker.origin", worker, "worker.token", workerToken,
        "sample.profile-file", profile.toString(), "request.timeout-millis", "25000", "worker.timeout-millis", "30000",
        "sample.result-fields", "entityKey,eventTime,quality,recordKind,change,trace.trigger,payload.windowId,"
            + "payload.start,payload.end,payload.nominalEnd,payload.count,payload.sum,payload.min,payload.max,payload.avg");
    var settings = base(0);
    if (delivery != null) {
      delivery.configure(runtime);
      settings.setProperty("gewu.run-start.delivery-enabled", "true");
    }
    settings.putAll(properties("gewu.run-start.enabled", "true", "gewu.run-start.worker-enabled", "true",
        "gewu.time-input.enabled", "true", "gewu.time-execution.enabled", "true",
        "gewu.run-start.runtime-file", save(root.resolve("control-private.properties"), runtime).toString()));
    return settings;
  }

  private static void migrateTime() throws Exception {
    try (var connection = evidenceConnection()) {
      var runner = new org.apache.ibatis.jdbc.ScriptRunner(connection);
      runner.setLogWriter(null);
      runner.setErrorLogWriter(null);
      runner.setStopOnError(true);
      var migrations = new ArrayList<>(List.of("V017__task_time_input.sql", "V018__task_time_execution.sql",
          "V019__task_time_capture.sql", "V020__task_time_analysis.sql", "V021__task_time_input_observation.sql",
          "V022__task_time_recovery.sql", "V023__task_time_delivery.sql", "V024__task_time_worker_retirement.sql"));
      if (continuousPlan()) {
        migrations.add("V025__task_time_source_retention.sql");
        migrations.add("V026__task_time_replay_checkpoint.sql");
        migrations.add("V027__task_time_capture_release.sql");
      }
      migrations.add("V043__task_time_source_segment_seal.sql");
      for (String migration : migrations) {
        try (var reader = Files.newBufferedReader(SourcePolicy.root()
            .resolve("control-service/src/main/resources/db/migration/" + migration))) {
          runner.runScript(reader);
        }
      }
    }
  }

  private static void requirePreparedContinuousSchema(Path evidence) throws Exception {
    // 已有人完成同一授权测试库的迁移时，只核查结构并跳过重复 DDL。并行验收不能改动其他运行正在使用的表。
    var expected = Set.of("package_validation_attempt", "package_run_reference", "package_graph_reference",
        "package_preview_grant", "package_planning_read", "workbench_preview_session", "rule_graph",
        "rule_graph_snapshot", "rule_graph_write", "rule_graph_save_intent",
        "task_run_start", "task_run_package_reference", "task_run_gate", "task_worker_preparation",
        "task_unit_assignment", "task_sample_recovery",
        "task_time_input_binding", "task_time_input_lane", "task_time_input_material",
        "task_time_execution_head", "task_time_execution_frame", "task_time_recovery", "task_time_capture",
        "task_time_delivery_binding", "task_time_delivery_effect", "task_time_worker_retirement",
        "task_time_source_retention", "task_time_source_lane_retention", "task_time_source_key",
        "task_time_source_discard_count", "task_time_replay_checkpoint", "task_time_replay_cut",
        "task_time_effect_progress", "task_time_capture_release", "task_time_source_segment_seal");
    var actual = new TreeSet<String>();
    try (var connection = evidenceConnection()) {
      assertEquals("gewu_it", connection.getCatalog());
      connection.setReadOnly(true);
      try (var tables = connection.prepareStatement(
          "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE'");
          var rows = tables.executeQuery()) {
        while (rows.next()) {
          String name = rows.getString(1);
          if (expected.contains(name)) actual.add(name);
        }
      }
    }
    assertEquals(expected, actual, "请先串行应用该批迁移，再用已准备结构复跑");
    Files.writeString(evidence.resolve("prepared-schema.json"), JSON.writeValueAsString(
        Map.of("catalog", "gewu_it", "readOnly", true, "checkedTables", actual)));
  }

  String startApp(String module, Path root, Path evidence, Properties settings, List<Process> processes) throws Exception {
    var process = start(module, root, evidence, settings);
    processes.add(process);
    if ((timeRecovery || continuous || kafkaBackup) && !"0".equals(settings.getProperty("server.port"))) {
      // 故障用例重启后沿用原 RPC 地址。避免读取同目录的旧进程日志来确认当期可用。
      var origin = "http://127.0.0.1:" + settings.getProperty("server.port");
      var readiness = HttpRequest.newBuilder(URI.create(origin + "/time-recovery-readiness"))
          .timeout(Duration.ofSeconds(2)).GET().build();
      long deadline = System.nanoTime() + Duration.ofSeconds(100).toNanos();
      do {
        assertTrue(process.isAlive(), "替代进程提前退出，参见当前进程日志");
        try {
          if (http.send(readiness, HttpResponse.BodyHandlers.discarding()).statusCode() == 404) return origin;
        } catch (java.io.IOException waitingForSocket) {
          // 未监听或尚未能响应只允许在有界启动时间内重试。
        }
        Thread.sleep(200);
      } while (System.nanoTime() < deadline);
      throw new AssertionError("替代进程未在规定时间内提供 HTTP 服务");
    }
    var origin = awaitOrigin(module, process, evidence);
    awaitHttp(http, origin, process);
    return origin;
  }

  String generation(String origin, B1InstallationScenario installed) throws Exception {
    return call("GET", origin + "/api/t05/spaces/" + installed.space() + "/catalog/" + installed.digest(),
        installed.userToken(), null, 200).required("catalogGeneration").asText();
  }

  private String createGraph(String workbench, B1InstallationScenario endpoints, B1InstallationScenario period,
      String endpointGeneration, String periodGeneration, Map<String, Object> facts) throws Exception {
    var url = graphPath(workbench, endpoints);
    var token = endpoints.userToken();
    var requestId = UUID.randomUUID().toString();
    var create = Map.of("requestId", requestId, "title", "一分钟温度");
    var created = exchange("POST", url, token, create);
    boolean recoveredCreate = false;
    if (created.statusCode() == 503 && "GRAPH_RESULT_UNKNOWN".equals(JSON.readTree(created.body()).path("code").asText())) {
      // 创建结果未知时查原请求。只有权威查询确认暂无记录，才用原身份重试。
      var query = url.substring(0, url.length() - "/graphs".length()) + "/graph-create-requests/" + requestId;
      var checked = exchange("GET", query, token, null);
      facts.put("graphCreateResultUnknown", Map.of("requestId", requestId, "queryStatus", checked.statusCode()));
      if (checked.statusCode() == 200) {
        recoveredCreate = true;
        created = checked;
      } else if (checked.statusCode() == 404) {
        created = exchange("POST", url, token, create);
      }
    }
    assertEquals(recoveredCreate ? 200 : 201, created.statusCode(), created.body());
    var graph = JSON.readTree(created.body()).required("graphId").asText();
    var tree = url + "/" + graph;
    if (!noTargetLookup) {
      var invalid = graphSave(endpoints, period, endpointGeneration, periodGeneration, true);
    var denial = call("POST", tree + "/plan-preview", token, invalid, 200);
    if ((observeTime || continuous) && "FAILED".equals(denial.at("/analysis/status").asText())) {
      // 瞬时解析失败不能证明 Kelvin 契约被拒绝。无写入的同请求预览允许复测一次。
      facts.put("retriedInvalidPreviewId", invalid.get("saveId"));
      denial = call("POST", tree + "/plan-preview", token, invalid, 200);
    }
      assertEquals("INVALID", denial.at("/analysis/status").asText(), denial.toString());
      assertTrue(denial.at("/analysis/plan").isMissingNode() || denial.at("/analysis/plan").isNull());
      facts.put("kelvinPlannerDenial", denial.at("/analysis/diagnostics"));
    }
    var save = graphSave(endpoints, period, endpointGeneration, periodGeneration, false);
    var receipt = saveGraph(tree, token, facts, save);
    assertEquals("COMMITTED", receipt.required("phase").asText());
    assertEquals("1", receipt.required("resultRevision").asText());
    var initial = call("GET", tree, token, null, 200);
    assertEquals("VALID", initial.at("/analysis/status").asText(), () -> initial.at("/analysis/diagnostics").toString());
    return graph;
  }

  private void saveFixedOrigin(String tree, String token, Map<String, Object> facts) throws Exception {
    var draft = call("GET", tree, token, null, 200);
    var graph = JSON.readTree(draft.required("graphJson").asText());
    var period = (tools.jackson.databind.node.ObjectNode) java.util.stream.StreamSupport
        .stream(graph.required("nodes").spliterator(), false)
        .filter(node -> "period".equals(node.required("nodeId").asText())).findFirst().orElseThrow();
    period.put("configJson", periodConfig(ORIGIN));
    Map<String, Object> save = Map.of("saveId", UUID.randomUUID().toString(), "expectedRevision", "1",
        "title", draft.required("title").asText(), "graphJson", JSON.writeValueAsString(graph),
        "editorStateJson", draft.required("editorStateJson").asText());
    var receipt = saveGraph(tree, token, facts, save);
    assertEquals("COMMITTED", receipt.required("phase").asText());
    assertEquals("2", receipt.required("resultRevision").asText());
    facts.put("officialGraphSave", receipt);
  }

  JsonNode saveGraph(String tree, String token, Map<String, Object> facts, Map<String, Object> save) throws Exception {
    return saveGraph(tree,token,facts,save,observeTime || continuous || debugProbe != null);
  }

  JsonNode saveGraph(String tree, String token, Map<String, Object> facts, Map<String, Object> save,
      boolean queryUnknown) throws Exception {
    var response = exchange("POST", tree + "/saves", token, save);
    if (response.statusCode() == 503) {
      String code = JSON.readTree(response.body()).path("code").asText();
      if (queryUnknown && "GRAPH_RESULT_UNKNOWN".equals(code)) {
        // 数据库连接中断时，先查询原请求；已经接纳的保存只推进原责任。
        var request = tree.substring(0, tree.lastIndexOf("/graphs/")) + "/graph-save-requests/" + save.get("saveId");
        facts.put("graphSaveResponseUnknown", save.get("saveId"));
        var recovery = exchange("GET", request, token, null);
        if (recovery.statusCode() == 503) recovery = exchange("GET", request, token, null);
        if (recovery.statusCode() == 200) {
          var row = JSON.readTree(recovery.body());
          if ("COMMITTED".equals(row.path("phase").asText())) return row;
          response = exchange("POST", request + "/resume", token, null);
        } else if (recovery.statusCode() == 404) {
          response = exchange("POST", tree + "/saves", token, save);
        }
      } else if ("GRAPH_ANALYSIS_UNAVAILABLE".equals(code)) {
        // 规划暂不可用发生在写入意图之前。保留编辑要求的原保存身份，验证服务允许的同请求重试。
        facts.put("retriedInitialSaveId", save.get("saveId"));
        response = exchange("POST", tree + "/saves", token, save);
      }
    }
    assertEquals(200, response.statusCode(), response.body());
    return JSON.readTree(response.body());
  }

  private static Map<String, Object> graphSave(B1InstallationScenario endpoints, B1InstallationScenario period,
      String endpointGeneration, String periodGeneration, boolean kelvin) {
    var nodes = List.of(node("source", endpoints.digest(), "example.test.counter", endpointGeneration,
            kelvin ? "{\"role\":\"source\",\"kelvin\":true}" : "{\"role\":\"source\"}"),
        node("period", period.digest(), "gewu.industrial.period-temperature", periodGeneration,
            periodConfig(ORIGIN + 1_000)),
        node("sink", endpoints.digest(), "example.test.counter", endpointGeneration, "{\"role\":\"sink\"}"));
    var edges = List.of(edge("source-period", "source", "period"), edge("period-sink", "period", "sink"));
    return Map.of("saveId", UUID.randomUUID().toString(), "expectedRevision", "0", "title", "一分钟温度",
        "graphJson", JSON.writeValueAsString(Map.of("nodes", nodes, "edges", edges)), "editorStateJson", "{}");
  }

  static Map<String, String> node(String id, String digest, String type, String generation, String config) {
    return Map.of("nodeId", id, "packageDigest", digest, "operatorType", type, "catalogGeneration", generation, "configJson", config);
  }

  private static boolean continuousPlan() {
    return Boolean.getBoolean("t07.continuous") && !Boolean.getBoolean("t07.legacy-red");
  }

  static int continuousPort() throws java.io.IOException {
    // 故障恢复固定 RPC 地址。初次选择避开 Windows 默认外连临时端口范围，避免保留后被 JDBC 等出站连接占用。
    for (int attempt = 0; attempt < 64; attempt++) {
      int candidate = java.util.concurrent.ThreadLocalRandom.current().nextInt(22_000, 43_001);
      try (var socket = new java.net.ServerSocket()) {
        socket.setReuseAddress(false);
        socket.bind(new java.net.InetSocketAddress("127.0.0.1", candidate));
        return candidate;
      } catch (java.net.BindException occupied) {
        // 此地址已由另一夹具或本机服务占用，保留原进程并继续选择。
      }
    }
    throw new java.io.IOException("持续恢复夹具未找到可用于固定 RPC 地址的端口");
  }

  private static String periodConfig(long origin) {
    return continuousPlan() ? "{\"inputMode\":\"CONTINUOUS\",\"windowOriginMillis\":" + origin + "}"
        : "{\"windowOriginMillis\":" + origin + "}";
  }

  static Map<String, Object> edge(String id, String from, String to) {
    return Map.of("edgeId", id, "from", Map.of("nodeId", from, "portId", "out"), "to", Map.of("nodeId", to, "portId", "in"));
  }

  static String graphPath(String origin, B1InstallationScenario business) {
    return origin + "/api/workbench/spaces/" + business.space() + "/graphs";
  }

  private static JsonNode configureInBrowser(Path root, Path evidence, Browser browser, B1InstallationScenario business,
      String graph, String observer) throws Exception {
    Path result = evidence.resolve("browser-facts.json");
    Path config = Files.writeString(root.resolve("period-browser-private.json"), JSON.writeValueAsString(Map.of(
        "managementOrigin", browser.managementOrigin(), "pluginOrigin", browser.pluginOrigin(),
        "spaceId", business.space(), "userToken", business.userToken(), "graphId", graph,
        "observerToken", observer == null ? "" : observer,
        "windowOriginMillis", ORIGIN,
        "evidenceFile", result.toString(), "privateFailureFile", root.resolve("period-browser-private-error.txt").toString())));
    var ui = Path.of(required("t04.ui-root"));
    var child = new ProcessBuilder(required("t07.node"), ui.resolve("tests/acceptance/period-nginx-runner.mjs").toString(),
        config.toString()).directory(ui.toFile()).redirectErrorStream(true)
        .redirectOutput(evidence.resolve("browser-runner.log").toFile()).start();
    try {
      assertTrue(child.waitFor(135, TimeUnit.SECONDS));
      assertEquals(0, child.exitValue(), "浏览器结果见 browser-facts.json");
      return JSON.readTree(Files.readString(result));
    } finally {
      stop(child);
      Files.deleteIfExists(config);
    }
  }

  /** 故障复测可以沿用本测试空间已安装的包和保存的图。会话、状态与输入均在新范围重新产生。 */
  private String savedDebugGraph(String application,String graphs,String user,JsonNode prior) throws Exception {
    String proof = System.getProperty(application + ".debug-session-steps");
    if (debugProbe == null || proof == null) return null;
    assertNotNull(prior,"复用已存规则时还须提供各包的安装依据");
    var steps = JSON.readTree(Files.readString(Path.of(proof)));
    var first = steps.required(0);
    String graph = first.required("graphId").asText();
    var current = call("GET", graphs+"/"+graph, user,null,200);
    assertEquals("1", first.required("graphRevision").asText());
    assertEquals(first.required("graphRevision"),current.required("revision"));
    assertEquals(first.required("planFingerprint"),current.at("/analysis/plan/planFingerprint"));
    return graph;
  }

  JsonNode call(String method, String url, String token, Object body, int expected) throws Exception {
    var response = exchange(method, url, token, body);
    String path = URI.create(url).getPath();
    boolean debugRequest = path.contains("/debug-requests/");
    boolean debugSession = path.contains("/debug-sessions/");
    boolean command = debugSession && (path.endsWith("/advance") || path.endsWith("/cancel"))
        && body instanceof Map<?, ?> arguments && arguments.containsKey("commandId")
        && arguments.containsKey("expectedVersion");
    if (expected == 200 && (debugSession || debugRequest)
        && ("GET".equals(method) || ("POST".equals(method) && (command || debugRequest)))) {
      for (int retry = 0; retry < 3 && response.statusCode() == 503; retry++) {
        var reason = JSON.readTree(response.body()).path("code").asText();
        if (!Set.of("DEBUG_RESULT_UNKNOWN","DEBUG_CONTROL_RESULT_UNKNOWN","DEBUG_ACCEPTANCE_UNKNOWN").contains(reason)) break;
        Thread.sleep(500L * (retry + 1));
        if ("POST".equals(method)) {
          String original = command ? url.substring(0, url.lastIndexOf('/')) : url;
          var status = exchange("GET", original, token, null);
          if (debugRequest && status.statusCode() == 200) {
            response = status;
            break;
          }
          // 会话进度无法证明某个命令的结果。用原 commandId、版本和内容取回持久回执。
          if (status.statusCode() != 200 && status.statusCode() != 503
              && !(debugRequest && status.statusCode() == 404)) break;
        }
        response = exchange(method, url, token, body);
      }
    }
    // 这些入口可安全查询或以同一不可变请求续跑。故障注入的应答和逐轮提交仍逐项验明。
    boolean readSameRun = "GET".equals(method) && path.contains("/sample-starts/");
    if ((timeRecovery || continuous) && expected == 200 && (readSameRun || path.endsWith("/recoveries") || path.contains("/recoveries/")
        || path.endsWith("/execution/stop") || path.endsWith("/execution/finish") || path.endsWith("/execution/next")
        || path.endsWith("/execution/confirm") || path.endsWith("/execution/capture") || path.endsWith("/worker-preparation")
        || (continuous && (path.endsWith("/time-input") || path.endsWith("/time-input/records")
            || path.endsWith("/retention/compact"))))) {
      for (int retry = 0; retry < 3 && response.statusCode() == 503; retry++) {
        String code = JSON.readTree(response.body()).path("code").asText();
        if (!Set.of("TIME_INPUT_RESULT_UNKNOWN", "WORKER_PREPARATION_RESULT_UNKNOWN", "START_RESULT_UNKNOWN",
            "TIME_OBSERVATION_UNKNOWN").contains(code)) break;
        System.out.println("TIME_RECOVERY_RETRY_SAME_REQUEST " + code + " " + path);
        Thread.sleep(500);
        response = exchange(method, url, token, body);
      }
    }
    if (continuous && "POST".equals(method) && expected == 200 && path.contains("/recoveries/") && path.endsWith("/advance")) {
      for (int retry = 0; retry < 2 && response.statusCode() == 409; retry++) {
        if (!"WORKER_PACKAGE_NOT_AVAILABLE".equals(JSON.readTree(response.body()).path("code").asText())) break;

        // 实验环境的对象读取有暂时不可达的记录。只允许续接已持久围栏的同一恢复请求。
        var query = exchange("GET", url.substring(0, url.length() - "/advance".length()), token, null);
        if (query.statusCode() != 200 || !"FENCED".equals(JSON.readTree(query.body()).path("state").asText())) break;
        System.out.println("TIME_RECOVERY_RETRY_SAME_REQUEST WORKER_PACKAGE_NOT_AVAILABLE " + path);
        Thread.sleep(500);
        response = exchange(method, url, token, body);
      }
    }
    var received = response;
    assertEquals(expected, received.statusCode(), () -> method + " " + path + " " + received.body());
    return JSON.readTree(received.body());
  }

  private HttpResponse<String> exchange(String method, String url, String token, Object body) throws Exception {
    var publisher = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
    long timeoutMillis = url.contains("/debug-sessions/") ? 85_000 : 55_000;
    var graphBudget = Long.getLong("wp11.planning-budget-millis");
    if (debugProbe != null && graphBudget == null) graphBudget = 75000L;
    if (graphBudget != null && (url.endsWith("/saves") || url.endsWith("/plan-preview"))) {
      // 公共保存需要在整图规划之后持久化引用与修订，客户端观察窗口覆盖两个阶段。
      timeoutMillis = Math.max(timeoutMillis, Math.addExact(graphBudget, 20_000));
    }
    var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMillis(timeoutMillis))
        .header("Authorization", "Bearer " + token).header("Content-Type", "application/json").method(method, publisher).build();
    return http.send(request, HttpResponse.BodyHandlers.ofString());
  }

  static Map<String, String> wire(String value) {
    return Map.of("value", value);
  }

  static Properties properties(String... pairs) {
    var target = new Properties();
    for (int i = 0; i < pairs.length; i += 2) target.setProperty(pairs[i], pairs[i + 1]);
    return target;
  }

  static String required(String property) {
    return Objects.requireNonNull(System.getProperty(property), property);
  }

  private static void scrubPrivateSettings(Path root) throws Exception {
    // 只删除本次专属进程的身份及凭据装配文件，保留故障现场日志和未释放材料。
    for (var name : List.of("identities.properties", "proxy.properties", "graph.properties", "worker-private.properties",
        "control-private.properties", "resource.key", "sessions.properties", "preview.properties", "period-browser-private.json",
        "package-service.properties", "workbench-service.properties", "control-service.properties", "worker-service.properties",
        "effect-target-private.properties")) {
      Files.deleteIfExists(root.resolve(name));
    }
  }

  private void executeContinuous(String origin, B1InstallationScenario business, String user,
      String graph, String fingerprint, Map<String, Object> facts, Path evidence, ReceiptTargetFixture target,
      PeriodDeliveryVerifier.Restart controlRestart, PeriodDeliveryVerifier.Restart workerRestart) throws Exception {
    String runs = origin + "/api/control/spaces/" + business.space() + "/sample-starts";
    String requestId = "continuous-" + UUID.randomUUID();
    var run = call("POST", runs, user, Map.of("requestId", requestId, "taskId", requestId,
        "graphId", graph, "graphRevision", "2", "planFingerprint", fingerprint), 202);
    facts.put("requestId", requestId);
    facts.put("runId", run.required("runId").asText());
    facts.put("runScope", run.required("runScope").asText());
    facts.put("operationId", run.required("operationId").asText());

    String base = runs + "/" + requestId;
    String input = base + "/time-input";
    var register = new LinkedHashMap<String, Object>();
    register.put("dependencies", wire("1"));
    register.put("partitions", List.of(Map.of("id", "p0", "sourceEpoch", 1)));
    if (continuousPlan()) {
      var retention = retiredCaptureReplay ? Map.of("segmentSize", 16, "maxRetainedPositions", 64)
          : continuousStop ? Map.of("segmentSize", 16, "maxRetainedPositions", 17)
          : continuousWatermarkJump ? Map.of("segmentSize", 2, "maxRetainedPositions", 8)
          : Map.of("segmentSize", 256, "maxRetainedPositions", 512);
      register.put("continuous", retention);
      var unexpectedH = new LinkedHashMap<>(register);
      unexpectedH.put("analysisRange", Map.of("startMillis", ORIGIN, "endMillis", ORIGIN + 60_000));
      expectCode(call("POST", input, user, unexpectedH, 400), "INVALID_TIME_INPUT_REQUEST");
    } else {
      // RED 只用于退回前的制品，实际追加 257 个位置，以原入口卡在旧的 256 限额为证。
      register.put("analysisRange", Map.of("startMillis", ORIGIN, "endMillis", ORIGIN + 8_000_000));
    }
    var registration = call("POST", input, user, register, 200);
    assertEquals(run.required("runScope").asText(), registration.at("/binding/runScope").asText());
    facts.put("registration", registration);
    assertEquals("PREPARED", call("POST", base + "/prepare", user, null, 200).required("phase").asText());
    assertEquals("OPERATORS_PREPARED", prepareOriginalWorker(base, user, facts).required("state").asText());
    call("POST", base + "/unit-authority", user, null, 200);
    assertEquals("RUNNING", call("POST", input + "/execution/activate", user, null, 200).at("/gate/mode").asText());

    var verifier = new PeriodContinuousVerifier(this::call, origin, base, user, registration, facts, evidence);
    if (!continuousPlan()) {
      verifier.requireLegacyCrossing();
    } else if (retiredCaptureReplay) {
      verifier.verifyReleasedCaptureReplay(target, controlRestart, workerRestart);
    } else if (continuousStop) {
      verifier.verifyQuotaAndStop(target, workerRestart, timeBrowser);
    } else if (continuousWatermarkJump) {
      verifier.verifyWatermarkJumpAndSegmentReclamation();
    } else {
      verifier.verifySourceReplays(controlRestart);
    }
  }

  private void verifySavedContinuousRead(String origin, B1InstallationScenario business, String user,
      JsonNode former, Map<String, Object> facts, Path evidence) throws Exception {
    // 原运行仍由事务库持有。本复验仅调用正式读取入口，不推进输入、帧、输出或 Worker 所有权。
    String requestId;
    try (var connection = evidenceConnection(); var query = connection.prepareStatement(
        "SELECT request_id FROM task_run_start WHERE operation_id=? AND run_scope=? AND space_id=? AND run_id=?")) {
      connection.setReadOnly(true);
      query.setString(1, former.required("operationId").asText());
      query.setString(2, former.required("runScope").asText());
      query.setString(3, business.space());
      query.setString(4, former.required("runId").asText());
      try (var rows = query.executeQuery()) {
        assertTrue(rows.next());
        requestId = rows.getString(1);
        assertFalse(rows.next());
      }
    }
    assertTrue(requestId.startsWith("continuous-"));
    facts.put("requestId", requestId);
    for (String field : List.of("runId", "runScope", "operationId")) facts.put(field, former.required(field).asText());
    String base = origin + "/api/control/spaces/" + business.space() + "/sample-starts/" + requestId;
    var verifier = new PeriodContinuousVerifier(this::call, origin, base, user, former.required("registration"), facts, evidence);
    if (continuousStop) {
      verifier.verifyPreviouslyCompactedSource(former);
    } else {
      verifier.verifyPreviouslyCompletedSource(former);
      if (timeBrowser != null) {
        timeBrowser.witness("continuous-detail-truncated", Map.of("operation", former.required("operationId").asText(),
            "retained", 260, "capacity", 512, "backpressured", false, "pendingCapture", 0, "totalEffects", 130));
      }
    }
  }

  private void execute(String origin, B1InstallationScenario business, String user, String reader,
      String graph, String fingerprint, Map<String, Object> facts, boolean closeFault, Path workerWorkspace,
      ReceiptTargetFixture receiptTarget, PeriodDeliveryVerifier.Restart controlRestart,
      PeriodDeliveryVerifier.Restart workerRestart, PeriodWorkerReplyFixture workerReplies) throws Exception {
    String startUrl = origin + "/api/control/spaces/" + business.space() + "/sample-starts";
    String newTask = System.getProperty("t05.saved-graph-proof") == null ? null : "period-recovery-" + UUID.randomUUID();
    // 额度和双空间用例独立于浏览器启动回执故障，复用同一正式启动接口。
    var run = timeBrowser == null || captureQuota
        ? call("POST", startUrl, user, Map.of("requestId", newTask == null ? "period-start" : newTask,
            "taskId", newTask == null ? "period-task" : newTask, "graphId", graph,
            "graphRevision", "2", "planFingerprint", fingerprint), 202)
        : timeBrowser.witness("start", Map.of("graph", graph)).required("accepted");
    String scope = run.required("runScope").asText();
    String requestId = run.required("requestId").asText();
    observedOperation = run.required("operationId").asText();
    facts.put("runId", run.required("runId").asText());
    facts.put("runScope", scope);
    facts.put("operationId", run.required("operationId").asText());
    String base = startUrl + "/" + requestId;
    String input = base + "/time-input";
    String execution = input + "/execution";
    var recovery = timeRecovery ? new PeriodRecoveryVerifier(this::call, controlRestart, workerRestart, workerReplies,
        base, user, facts) : null;
    var partitions = List.of(Map.of("id", "p0", "sourceEpoch", 1));
    var withoutH = Map.of("dependencies", wire("1"), "partitions", partitions);
    expectCode(call("POST", input, user, withoutH, 409), "TIME_ANALYSIS_RANGE_REQUIRED_OR_UNEXPECTED");
    var registration = call("POST", input, user, Map.of("dependencies", wire("1"), "partitions", partitions,
        "analysisRange", Map.of("startMillis", ORIGIN, "endMillis", ORIGIN + 90_000)), 200);
    assertEquals(scope, registration.at("/binding/runScope").asText());
    facts.put("runSpecFingerprint", registration.at("/binding/runSpecFingerprint").asText());
    String lane = registration.at("/lanes/0/laneId").asText();
    assertFalse(lane.isBlank());
    assertEquals("PREPARED", call("POST", base + "/prepare", user, null, 200).required("phase").asText());
    assertEquals("OPERATORS_PREPARED", prepareOriginalWorker(base, user, facts).required("state").asText());
    call("POST", base + "/unit-authority", user, null, 200);
    assertEquals("RUNNING", call("POST", execution + "/activate", user, null, 200).at("/gate/mode").asText());
    expectCode(call("POST", execution + "/finish", user, null, 409), "TIME_INPUT_END_PENDING");

    String records = input + "/records";
    expectCode(call("POST", records, user, envelope(lane, 2, "DATA", "gap", null,
        event("gap", "D1", 1, BigDecimal.ONE, "GOOD")), 409), "TIME_INPUT_LANE_GAP");
    expectCode(call("POST", records, user, envelope(lane, 1, "DATA", "miss", null,
        event("miss", "D1", 1, null, "GOOD")), 400), "TIME_INPUT_DATA_CONTRACT_INVALID");
    expectCode(call("POST", records, user, envelope(lane, 1, "DATA", "nil", null,
        event("nil", "D1", 1, NullValue.INSTANCE, "GOOD")), 400), "TIME_INPUT_DATA_CONTRACT_INVALID");
    put(records, user, lane, 1, "e1", "D1", 0, 20, "GOOD");
    put(records, user, lane, 2, "e2", "D2", 0, 10, "GOOD");
    put(records, user, lane, 3, "e3", "D1", 50_000, 30, "GOOD");
    var e4 = put(records, user, lane, 4, "e4", "D1", 20_000, 22, "GOOD");
    assertEquals(e4, put(records, user, lane, 4, "e4", "D1", 20_000, 22, "GOOD"));
    expectCode(call("POST", records, user, envelope(lane, 4, "DATA", "e4", null,
        event("e4", "D1", 20_000, BigDecimal.valueOf(23), "GOOD")), 409), "TIME_INPUT_DELIVERY_CONFLICT");
    put(records, user, lane, 5, "e5", "D1", 20_000, 24, "GOOD");
    put(records, user, lane, 6, "e6", "D2", 59_999, 14, "GOOD");
    put(records, user, lane, 7, "e7", "D1", 40_000, 999, "BAD");
    put(records, user, lane, 8, "e8", "D1", 60_000, 40, "GOOD");
    expectCode(call("POST", base + "/cancel", user, null, 409), "TIME_INPUT_SETTLEMENT_REQUIRED");
    assertEquals("PREPARED", call("GET", base, user, null, 200).required("phase").asText());
    if (recovery != null && !eofOnly) recovery.beforeR();
    drain(execution, user, scope, false);
    assertEquals(0, results(execution, user, scope).required("totalEffects").asInt());
    if (timeBrowser != null) timeBrowser.witness("no-watermark", Map.of("operation", observedOperation, "graph", graph));

    call("POST", records, user, envelope(lane, 9, "WATERMARK", "w60", stamp(60_000), null), 200);
    if (recovery != null && !eofOnly) recovery.duringWatermark();
    if (captureQuota) {
      var confirmed = drain(execution, user, scope, true);
      boolean quotaDenied = false;
      for (var candidate : confirmed) {
        var response = exchange("POST", execution + "/capture", user, candidate);
        if (response.statusCode() == 409) {
          expectCode(JSON.readTree(response.body()), "TIME_EXECUTION_CAPTURE_LIMIT");
          quotaDenied = true;
          break;
        }
        assertEquals(200, response.statusCode(), response.body());
      }
      assertTrue(quotaDenied);
      var limited = results(execution, user, scope);
      assertEquals(1, limited.required("totalEffects").asInt());
      facts.put("quotaCapture", limited);
      facts.put("quotaRejected", true);
      timeBrowser.witness("quota", Map.of("operation", observedOperation));
      return;
    }
    drain(execution, user, scope, false);
    var full = results(execution, user, scope);
    assertEquals(2, full.required("totalEffects").asInt());
    verifyResults(full, false);
    facts.put("afterW60", full);
    if (recovery != null && !eofOnly) recovery.stopAndResume();
    call("GET", execution + "/results/16", reader, null, 403);

    put(records, user, lane, 10, "e9", "D1", 30_000, 100, "GOOD");
    put(records, user, lane, 11, "e10", "D1", 70_000, 44, "GOOD");
    put(records, user, lane, 12, "e11", "D2", 80_000, 18, "GOOD");
    put(records, user, lane, 13, "outside-h", "D1", 90_000, 900, "GOOD");
    if (recovery != null) drain(execution, user, scope, false);
    call("POST", records, user, envelope(lane, 14, "INPUT_END", "end", null, null), 200);
    if (recovery != null) recovery.beforeTerminalIssued();
    var pending = drain(execution, user, scope, true);
    assertFalse(pending.isEmpty());
    assertEquals(2, results(execution, user, scope).required("totalEffects").asInt());
    expectCode(call("POST", execution + "/finish", user, null, 409), "TIME_EXECUTION_CAPTURE_PENDING");
    if (timeBrowser != null) timeBrowser.witness("capture-pending", Map.of("operation", observedOperation));
    if (recovery != null) recovery.beforeTerminalCapture();
    for (var candidate : pending) capture(execution, user, candidate);

    var output = results(execution, user, scope);
    assertEquals(4, output.required("totalEffects").asInt());
    verifyResults(output, true);
    facts.put("afterH90", output);
    var view = call("GET", input, user, null, 200);
    assertEquals(ORIGIN + 60_000L, view.at("/binding/safeWatermarkMillis").asLong());
    assertEquals("ENDED", view.at("/lanes/0/settledMode").asText());
    assertEquals(14, view.at("/lanes/0/settled").asInt());
    facts.put("inputAfterEnd", view);
    if (receiptTarget != null) {
      facts.put("externalDelivery", new PeriodDeliveryVerifier(this::call, receiptTarget, controlRestart,
          (phase, effect) -> {
            if (timeBrowser == null) return;
            timeBrowser.witness(phase, Map.of("operation", observedOperation, "effectId", effect.required("effectId").asText(),
                "frameDigest", effect.required("frameDigest").asText(), "receiptId", effect.path("receiptId").asText("")));
          })
          .verify(startUrl, execution, run.required("operationId").asText(), user, reader, output, noTargetLookup));
      if (noTargetLookup) {
        var incomplete = call("GET", base, user, null, 200);
        assertEquals("PREPARED", incomplete.required("phase").asText());
        assertEquals(scope, incomplete.required("runScope").asText());
        facts.put("retainedRun", incomplete);
        return;
      }
    }
    if (closeFault) {
      expectCode(call("POST", execution + "/finish", user, null, 503), "WORKER_PREPARATION_RESULT_UNKNOWN");
      assertEquals("STOPPING", call("GET", base, user, null, 200).required("phase").asText());
      try (var connection = evidenceConnection(); var files = Files.list(workerWorkspace)) {
        connection.setReadOnly(true);
        assertTrue(files.findAny().isPresent(), "失败时仍应保留真实插件目录");
        var open = column(connection, "SELECT state FROM package_run_reference WHERE run_id=? AND space_id=? ORDER BY digest",
            run.required("runId").asText(), business.space());
        var worker = column(connection, "SELECT state FROM task_worker_preparation WHERE operation_id=?",
            run.required("operationId").asText());
        // 包服务的权威用途状态为 ACTIVE，控制面投影用 ACQUIRED。
        assertEquals(List.of("ACTIVE", "ACTIVE"), open);
        assertEquals(List.of("OPERATORS_PREPARED"), worker);
        facts.put("firstCloseFailed", Map.of("runtimePhase", "STOPPING", "runReferences", open,
            "workerDirectoryRetained", true, "workerDurableState", worker));
      }
    }
    if (timeBrowser != null && !closeFault) {
      timeBrowser.witness("finish", Map.of("operation", observedOperation, "requestId", requestId));
    }
    boolean holdAfterLostClose = recovery != null && !eofOnly;
    var completed = holdAfterLostClose ? recovery.loseFinalClose() : call("POST", execution + "/finish", user, null, 200);
    assertEquals(holdAfterLostClose ? "FINISHED_HELD" : "COMPLETED", completed.required("phase").asText());
    assertEquals(scope, completed.required("runScope").asText());
    assertEquals(completed, call("POST", execution + "/finish", user, null, 200));
    assertEquals(output, results(execution, user, scope));
    facts.put("completion", completed);
    if (timeBrowser != null) {
      timeBrowser.witness("completed", Map.of("operation", observedOperation));
      timeBrowser.witness("access", Map.of("operation", observedOperation, "requestId", requestId));
    }
  }

  private JsonNode prepareOriginalWorker(String base, String token, Map<String, Object> facts) throws Exception {
    String url = base + "/worker-preparation";
    if (!noTargetLookup) return call("POST", url, token, null, 200);

    // 无查证用例只允许接口接续同一个 Worker 准备命令，材料与完整准备结果仍由正式链路确认。
    for (int retries = 0; ; retries++) {
      var result = exchange("POST", url, token, null);
      var body = JSON.readTree(result.body());
      if (result.statusCode() == 503 && "WORKER_PREPARATION_RESULT_UNKNOWN".equals(body.path("code").asText())
          && retries < 3) {
        facts.put("workerPreparationRetriedOnOriginalRequest", retries + 1);
        Thread.sleep(1_000);
        continue;
      }
      assertEquals(200, result.statusCode(), result.body());
      return body;
    }
  }

  private void verifyPublicationBoundaries(String origin, B1InstallationScenario business, String graph,
      String fingerprint, Map<String, Object> facts) throws Exception {
    String user = business.userToken();
    var cases = new ArrayList<Map<String, Object>>();
    for (var variant : List.of("after-h", "observation-later", "overflow")) {
      String startUrl = origin + "/api/control/spaces/" + business.space() + "/sample-starts";
      var run = call("POST", startUrl, user, Map.of("requestId", variant, "taskId", variant, "graphId", graph,
          "graphRevision", "2", "planFingerprint", fingerprint), 202);
      String scope = run.required("runScope").asText();
      String base = startUrl + "/" + variant;
      String input = base + "/time-input";
      String records = input + "/records";
      String execution = input + "/execution";
      var registration = call("POST", input, user, Map.of("dependencies", wire("1"),
          "partitions", List.of(Map.of("id", "p0", "sourceEpoch", 1)),
          "analysisRange", Map.of("startMillis", ORIGIN, "endMillis", ORIGIN + 90_000)), 200);
      String lane = registration.at("/lanes/0/laneId").asText();
      call("POST", base + "/prepare", user, null, 200);
      call("POST", base + "/worker-preparation", user, null, 200);
      call("POST", base + "/unit-authority", user, null, 200);
      call("POST", execution + "/activate", user, null, 200);
      put(records, user, lane, 1, "tail", "D1", 80_000, 18, "GOOD");
      boolean overflow = "overflow".equals(variant);
      long published = overflow ? Long.MAX_VALUE : ORIGIN + 120_000;
      call("POST", records, user, envelope(lane, 2, "WATERMARK", "w-after-h", stampAbsolute(published), null), 200);
      drain(execution, user, scope, false);
      assertEquals(0, results(execution, user, scope).required("totalEffects").asInt(),
          "名义窗结束点晚于 H，须等待有界收尾");
      assertEquals(published, call("GET", input, user, null, 200).at("/binding/safeWatermarkMillis").asLong());
      boolean later = "observation-later".equals(variant);
      if (later) {
        put(records, user, lane, 3, "later-observation", "D1", 125_000, 700, "GOOD");
        drain(execution, user, scope, false);
      }
      String endId = "end";
      call("POST", records, user, envelope(lane, later ? 4 : 3, "INPUT_END", endId, null, null), 200);
      if (overflow) {
        expectCode(call("POST", execution + "/next", user, null, 409), "FINAL_PUBLICATION_TIME_OVERFLOW");
        assertEquals("DURABLE_ACCEPTED", call("GET", records + "/" + endId, user, null, 200).required("state").asText());
        assertEquals(0, results(execution, user, scope).required("totalEffects").asInt());
        expectCode(call("POST", execution + "/finish", user, null, 409), "TIME_INPUT_END_PENDING");
        cases.add(Map.of("variant", variant, "scope", scope, "runId", run.required("runId").asText(),
            "publishedMillis", published, "state", "FINAL_PUBLICATION_TIME_OVERFLOW"));
        continue;
      }
      drain(execution, user, scope, false);
      var results = results(execution, user, scope);
      assertEquals(1, results.required("totalEffects").asInt());
      var tail = EVENTS.decode(results.at("/effects/0/eventPayload").asText());
      long publication = ORIGIN + (later ? 125_000 : 120_001);
      assertEquals(absoluteTime(publication), tail.eventTime());
      assertEquals(time(60_000), tail.payload().values().get("start"));
      assertEquals(time(90_000), tail.payload().values().get("end"));
      assertEquals(time(120_000), tail.payload().values().get("nominalEnd"));
      assertEquals(Set.of("PARTIAL_TIME_RANGE"), tail.quality().flags());
      assertDecimal("18", tail.payload().values().get("avg"));
      assertEquals("COMPLETED", call("POST", execution + "/finish", user, null, 200).required("phase").asText());
      cases.add(Map.of("variant", variant, "scope", scope, "publishedMillis", published,
          "publicationMillis", publication, "rangeEndMillis", ORIGIN + 90_000, "effect", results.at("/effects/0")));
    }
    facts.put("publicationBoundaries", cases);
  }

  private static byte[] periodWithFault(byte[] original) throws Exception {
    return replaceZip(original, (name, bytes) -> {
      if ("manifest.json".equals(name)) return new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
          .replace("io.gewu.examples.periodaggregate.PeriodAggregateFactory", "testplugin.CloseRetryPeriodFactory")
          .getBytes(java.nio.charset.StandardCharsets.UTF_8);
      if (!"backend/operator.jar".equals(name)) return bytes;
      var classes = new LinkedHashMap<String, byte[]>();
      for (String type : List.of("CloseRetryPeriodFactory", "CloseRetryPeriodFactory$Fault")) {
        String entry = "testplugin/" + type + ".class";
        classes.put(entry, Files.readAllBytes(SourcePolicy.root().resolve("package-service/target/test-classes/" + entry)));
      }
      return replaceZip(bytes, (entry, jarBytes) -> jarBytes, classes);
    }, Map.of());
  }

  @FunctionalInterface
  private interface EntryTransform { byte[] transform(String name, byte[] bytes) throws Exception; }

  private static byte[] replaceZip(byte[] source, EntryTransform transform, Map<String, byte[]> added) throws Exception {
    var result = new ByteArrayOutputStream();
    try (var in = new ZipInputStream(new ByteArrayInputStream(source)); var out = new ZipOutputStream(result)) {
      for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
        out.putNextEntry(new ZipEntry(entry.getName()));
        out.write(transform.transform(entry.getName(), in.readAllBytes()));
        out.closeEntry();
      }
      for (var entry : added.entrySet()) {
        out.putNextEntry(new ZipEntry(entry.getKey()));
        out.write(entry.getValue());
        out.closeEntry();
      }
    }
    return result.toByteArray();
  }

  private List<Map<String, JsonNode>> drain(String execution, String token, String scope, boolean holdData) throws Exception {
    var pending = new ArrayList<Map<String, JsonNode>>();
    for (int i = 0; i < 64; i++) {
      var response = call("POST", execution + "/next", token, null, 200);
      String state = response.required("state").asText();
      if ("WAITING".equals(state)) {
        if (!holdData) {
          for (var deferred : pending) capture(execution, token, deferred);
          return List.of();
        }
        return pending;
      }
      if ("SOURCE_PROGRESS_SETTLED".equals(state)) continue;
      assertTrue("COMMITTED".equals(state) || (timeRecovery && "AWAITING_CONFIRMATION".equals(state)), state);
      if (timeBrowser != null && observedOperation != null) timeBrowser.witnessUnconfirmed(observedOperation);
      var binding = response.required("binding");
      var frame = response.at("/receipt/frame");
      assertEquals(scope, binding.at("/runScope/value").asText());
      assertFalse(response.at("/receipt/recoveryConfirmed").asBoolean());
      var confirm = Map.of("binding", binding, "frame", frame);
      expectCode(call("POST", execution + "/capture", token, confirm, 409),
          "TIME_EXECUTION_RECOVERY_CONFIRMATION_REQUIRED");
      var confirmed = call("POST", execution + "/confirm", token, confirm, 200);
      assertTrue(confirmed.required("recoveryConfirmed").asBoolean());
      assertEquals(frame, confirmed.required("frame"));
      // 尾窗确认后保留真实待发责任，以验证收尾不能越过尚未捕获的结果。
      if (holdData) {
        pending.add(confirm);
      } else {
        var first = exchange("POST", execution + "/capture", token, confirm);
        if (timeRecovery && first.statusCode() == 503
            && "TIME_INPUT_RESULT_UNKNOWN".equals(JSON.readTree(first.body()).path("code").asText())) {
          first = exchange("POST", execution + "/capture", token, confirm);
        }
        if (first.statusCode() == 409) {
          expectCode(JSON.readTree(first.body()), "TIME_EXECUTION_PROGRESS_DEPENDENCY_PENDING");
          pending.add(confirm);
        } else {
          assertEquals(200, first.statusCode(), first.body());
          var stored = JSON.readTree(first.body());
          if (stored.required("effects").asInt() > 0) {
            assertEquals(stored, call("POST", execution + "/capture", token, confirm, 200));
          }
        }
      }
    }
    throw new AssertionError("有限输入在约定额度内未完成");
  }

  private void capture(String execution, String token, Map<String, JsonNode> receipt) throws Exception {
    var captured = call("POST", execution + "/capture", token, receipt, 200);
    if (captured.required("effects").asInt() > 0) {
      assertEquals(captured, call("POST", execution + "/capture", token, receipt, 200));
    }
  }

  private JsonNode results(String execution, String token, String scope) throws Exception {
    var result = call("GET", execution + "/results/16", token, null, 200);
    assertEquals(scope, result.required("runScope").asText());
    assertFalse(result.required("truncated").asBoolean());
    return result;
  }

  private void verifySpaceIndependence(String packageOrigin, String workbench, String control,
      B1InstallationScenario original, B1InstallationScenario peer, B1InstallationScenario aggregate,
      Map<String, Object> facts) throws Exception {
    // 两个组织同时持有同名设备 D1。原空间仍有未捕获责任，另一空间可独立完成。
    var installed = new LinkedHashMap<String, Object>();
    peer.install(http, workbench, installed);
    aggregate.install(http, workbench, installed);
    var graph = createGraph(workbench, peer, aggregate, generation(packageOrigin, peer),
        generation(packageOrigin, aggregate), installed);
    var user = peer.userToken();
    String plan = call("GET", graphPath(workbench, peer) + "/" + graph, user, null, 200)
        .at("/analysis/plan/planFingerprint").asText();
    String start = control + "/api/control/spaces/" + peer.space() + "/sample-starts";
    var run = call("POST", start, user, Map.of("requestId", "peer-start", "taskId", "period-task", "graphId", graph,
        "graphRevision", "1", "planFingerprint", plan), 202);
    String scope = run.required("runScope").asText();
    String operation = run.required("operationId").asText();
    assertNotEquals(facts.get("runScope"), scope);
    String base = start + "/peer-start";
    String input = base + "/time-input";
    String execution = input + "/execution";
    var bind = call("POST", input, user, Map.of("dependencies", wire("1"),
        "partitions", List.of(Map.of("id", "p0", "sourceEpoch", 1)),
        "analysisRange", Map.of("startMillis", ORIGIN, "endMillis", ORIGIN + 90_000)), 200);
    String lane = bind.at("/lanes/0/laneId").asText();
    assertEquals("PREPARED", call("POST", base + "/prepare", user, null, 200).required("phase").asText());
    assertEquals("OPERATORS_PREPARED", call("POST", base + "/worker-preparation", user, null, 200).required("state").asText());
    call("POST", base + "/unit-authority", user, null, 200);
    call("POST", execution + "/activate", user, null, 200);
    String records = input + "/records";
    put(records, user, lane, 1, "e1", "D1", 10_000, 81, "GOOD");
    call("POST", records, user, envelope(lane, 2, "WATERMARK", "w61", stamp(61_000), null), 200);
    call("POST", records, user, envelope(lane, 3, "INPUT_END", "end", null, null), 200);
    drain(execution, user, scope, false);
    var captured = results(execution, user, scope);
    assertEquals(1, captured.required("totalEffects").asInt());
    var result = EVENTS.decode(captured.at("/effects/0/eventPayload").asText());
    assertEquals(new TextValue("D1"), result.entityKey());
    assertDecimal("81", result.payload().values().get("avg"));
    assertEquals("COMPLETED", call("POST", execution + "/finish", user, null, 200).required("phase").asText());
    timeBrowser.witness("same-device", Map.of("operation", operation, "primaryOperation", observedOperation));
    var originalView = call("GET", control + "/api/control/spaces/" + original.space()
        + "/sample-starts/observations/" + observedOperation + "/time", original.userToken(), null, 200);
    assertTrue(originalView.at("/capture/quotaBlocked").asBoolean());
    assertFalse(originalView.at("/release/confirmed").asBoolean());
    facts.put("sameDeviceIsolation", Map.of("peerOperation", operation, "peerScope", scope,
        "peerCapture", captured, "primaryView", originalView));
  }

  private static void verifyResults(JsonNode result, boolean withTail) {
    record Expected(long count, String sum, String min, String max, String avg) {}
    var expected = new HashMap<>(Map.of("D1:0", new Expected(4, "96", "20", "30", "24"),
        "D2:0", new Expected(2, "24", "10", "14", "12")));
    if (withTail) {
      expected.put("D1:60000", new Expected(2, "84", "40", "44", "42"));
      expected.put("D2:60000", new Expected(1, "18", "18", "18", "18"));
    }
    var windows = new HashSet<String>();
    var ids = new HashSet<String>();
    for (var row : result.required("effects")) {
      var output = EVENTS.decode(row.required("eventPayload").asText());
      assertEquals("temperature-window", output.recordKind());
      assertEquals(output.eventId().value(), row.required("effectId").asText());
      assertTrue(ids.add(output.eventId().value()));
      var fields = output.payload().values();
      long start = ((TimestampValue) fields.get("start")).instant().toEpochMilli() - ORIGIN;
      boolean partial = start == 60_000;
      long end = partial ? 90_000 : 60_000;
      assertTrue(windows.add(((TextValue) fields.get("windowId")).value()));
      assertEquals(time(end), fields.get("end"));
      assertEquals(time(start + 60_000), fields.get("nominalEnd"));
      assertEquals(time(end), output.eventTime());
      assertEquals(Set.of(partial ? "PARTIAL_TIME_RANGE" : "GOOD"), output.quality().flags());
      var value = expected.remove(((TextValue) output.entityKey()).value() + ":" + start);
      assertNotNull(value);
      assertEquals(new Int64Value(value.count()), fields.get("count"));
      assertDecimal(value.sum(), fields.get("sum"));
      assertDecimal(value.min(), fields.get("min"));
      assertDecimal(value.max(), fields.get("max"));
      assertDecimal(value.avg(), fields.get("avg"));
    }
    assertTrue(expected.isEmpty());
  }

  private static void assertDecimal(String expected, PublicValue value) {
    assertEquals(0, new BigDecimal(expected).compareTo(((DecimalValue) value).value()));
  }

  private JsonNode put(String records, String token, String lane, int seq, String id, String device,
      long millis, long value, String quality) throws Exception {
    return call("POST", records, token, envelope(lane, seq, "DATA", id, null,
        event(id, device, millis, BigDecimal.valueOf(value), quality)), 200);
  }

  static String event(String id, String device, long millis, Object value, String quality) {
    Map<String, PublicValue> values = value == null ? Map.of() : Map.of("value",
        value instanceof BigDecimal decimal ? new DecimalValue(decimal.setScale(2)) : (PublicValue) value);
    return EVENTS.encode(new EventRecord(new Identity(id), new OutputRecord("measurement", new TextValue(device),
        time(millis), new ObjectValue(values), new Quality(Set.of(quality), null, List.of()), new RecordChange.Append()), Map.of()));
  }

  static Object envelope(String lane, int sequence, String kind, String deliveryId, Object watermark, String payload) {
    var input = new LinkedHashMap<String, Object>();
    input.put("kind", kind);
    input.put("position", Map.of("sourcePartition", wire("p0"), "sourceEpoch", 1, "sourcePosition", sequence,
        "laneId", wire(lane), "laneSequence", sequence));
    input.put("deliveryId", wire(deliveryId));
    input.put("watermark", watermark);
    input.put("eventPayload", payload);
    return Map.of("dependencies", wire("1"), "input", input);
  }

  static Object stamp(long millis) {
    return stampAbsolute(Math.addExact(ORIGIN, millis));
  }

  private static Object stampAbsolute(long millis) {
    var time = absoluteTime(millis);
    return Map.of("epochSeconds", time.epochSeconds(), "nanoAdjustment", time.nanoAdjustment());
  }

  static TimestampValue time(long millis) {
    return absoluteTime(Math.addExact(ORIGIN, millis));
  }

  private static TimestampValue absoluteTime(long millis) {
    var instant = Instant.ofEpochMilli(millis);
    return new TimestampValue(instant.getEpochSecond(), instant.getNano());
  }

  private static void expectCode(JsonNode failure, String code) {
    assertEquals(code, failure.required("code").asText());
  }

  private static void checkRelease(Map<String, Object> facts, String space, boolean retained) throws Exception {
    checkRelease(facts, space, retained, false);
  }

  private static void checkRelease(Map<String, Object> facts, String space, boolean retained, boolean kafka) throws Exception {
    try (var connection = evidenceConnection()) {
      connection.setReadOnly(true);
      var operation = facts.get("operationId").toString();
      var run = facts.get("runId").toString();
      var controls = column(connection, "SELECT state FROM task_run_package_reference WHERE operation_id=? ORDER BY digest", operation);
      var packages = column(connection, "SELECT state FROM package_run_reference WHERE run_id=? AND space_id=? ORDER BY digest", run, space);
      var worker = column(connection, "SELECT state FROM task_worker_preparation WHERE operation_id=?", operation);
      var gate = column(connection, "SELECT mode FROM task_run_gate WHERE operation_id=?", operation);
      var units = column(connection, "SELECT DISTINCT state FROM task_unit_assignment WHERE operation_id=?", operation);
      assertEquals(retained ? List.of("ACQUIRED", "ACQUIRED") : List.of("CLOSED", "CLOSED"), controls);
      assertEquals(retained ? List.of("ACTIVE", "ACTIVE") : List.of("RELEASED", "RELEASED"), packages);
      assertEquals(retained ? List.of("OPERATORS_PREPARED") : List.of("CLOSED"), worker);
      assertEquals(List.of("CLOSED"), gate);
      assertEquals(List.of("REVOKED"), units);
      if (retained) {
        var invalidated = column(connection,
            "SELECT CONCAT(session_id,':',successor_session_id,':',gate_revision) FROM task_time_worker_retirement "
                + "WHERE operation_id=? AND released=FALSE ORDER BY gate_revision", operation);
        assertEquals(5, invalidated.size(), "每个未知关闭责任应保留独立的会话和围栏证据");
        facts.put("unreleasedWorkerCommands", invalidated);
      }
      var nativeDiscards = column(connection, "SELECT CONCAT(delivery_id, ':', reason) FROM task_time_input_discard "
          + "WHERE operation_id=? ORDER BY delivery_id", operation);
      var discards = kafka ? kafkaDiscardEvents(connection, operation, nativeDiscards) : nativeDiscards;
      assertEquals(List.of("e7:BAD_QUALITY", "e9:LATE", "outside-h:OUTSIDE_ANALYSIS_RANGE"), discards);
      facts.put("discardEvidence", discards);
      facts.put("released", Map.of("controlReferences", controls, "packageReferences", packages, "worker", worker, "gate", gate, "units", units));
    }
  }

  private static List<String> kafkaDiscardEvents(java.sql.Connection connection, String operation, List<String> nativeDiscards)
      throws Exception {
    var sampleIds = new HashMap<String, String>();
    try (var query = connection.prepareStatement("SELECT delivery_id, event_id FROM task_time_input_material "
        + "WHERE operation_id=? AND event_id IN ('e7','e9','outside-h')")) {
      query.setString(1, operation);
      try (var rows = query.executeQuery()) {
        while (rows.next()) sampleIds.put(rows.getString("delivery_id"), rows.getString("event_id"));
      }
    }
    return nativeDiscards.stream().map(discard -> {
      String[] fields = discard.split(":", 2);
      assertTrue(fields[0].startsWith("kafka-delivery-"));
      assertTrue(sampleIds.containsKey(fields[0]), "异常事实须引用真实 Kafka 接管材料");
      return sampleIds.get(fields[0]) + ":" + fields[1];
    }).sorted().toList();
  }

  private static void verifyCloseCallback(Path evidence, Map<String, Object> facts) throws Exception {
    try (var files = Files.list(evidence)) {
      var worker = files.filter(file -> file.getFileName().toString().startsWith("worker-service-")
          && file.getFileName().toString().endsWith(".log")).findFirst().orElseThrow();
      String log = Files.readString(worker);
      assertEquals(1, log.lines().filter(line -> line.equals("PERIOD_CLOSE_RETRY_FIXTURE firstFailure")).count());
      assertEquals(1, log.lines().filter(line -> line.equals("PERIOD_CLOSE_RETRY_FIXTURE released")).count());
      facts.put("retriedOriginalPluginClose", true);
    }
  }

  private static List<String> column(java.sql.Connection connection, String query, String... parameters) throws Exception {
    try (var statement = connection.prepareStatement(query)) {
      for (int i = 0; i < parameters.length; i++) statement.setString(i + 1, parameters[i]);
      var values = new ArrayList<String>();
      try (var rows = statement.executeQuery()) {
        while (rows.next()) values.add(rows.getString(1));
      }
      return List.copyOf(values);
    }
  }
}
