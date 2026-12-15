package io.gewu.platform.verification;

import static io.gewu.platform.verification.PreviewApplicationsIT.*;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.plan.SampleRound;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 使用独立服务制品，代理使已处理的原请求对调用方成为结果未知。 */
final class ControlStartScenario implements AutoCloseable {
  private final HttpClient http;
  private final Path root;
  private final Path evidence;
  private final B1InstallationScenario business;
  private final String reader;
  private final String workbench;
  private final String origin;
  private final Properties settings;
  private final List<Process> owned;
  private final HttpServer proxy;
  private final AtomicInteger acquisitions = new AtomicInteger();
  private final AtomicInteger dropped = new AtomicInteger();
  private final AtomicInteger recoveryPosts = new AtomicInteger();
  private final AtomicInteger recoveredRunPosts = new AtomicInteger();
  private final AtomicInteger recoveryReleasePosts = new AtomicInteger();
  private final AtomicInteger missingPackageReads=new AtomicInteger();
  private volatile String unavailableMaterialPath;
  private final JsonMapper json = JsonMapper.builder().build();
  private Process control;
  private String requestId;
  private JsonNode prepared;
  private JsonNode workerPrepared;
  private JsonNode initialAuthority;
  private JsonNode stagedInput;
  private JsonNode ingressReady;
  private String freshGraphRevision;
  private String freshPlanFingerprint;
  private WorkerStartScenario worker;
  private ReceiptTargetFixture receiptTarget;
  private RunAuditIndexFixture auditIndex;
  private boolean trustAuditIndex;

  ControlStartScenario(HttpClient http, Path root, Path evidence, B1InstallationScenario business, String reader,
      String packageOrigin, String workbench, String bridgeToken, String controllerToken,String workerToken,List<Process> owned)
      throws Exception {
    this.http = http;
    this.root = root;
    this.evidence = evidence;
    this.business = business;
    this.reader = reader;
    this.workbench = workbench;
    this.owned = owned;
    int port = port();
    origin = "http://127.0.0.1:" + port;
    settings = PreviewApplicationsIT.base(port);
    proxy = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    proxy.createContext("/internal/package-runs/", exchange -> {
      try (exchange) {
        String path=exchange.getRequestURI().getPath();
        if (exchange.getRequestMethod().equals("GET") && path.equals(unavailableMaterialPath)) {
          missingPackageReads.incrementAndGet();
          exchange.getResponseHeaders().set("Content-Type","application/json");
          byte[] rejected="{\"code\":\"RUN_MATERIAL_NOT_FOUND\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(404,rejected.length);
          exchange.getResponseBody().write(rejected);
          return;
        }
        var outbound = HttpRequest.newBuilder(URI.create(packageOrigin + exchange.getRequestURI()))
            .timeout(Duration.ofSeconds(15)).header("Content-Type","application/json");
        for(String name : List.of("Authorization","X-Gewu-Service-Authorization")) {
          String value = exchange.getRequestHeaders().getFirst(name);
          if (value!=null) outbound.header(name,value);
        }
        byte[] body = exchange.getRequestBody().readAllBytes();
        var result = http.send(outbound.method(exchange.getRequestMethod(),HttpRequest.BodyPublishers.ofByteArray(body)).build(),
            HttpResponse.BodyHandlers.ofByteArray());
        if (exchange.getRequestMethod().equals("POST") && exchange.getRequestURI().getPath().endsWith("/references")) {
          int index = acquisitions.incrementAndGet();
          if (index==1 && result.statusCode()==201) {
            dropped.incrementAndGet();
            exchange.sendResponseHeaders(502,-1);
            return;
          }
        }
        if (Boolean.getBoolean("wp07.checkpoint") && exchange.getRequestMethod().equals("POST")
            && exchange.getRequestURI().getPath().endsWith("/recovery-references")
            && recoveryPosts.incrementAndGet()==1 && result.statusCode()==201) {
          exchange.sendResponseHeaders(502,-1);
          return;
        }
        if (Boolean.getBoolean("wp07.resume") && exchange.getRequestMethod().equals("POST")
            && exchange.getRequestURI().getPath().endsWith("/run-references")
            && recoveredRunPosts.incrementAndGet()==1 && result.statusCode()==201) {
          exchange.sendResponseHeaders(502,-1);
          return;
        }
        if (Boolean.getBoolean("wp07.checkpoint") && exchange.getRequestMethod().equals("POST")
            && exchange.getRequestURI().getPath().contains("/recovery-references/")
            && exchange.getRequestURI().getPath().endsWith("/release")
            && recoveryReleasePosts.incrementAndGet()==1 && result.statusCode()==200) {
          exchange.sendResponseHeaders(502,-1);
          return;
        }
        exchange.getResponseHeaders().set("Content-Type",result.headers().firstValue("Content-Type").orElse("application/json"));
        if (path.endsWith("/material")) {
          for (String name : List.of("X-Gewu-Run-Id","X-Gewu-RunSpec-Fingerprint","X-Gewu-Package-Digest",
              "X-Gewu-Catalog-Generation","X-Gewu-Validation-Attempt","X-Gewu-Validated-Sdk"))
            result.headers().firstValue(name).ifPresent(value -> exchange.getResponseHeaders().set(name,value));
        }
        exchange.sendResponseHeaders(result.statusCode(),result.body().length);
        exchange.getResponseBody().write(result.body());
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    });
    try {
      var connectorId = Map.of("descriptorDigest",Map.of("value",business.digest()));
      var source = new HashMap<>(connectorId); source.put("profile",Map.of("value","sample-in"));
      var sink = new HashMap<>(connectorId); sink.put("profile",Map.of("value",sampleSinkProfile()));
      var profile = Files.writeString(root.resolve("sample-profile.json"),json.writeValueAsString(Map.of(
          "finiteSources",List.of(source),"captureSinks",List.of(sink),
          "timeProfiles",List.of(Map.of("value","event-time")),"orderingProfiles",List.of(Map.of("value","ordered"),Map.of("value","unordered")),
          "publicationProfiles",List.of(Map.of("value","append")),"resourceClasses",List.of(Map.of("value","default")))));
      var privateSettings = new Properties();
      privateSettings.setProperty("connections.file",System.getProperty("t02.connections"));
      privateSettings.setProperty("workbench.origin",workbench);
      privateSettings.setProperty("packages.origin","http://127.0.0.1:" + proxy.getAddress().getPort());
      privateSettings.setProperty("workbench.token",bridgeToken);
      privateSettings.setProperty("packages.token",controllerToken);
      privateSettings.setProperty("service.actor","control-runtime");
      privateSettings.setProperty("sample.profile-file",profile.toString());
      privateSettings.setProperty("sample.result-fields",
          "payload.temperature,payload.count,payload.max,payload.trigger,trace.parent,entityKey,eventTime,quality,recordKind,change");
      privateSettings.setProperty("request.timeout-millis","20000");
      if (Boolean.getBoolean("wp08.auditProjection")) {
        auditIndex=new RunAuditIndexFixture(http,root,evidence,business.space(),owned);
        auditIndex.start();
        auditIndex.configure(privateSettings,business.space());
        settings.setProperty("gewu.run-start.audit-projection-enabled","true");
      }
      if (workerToken!=null) {
        var workerPackageOrigin=Boolean.getBoolean("wp06.materialFaults") ? privateSettings.getProperty("packages.origin") : packageOrigin;
        worker = new WorkerStartScenario(http,root,evidence,workerPackageOrigin,workerToken,profile,owned);
        worker.configureControl(privateSettings,settings);
      }
      if (Boolean.getBoolean("wp07.delivery")) {
        receiptTarget=new ReceiptTargetFixture(http,root,evidence,owned);
        receiptTarget.configure(privateSettings);
        settings.setProperty("gewu.run-start.delivery-enabled","true");
      }
      if (Boolean.getBoolean("wp08.expireCommitPermit")) {
        assertTrue(worker!=null && receiptTarget!=null && !Boolean.getBoolean("wp05.state")
            && !Boolean.getBoolean("wp08.ingressGap") && !Boolean.getBoolean("wp06.deliveryUnqueryable")
            && System.getProperty("wp04.termination")==null,"expiry fixture requires the T0 external STOP delivery path");
        settings.setProperty("gewu.run-start.sample-commit-permit-millis",
            Integer.toString(Boolean.getBoolean("wp08.auditFaultDuringPermit") ? WorkerStartScenario.AUDIT_FAULT_PERMIT_MILLIS
                : WorkerStartScenario.EXPIRY_SCENARIO_PERMIT_MILLIS));
      }
      if(Boolean.getBoolean("wp08.telemetryPressure")) {
        assertTrue(verifyIngressGapEnabled() && worker!=null && receiptTarget!=null && !Boolean.getBoolean("wp05.state")
            && !Boolean.getBoolean("wp08.commitReceiptLoss"),"telemetry pressure requires the T0 ingress-gap receipt path");
        settings.setProperty("gewu.run-start.sample-attempt-telemetry-enabled","true");
        settings.setProperty("gewu.run-start.sample-attempt-queue-capacity","1");
        settings.setProperty("gewu.run-start.sample-attempt-dispatch-interval-millis","60000");
      }
      if (Boolean.getBoolean("wp08.captureLimit")) {
        assertTrue(Boolean.getBoolean("wp08.multipleEffects"),"捕获额度验收需要一个位置生成多个效果");
        settings.setProperty("gewu.run-start.sample-capture-max-effects","1");
      }
      settings.setProperty("gewu.run-start.enabled","true");
      settings.setProperty("gewu.run-start.runtime-file",save(root.resolve("control-private.properties"),privateSettings).toString());
      if (Boolean.getBoolean("wp06.diagnostics")) settings.setProperty(
          "logging.level.org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver","DEBUG");
      proxy.start();
      restart();
    } catch (Exception | AssertionError failure) {
      proxy.stop(0);
      if (worker!=null) worker.close();
      throw failure;
    }
  }

  static void migrate() throws Exception {
    try (var connection = evidenceConnection()) {
      var runner = new org.apache.ibatis.jdbc.ScriptRunner(connection);
      runner.setLogWriter(null);
      runner.setErrorLogWriter(null);
      runner.setStopOnError(true);
      for (String location : List.of("package-service/src/main/resources/db/migration/V018__package_run_references.sql",
          "package-service/src/main/resources/db/migration/V019__package_recovery_references.sql",
          "package-service/src/main/resources/db/migration/V020__package_run_recovery_origin.sql",
          "control-service/src/main/resources/db/migration/V001__task_run_start.sql",
          "control-service/src/main/resources/db/migration/V002__task_run_scope_history.sql",
          "control-service/src/main/resources/db/migration/V003__task_worker_preparation.sql",
          "control-service/src/main/resources/db/migration/V004__task_initial_unit_authority.sql",
          "control-service/src/main/resources/db/migration/V005__task_sample_source.sql",
          "control-service/src/main/resources/db/migration/V006__task_sample_ingress_inbox.sql",
          "control-service/src/main/resources/db/migration/V007__task_sample_execution.sql",
          "control-service/src/main/resources/db/migration/V008__task_sample_termination.sql",
          "control-service/src/main/resources/db/migration/V009__task_sample_key_state.sql",
          "control-service/src/main/resources/db/migration/V010__task_sample_worker_recovery.sql",
          "control-service/src/main/resources/db/migration/V011__task_sample_pause.sql",
          "control-service/src/main/resources/db/migration/V012__task_sample_stop_checkpoint.sql",
          "control-service/src/main/resources/db/migration/V013__task_sample_resume_claim.sql",
          "control-service/src/main/resources/db/migration/V014__task_sample_delivery.sql",
          "control-service/src/main/resources/db/migration/V015__task_sample_recovery_candidate.sql",
          "control-service/src/main/resources/db/migration/V016__task_run_audit_projection.sql")) {
        if (location.contains("/V007__")) {
          try (var applied=connection.getMetaData().getTables(connection.getCatalog(),null,"task_sample_termination",null)) {
            if (applied.next()) continue;
          }
        }
        if (location.contains("/V008__")) {
          try (var applied=connection.getMetaData().getTables(connection.getCatalog(),null,"task_sample_recovery",null)) {
            if (applied.next()) continue;
          }
        }
        if (location.contains("/V010__")) {
          try (var applied=connection.getMetaData().getTables(connection.getCatalog(),null,"task_sample_pause",null)) {
            if (applied.next()) continue;
          }
        }
        if (location.contains("/V016__")) {
          if (!Boolean.getBoolean("wp08.auditProjection")) continue;
          try (var applied=connection.getMetaData().getColumns(connection.getCatalog(),null,"task_run_start_audit",
              "projection_retry_after")) {
            if (applied.next()) continue;
          }
        }
        try (var migration = Files.newBufferedReader(SourcePolicy.root().resolve(location))) { runner.runScript(migration); }
      }
    }
  }

  void beforeGraphChange(String graph, String fingerprint) throws Exception {
    requestId = UUID.randomUUID().toString();
    String taskId = "sample-task";
    var command = Map.of("requestId",requestId,"taskId",taskId,"graphId",graph,"graphRevision","1","planFingerprint",fingerprint);
    String route = "/internal/workbench/spaces/" + business.space() + "/graphs/" + graph + "/run-preparation";
    var denied = send(workbench + route,business.userToken(),"POST",json.writeValueAsString(
        Map.of("graphRevision","1","planFingerprint",fingerprint)));
    assertEquals(403,denied.statusCode());
    assertEquals(403,send(base(),reader,"POST",json.writeValueAsString(command)).statusCode());
    String token=business.userToken();
    var accepted=acceptOriginalStart(token,json.writeValueAsString(command));
    restart();
    var recovered = readAfterRestart(requestPath(),token);
    assertEquals("ACCEPTED",recovered.path("phase").asText());
    assertEquals(accepted.path("operationId"),recovered.path("operationId"));
    var different = new HashMap<>(command); different.put("requestId",UUID.randomUUID().toString());
    assertEquals(409,send(base(),business.userToken(),"POST",json.writeValueAsString(different)).statusCode());

    var loss = receipt(send(requestPath()+"/prepare",business.userToken(),"POST",""),503);
    assertEquals("START_UPSTREAM_RESULT_UNKNOWN",loss.path("code").asText());
    assertEquals(1,dropped.get());
    var original = receipt(send(requestPath(),business.userToken(),"GET",""),200);
    assertEquals("PREPARING",original.path("phase").asText());
    assertEquals(recovered.path("operationId"),original.path("operationId"));
    assertEquals("PENDING",referenceState(original,false));
    restart();
    var preparedReply=send(requestPath()+"/prepare",business.userToken(),"POST","");
    if (preparedReply.statusCode()==503 && "START_RESULT_UNKNOWN".equals(json.readTree(preparedReply.body()).path("code").asText())) {
      // 准备结果未知时先查原 operation。恢复编排仍通过同一请求，后续保留精确包获取次数断言。
      var observed=receipt(send(requestPath(),business.userToken(),"GET",""),200);
      assertEquals(original.path("operationId"),observed.path("operationId"));
      assertEquals(original.path("runSpecFingerprint"),observed.path("runSpecFingerprint"));
      assertTrue(Set.of("PREPARING","PREPARED").contains(observed.path("phase").asText()));
      preparedReply=send(requestPath()+"/prepare",business.userToken(),"POST","");
    }
    prepared = receipt(preparedReply,200);
    assertEquals("PREPARED",prepared.path("phase").asText());
    assertEquals(original.path("runId"),prepared.path("runId"));
    assertEquals(original.path("runScope"),prepared.path("runScope"));
    assertEquals(original.path("runSpecFingerprint"),prepared.path("runSpecFingerprint"));
    assertEquals(1,acquisitions.get(),"a recovered original receipt must avoid another package acquisition POST");
    assertEquals("ACQUIRED",referenceState(prepared,false));
    if (worker!=null) {
      boolean statistics=Boolean.getBoolean("wp05.state");
      String workerPreparation = requestPath()+"/worker-preparation";
      String authorityPath = requestPath()+"/unit-authority";
      String samplePath = requestPath()+"/sample-input";
      String ingressPath = requestPath()+"/sample-ingress";
      assertEquals("WORKER_OPERATORS_NOT_PREPARED",
          receipt(send(authorityPath,business.userToken(),"POST",""),409).path("code").asText());
      assertEquals(404,send(authorityPath,business.userToken(),"GET","").statusCode());
      assertEquals(403,send(authorityPath,reader,"POST","").statusCode());
      assertEquals("SAMPLE_UNIT_AUTHORITY_REQUIRED",
          receipt(send(samplePath,business.userToken(),"POST",statistics ? statisticsSamples() : sample("sample-a","int64","300")),409)
              .path("code").asText());
      var unknown = receipt(send(workerPreparation,business.userToken(),"POST",""),503);
      assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",unknown.path("code").asText());
      worker.requireResponseDropped();
      restart();
      workerPrepared = receipt(send(workerPreparation,business.userToken(),"POST",""),200);
      worker.verifyPrepared(workerPrepared,prepared);
      var unitUnknown = receipt(send(authorityPath,business.userToken(),"POST",""),503);
      assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",unitUnknown.path("code").asText());
      assertEquals(404,send(authorityPath,business.userToken(),"GET","").statusCode());
      worker.verifyUnitPosts(1);
      initialAuthority = receipt(send(authorityPath,business.userToken(),"POST",""),200);
      var gate = initialAuthority.path("gate");
      assertEquals("PREPARING",gate.path("mode").asText());
      assertEquals(1,gate.path("revision").asInt());
      assertEquals(prepared.path("runId"),gate.path("runId"));
      assertEquals(prepared.path("runScope"),gate.path("runScope"));
      assertEquals(workerPrepared.path("commandId"),gate.path("commandId"));
      assertEquals(workerPrepared.path("sessionId"),gate.path("sessionId"));
      var assignments = initialAuthority.path("assignments");
      assertEquals(statistics ? 2 : 3,assignments.size());
      for (String key : List.of("unitId","permitId","commitBranchId")) {
        var ids = new HashSet<String>();
        assignments.forEach(unit -> {
          String id = unit.path(key).asText();
          assertFalse(id.isBlank());
          assertTrue(ids.add(id));
        });
      }
      assignments.forEach(unit -> {
        assertEquals("ARMED",unit.path("state").asText());
        assertEquals(1,unit.path("ownerEpoch").asInt());
        assertEquals(1,unit.path("assignmentRevision").asInt());
        assertEquals(gate.path("workerId"),unit.path("workerId"));
        assertEquals(gate.path("sessionId"),unit.path("sessionId"));
      });
      if (statistics) {
        var manifest=statisticsSamples();
        stagedInput=receipt(send(samplePath,business.userToken(),"POST",manifest),200);
        if (verifyIngressGapEnabled()) {
          assertEquals(stagedInput,receipt(send(samplePath,business.userToken(),"POST",manifest),200));
          assertEquals("SAMPLE_INPUT_ALREADY_FIXED",receipt(send(samplePath,business.userToken(),"POST",
              manifest.replace("\"10.00\"","\"11.00\"")),409).path("code").asText());
        }
        ingressReady=receipt(send(ingressPath,business.userToken(),"POST",""),200);
        assertEquals(2,ingressReady.path("inboxes").size());
        assertEquals(ingressReady,receipt(send(ingressPath,business.userToken(),"POST",""),200));
        var scoped=receipt(send(authorityPath,business.userToken(),"GET",""),200).path("assignments");
        assertEquals(4,scoped.size());
        var keyed=new ArrayList<JsonNode>();
        scoped.forEach(item -> {
          for (var lane : ingressReady.path("lanes"))
            if (lane.path("targetUnitId").equals(item.path("unitId"))) keyed.add(item);
        });
        assertEquals(2,keyed.size());
        assertNotEquals(keyed.get(0).path("unitId"),keyed.get(1).path("unitId"));
        assertEquals(keyed.get(0).path("replicaId"),keyed.get(1).path("replicaId"));
        return;
      }
      assertEquals(403,send(samplePath,reader,"POST",sample("sample-a","int64","300")).statusCode());
      var wrongPort = sample("sample-a","int64","300").replace("\"sourcePortId\":\"out\"","\"sourcePortId\":\"other\"");
      assertEquals("SAMPLE_SOURCE_NOT_IN_RUN_SPEC",
          receipt(send(samplePath,business.userToken(),"POST",wrongPort),409).path("code").asText());
      var repeated = sample("sample-a","int64","300").replace("\"eventId\":\"c2\"","\"eventId\":\"c1\"");
      assertEquals("INVALID_SAMPLE_INPUT",
          receipt(send(samplePath,business.userToken(),"POST",repeated),400).path("code").asText());
      assertEquals("SAMPLE_EVENT_CONTRACT_MISMATCH",
          receipt(send(samplePath,business.userToken(),"POST",sample("sample-a","text","300")),422).path("code").asText());
      assertEquals(404,send(samplePath,business.userToken(),"GET","").statusCode());
      // 舍弃真实响应体，重启控制进程后仅通过原运行请求定位持久样本。
      var staged = http.send(request(samplePath,business.userToken(),"POST",sample("sample-a","int64","300")),
          HttpResponse.BodyHandlers.discarding());
      assertEquals(200,staged.statusCode());
      assertEquals(403,send(ingressPath,reader,"POST","").statusCode());
      ingressReady = receipt(send(ingressPath,business.userToken(),"POST",""),200);
      assertEquals("READY",ingressReady.path("state").asText());
      assertEquals(0,ingressReady.path("source").path("acceptedPosition").asInt(-1));
      assertEquals(gate.path("decisionId"),ingressReady.path("source").path("gateDecisionId"));
      assertEquals(1,ingressReady.path("lanes").size());
      assertEquals(1,ingressReady.path("inboxes").size());
      assertEquals(ingressReady.path("lanes").get(0).path("targetUnitId"),ingressReady.path("inboxes").get(0).path("unitId"));
      assertEquals("SAMPLE_RUN_GATE_CLOSED",
          receipt(send(ingressPath+"/positions/1",business.userToken(),"POST",""),409).path("code").asText());
      assertEquals(404,send(ingressPath+"/positions/1",business.userToken(),"GET","").statusCode());
      assertEquals("SAMPLE_RUN_GATE_CLOSED",receipt(send(requestPath()+"/sample-execution/positions/1",
          business.userToken(),"POST",""),409).path("code").asText());
      restart();
      assertEquals(initialAuthority,readAfterRestart(authorityPath,business.userToken()));
      assertEquals(initialAuthority,receipt(send(authorityPath,business.userToken(),"POST",""),200));
      worker.verifyUnitPosts(2);
      assertEquals(ingressReady,receipt(send(ingressPath,business.userToken(),"GET",""),200));
      assertEquals(ingressReady,receipt(send(ingressPath,business.userToken(),"POST",""),200));
      stagedInput = receipt(send(samplePath,business.userToken(),"GET",""),200);
      assertEquals("STAGED",stagedInput.path("state").asText());
      assertEquals("sample-a",stagedInput.path("source").path("manifestId").asText());
      assertEquals(prepared.path("runSpecFingerprint"),stagedInput.path("source").path("runSpecFingerprint"));
      assertEquals(prepared.path("runScope"),stagedInput.path("source").path("runScope"));
      assertEquals(verifyIngressGapEnabled() ? 3 : 2,stagedInput.path("positions").size());
      assertEquals("c1",stagedInput.path("positions").get(0).path("eventId").asText());
      assertEquals("c2",stagedInput.path("positions").get(1).path("eventId").asText());
      assertEquals(stagedInput,receipt(send(samplePath,business.userToken(),"POST",sample("sample-a","int64","300")),200));
      assertEquals("SAMPLE_INPUT_ALREADY_FIXED",
          receipt(send(samplePath,business.userToken(),"POST",sample("sample-a","int64","301")),409).path("code").asText());
      assertEquals("SAMPLE_INPUT_ALREADY_FIXED",
          receipt(send(samplePath,business.userToken(),"POST",sample("sample-b","int64","300")),409).path("code").asText());
      verifySampleStorage();
    }
  }

  private JsonNode acceptOriginalStart(String token,String command) throws Exception {
    var submitted=send(base(),token,"POST",command);
    if (submitted.statusCode()!=503 || !"START_RESULT_UNKNOWN".equals(json.readTree(submitted.body()).path("code").asText()))
      return receipt(submitted,202);

    // 接纳结果未知时先查询原请求。只有读到明确不存在才补发同一份命令。
    System.out.println("Start acceptance returned START_RESULT_UNKNOWN; checking the original request");
    var original=send(requestPath(),token,"GET","");
    if (original.statusCode()==503 && "START_RESULT_UNKNOWN".equals(json.readTree(original.body()).path("code").asText()))
      original=send(requestPath(),token,"GET","");
    if (original.statusCode()==404 && "START_REQUEST_NOT_FOUND".equals(json.readTree(original.body()).path("code").asText()))
      return receipt(send(base(),token,"POST",command),202);
    return receipt(original,200);
  }

  void freshPlan(String revision,String fingerprint) {
    freshGraphRevision=revision;
    freshPlanFingerprint=fingerprint;
  }

  @FunctionalInterface
  interface WhileRunning { Map<String,Object> verify() throws Exception; }

  Map<String,Object> verifyCapabilityDenial(String graph,String fingerprint,String requiredCapability) throws Exception {
    requestId=UUID.randomUUID().toString();
    String token=business.userToken();
    var command=Map.of("requestId",requestId,"taskId","capability-denial","graphId",graph,
        "graphRevision","1","planFingerprint",fingerprint);
    var accepted=acceptOriginalStart(token,json.writeValueAsString(command));
    var rejected=receipt(send(requestPath()+"/prepare",token,"POST",""),409);
    assertEquals("SAMPLE_NODE_CAPABILITY_UNSUPPORTED",rejected.path("code").asText());
    assertEquals(accepted,receipt(send(requestPath(),token,"GET",""),200));
    assertEquals(404,send(requestPath()+"/unit-authority",token,"GET","").statusCode());
    assertEquals(404,send(requestPath()+"/sample-input",token,"GET","").statusCode());
    assertEquals(0,acquisitions.get());
    worker.verifyNoPreparation();
    var cancelled=receipt(send(requestPath()+"/cancel",token,"POST",""),200);
    assertEquals("ABORTED",cancelled.path("phase").asText());
    assertEquals(accepted.path("operationId"),cancelled.path("operationId"));
    return Map.of("fixedGraph",graph,"fixedFingerprint",fingerprint,"requiredCapability",requiredCapability,
        "rejected",rejected,"originalOperation",accepted,"cancelledOriginal",cancelled,"workerPrepared",false);
  }

  Map<String,Object> verifyScopedAuditProjection(B1InstallationScenario peer,String graph,String fingerprint,
      String peerGraph,String peerFingerprint) throws Exception {
    // 同一只读连接贯穿本用例，各查询仍读取当时已提交的 MySQL 事实。
    try (var evidenceRead=evidenceConnection()) {
      evidenceRead.setReadOnly(true);
      return verifyScopedAuditProjection(peer,graph,fingerprint,peerGraph,peerFingerprint,evidenceRead);
    }
  }

  private Map<String,Object> verifyScopedAuditProjection(B1InstallationScenario peer,String graph,String fingerprint,
      String peerGraph,String peerFingerprint,java.sql.Connection evidenceRead) throws Exception {
    if (auditIndex.tlsEnabled()) auditIndex.verifyUntrustedClient();
    requestId=UUID.randomUUID().toString();
    String peerPath=origin+"/api/control/spaces/"+peer.space()+"/sample-starts";
    String command=auditStartCommand(requestId,graph,fingerprint);
    String peerCommand=auditStartCommand(requestId,peerGraph,peerFingerprint);
    var original=receipt(send(base(),business.userToken(),"POST",command),202);
    var other=receipt(send(peerPath,peer.userToken(),"POST",peerCommand),202);
    String operation=original.path("operationId").asText(),otherOperation=other.path("operationId").asText();
    assertNotEquals(operation,otherOperation);
    var pending=readStartAudit(evidenceRead,business,operation);
    var foreign=readStartAudit(evidenceRead,peer,otherOperation);
    assertFalse(foreign.confirmed());
    assertFalse(pending.confirmed());
    String event=pending.eventId();
    Map<String,Object> transport=Map.of("scheme","HTTP_LOOPBACK");
    if (auditIndex.tlsEnabled()) {
      var retryDeadline=System.nanoTime()+Duration.ofSeconds(15).toNanos();
      var beforeTrust=pending;
      while (!beforeTrust.retryAfter().isAfter(beforeTrust.createdAt())) {
        assertTrue(System.nanoTime()<retryDeadline,"no scheduler deferral on untrusted TLS");
        Thread.sleep(100);
        beforeTrust=readStartAudit(evidenceRead,business,operation);
      }
      assertFalse(beforeTrust.confirmed());
      assertTrue(auditIndex.attempts().isEmpty());
      assertEquals(0L,auditIndex.count());
      assertEquals(original,readAfterRestart(requestPath(),business.userToken()));
      long preTrustPid=control.pid();
      trustAuditIndex=true;
      restart();
      assertNotEquals(preTrustPid,control.pid());
      transport=Map.of("scheme","HTTPS","acceptedWithoutTrust",false,"deferredWithoutTrust",true,
          "trustChangeRestart",List.of(preTrustPid,control.pid()));
    }

    awaitAuditAttempt("UNAVAILABLE "+event);
    assertFalse(auditIndex.indexed(event));
    assertEquals(original,readAfterRestart(requestPath(),business.userToken()));
    auditIndex.persistWithoutConfirmation();
    awaitAuditAttempt("ACK_LOST "+event);
    assertTrue(auditIndex.indexed(event));
    assertFalse(readStartAudit(evidenceRead,business,operation).confirmed());

    long controlPid=control.pid(),indexPid=auditIndex.pid();
    stop(control);
    auditIndex.stopForRestart();
    auditIndex.confirmDelivery();
    auditIndex.start();
    assertNotEquals(indexPid,auditIndex.pid());
    assertTrue(auditIndex.indexed(event));
    restart();
    assertNotEquals(controlPid,control.pid());
    awaitAuditAttempt("CONFIRMED "+event);
    var confirmationDeadline=System.nanoTime()+Duration.ofSeconds(15).toNanos();
    while (!readStartAudit(evidenceRead,business,operation).confirmed()) {
      assertTrue(System.nanoTime()<confirmationDeadline,"scope audit was not confirmed in MySQL");
      Thread.sleep(100);
    }
    var attempts=auditIndex.attempts();
    assertTrue(attempts.stream().allMatch(attempt -> attempt.endsWith(" "+event)));
    assertEquals(1L,auditIndex.count());
    assertEquals(foreign,readStartAudit(evidenceRead,peer,otherOperation));
    if (auditIndex.tlsEnabled()) {
      var protocols=auditIndex.negotiatedProtocols();
      assertFalse(protocols.isEmpty());
      assertTrue(protocols.stream().allMatch(protocol -> Set.of("TLSv1.2","TLSv1.3").contains(protocol)));
      var observed=new LinkedHashMap<>(transport);
      observed.put("negotiatedProtocols",protocols);
      transport=observed;
    }
    assertEquals(original,receipt(send(base(),business.userToken(),"POST",command),202));
    assertEquals(other,readAfterRestart(peerPath+"/"+requestId,peer.userToken()));
    var closed=receipt(send(requestPath()+"/cancel",business.userToken(),"POST",""),200);
    var peerClosed=receipt(send(peerPath+"/"+requestId+"/cancel",peer.userToken(),"POST",""),200);
    assertEquals("ABORTED",closed.path("phase").asText());
    assertEquals("ABORTED",peerClosed.path("phase").asText());
    return Map.of("primaryEvent",event,"foreignEvent",foreign.eventId(),"attempts",attempts,"indexedEvents",1,
        "foreignProjectionUnchanged",true,"confirmed",true,"originRetained",original,
        "senderRestart",List.of(controlPid,control.pid()),"indexRestart",List.of(indexPid,auditIndex.pid()),
        "transport",transport);
  }

  private String auditStartCommand(String request,String graph,String fingerprint) throws Exception {
    return json.writeValueAsString(Map.of("requestId",request,"taskId","audit-projection","graphId",graph,
        "graphRevision","1","planFingerprint",fingerprint));
  }

  private void awaitAuditAttempt(String expected) throws Exception {
    long deadline=System.nanoTime()+Duration.ofSeconds(15).toNanos();
    while (!auditIndex.attempts().contains(expected)) {
      assertTrue(System.nanoTime()<deadline,"audit target did not observe "+expected);
      Thread.sleep(70);
    }
  }

  private record AuditProjectionFact(String eventId,boolean confirmed,java.time.Instant retryAfter,java.time.Instant createdAt) {}

  private AuditProjectionFact readStartAudit(java.sql.Connection connection,B1InstallationScenario scope,String operation)
      throws Exception {
    try (var query=connection.prepareStatement("""
        SELECT event_id, projection_confirmed_at, projection_retry_after, created_at FROM task_run_start_audit
        WHERE tenant_id=? AND org_id=? AND space_id=? AND operation_id=? AND event_type='START_ACCEPTED'
        """)) {
      query.setString(1,scope.tenant());
      query.setString(2,scope.org());
      query.setString(3,scope.space());
      query.setString(4,operation);
      try (var rows=query.executeQuery()) {
        assertTrue(rows.next());
        var fact=new AuditProjectionFact(rows.getString(1),rows.getTimestamp(2)!=null,rows.getTimestamp(3).toInstant(),
            rows.getTimestamp(4).toInstant());
        assertFalse(rows.next());
        return fact;
      }
    }
  }

  record ResultReaders(String result,String control) {}

  Map<String,Object> verifySpaceIsolation(B1InstallationScenario peer,String graph,String fingerprint,String observer,
      ResultReaders readers) throws Exception {
    String leftToken=business.userToken(),rightToken=peer.userToken();
    String left=requestPath();
    String rightBase=origin+"/api/control/spaces/"+peer.space()+"/sample-starts";
    String right=rightBase+"/"+requestId;
    String command=json.writeValueAsString(Map.of("requestId",requestId,"taskId","sample-task","graphId",graph,
        "graphRevision","1","planFingerprint",fingerprint));
    assertEquals(403,send(rightBase,leftToken,"POST",command).statusCode());
    var accepted=receipt(send(rightBase,rightToken,"POST",command),202);
    var rightPrepared=receipt(send(right+"/prepare",rightToken,"POST",""),200);
    assertEquals("PREPARED",rightPrepared.path("phase").asText());
    assertEquals(accepted.path("operationId"),rightPrepared.path("operationId"));
    for (String id : List.of("operationId","runId","runScope")) assertNotEquals(prepared.path(id),rightPrepared.path(id));

    var rightWorker=receipt(send(right+"/worker-preparation",rightToken,"POST",""),200);
    assertEquals(workerPrepared.path("sessionId"),rightWorker.path("sessionId"));
    assertNotEquals(workerPrepared.path("commandId"),rightWorker.path("commandId"));
    receipt(send(right+"/unit-authority",rightToken,"POST",""),200);
    receipt(send(right+"/sample-input",rightToken,"POST",statisticsSamples(List.of("20.00","9.00","19.00"))),200);
    receipt(send(right+"/sample-ingress",rightToken,"POST",""),200);
    receipt(send(left+"/sample-execution/activate",leftToken,"POST",""),200);
    receipt(send(right+"/sample-execution/activate",rightToken,"POST",""),200);
    assertEquals(403,send(right,leftToken,"GET","").statusCode());
    assertEquals(403,send(left,rightToken,"GET","").statusCode());
    assertEquals(403,send(left+"/sample-execution/positions/1",reader,"POST","").statusCode());
    assertEquals(403,send(right+"/sample-execution/positions/1",leftToken,"POST","").statusCode());

    String firstFrame=left+"/sample-execution/positions/1";
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(firstFrame,leftToken,"POST",""),503).path("code").asText());
    var leftFirst=scopeCapture(left,leftToken,1,"D1","1","10.00");
    var rightFirst=scopeCapture(right,rightToken,1,"D1","1","20.00");
    var leftInbox=receipt(send(left+"/sample-ingress/positions/1",leftToken,"GET",""),200).path("deliveries").get(0);
    var rightInbox=receipt(send(right+"/sample-ingress/positions/1",rightToken,"GET",""),200).path("deliveries").get(0);
    assertEquals(leftInbox.path("eventId"),rightInbox.path("eventId"));
    assertNotEquals(leftInbox.path("targetUnitId"),rightInbox.path("targetUnitId"));
    assertNotEquals(effectId(leftFirst.path("effects").get(0)),effectId(rightFirst.path("effects").get(0)));
    assertEquals(403,send(firstFrame+"/capture",rightToken,"GET","").statusCode());
    var observation=observer==null ? Map.of() : verifyScopedObservation(observer,left,rightBase,rightPrepared,firstFrame);
    var resultAccess=readers==null ? Map.of() : verifyResultAccess(peer,leftFirst,rightPrepared,observer,readers);
    var leftSecond=scopeCapture(left,leftToken,2,"D2","1","7.00");
    var rightSecond=scopeCapture(right,rightToken,2,"D2","1","9.00");
    var leftThird=scopeCapture(left,leftToken,3,"D1","2","15.00");
    var leftStopped=stopScopedSample(left,leftToken,true);
    assertEquals("CLOSED",referenceState(prepared,true));
    assertEquals("ACQUIRED",referenceState(peer.space(),rightPrepared,false));
    var rightAuthority=receipt(send(right+"/unit-authority",rightToken,"GET",""),200);
    assertEquals("RUNNING",rightAuthority.path("gate").path("mode").asText());
    assertEquals(rightWorker.path("sessionId"),rightAuthority.path("gate").path("sessionId"));
    var rightThird=scopeCapture(right,rightToken,3,"D1","2","20.00");
    assertEquals(leftFirst,receipt(send(firstFrame+"/capture",leftToken,"GET",""),200));
    var rightStopped=stopScopedSample(right,rightToken,false);
    assertEquals("CLOSED",referenceState(peer.space(),rightPrepared,true));
    var lifecycle=worker.statisticsLifecycle();
    assertEquals(List.of("OPEN stat","OPEN stat","EVENT stat","EVENT stat","EVENT stat","EVENT stat","EVENT stat",
        "CLOSE stat","EVENT stat","CLOSE stat"),lifecycle);
    var proof=new LinkedHashMap<String,Object>(Map.of(
        "left",Map.of("run",prepared,"captures",List.of(leftFirst,leftSecond,leftThird),"stopped",leftStopped),
        "right",Map.of("run",rightPrepared,"captures",List.of(rightFirst,rightSecond,rightThird),"stopped",rightStopped),
        "workerSession",rightWorker.path("sessionId").asText(),"sharedDevice","D1",
        "units",List.of(leftInbox.path("targetUnitId"),rightInbox.path("targetUnitId")),"lifecycle",lifecycle,
        "crossSpaceDenied",true,"readerRunDenied",true,"rightRolledOnAfterLeftClosed",true,"readOnlyObservation",observation));
    if(readers!=null) proof.put("sampleResultAccess",resultAccess);
    return proof;
  }

  private Map<String,Object> verifyResultAccess(B1InstallationScenario peer,JsonNode ownCapture,JsonNode peerRun,
      String observer,ResultReaders readers) throws Exception {
    var restricted=new Properties();
    try(var input=Files.newBufferedReader(root.resolve("control-private.properties"))) { restricted.load(input); }
    restricted.setProperty("sample.result-fields","payload.count");
    var app=new Properties();
    app.putAll(settings);
    int port=port();
    app.setProperty("server.port",Integer.toString(port));
    app.setProperty("gewu.run-start.worker-enabled","false");
    app.setProperty("gewu.run-start.runtime-file",save(root.resolve("sample-result-private.properties"),restricted).toString());
    var process=start("control-service",root,Files.createDirectory(evidence.resolve("sample-result-service")),app);
    owned.add(process);
    String service="http://127.0.0.1:"+port;
    try {
      awaitHttp(http,service,process);
      String prefix=service+"/api/control/spaces/"+business.space()+"/sample-starts";
      String operation=prepared.required("operationId").asText();
      String peerOperation=peerRun.required("operationId").asText();
      String report=prefix+"/results/"+operation+"/report/2";
      var access=send(report,readers.result(),"GET","");
      assertEquals("no-store",access.headers().firstValue("Cache-Control").orElseThrow());
      var observed=receipt(access,200);
      assertEquals(1,observed.path("effects").size());
      var redacted=observed.required("effects").get(0);
      var full=ownCapture.required("effects").get(0);
      assertFalse(json.readTree(full.required("eventPayload").asText()).at("/value/payload/data/values/max").isMissingNode());
      assertEquals(full.required("effectId"),redacted.required("effectId"));
      assertTrue(redacted.path("eventDigest").isNull());
      var event=json.readTree(redacted.required("eventPayload").asText());
      var values=event.at("/value/payload/data/values");
      assertEquals(Set.of("count"),new HashSet<>(values.propertyNames()));
      assertEquals("1",values.at("/count/data/value").asText());
      assertFalse(event.path("value").has("entityKey"));
      assertEquals(0,event.path("trace").size());
      assertEquals(403,send(report,readers.control(),"GET","").statusCode());
      assertEquals(403,send(report,observer,"GET","").statusCode());
      assertEquals(404,send(prefix+"/results/"+peerOperation+"/report/2",readers.result(),"GET","").statusCode());
      assertEquals(403,send(service+"/api/control/spaces/"+peer.space()+"/sample-starts/results/"+peerOperation
          +"/report/2",readers.result(),"GET","").statusCode());
      assertEquals(403,send(prefix+"/"+requestId+"/sample-execution/stop",readers.result(),"POST","").statusCode());
      String check=json.writeValueAsString(Map.of("sourcePosition","1","outputPosition","1","field","max","expected","10"));
      assertEquals("SAMPLE_RESULT_FIELD_FORBIDDEN",receipt(send(prefix+"/"+requestId+"/sample-execution/report/2/check",
          business.userToken(),"POST",check),403).path("code").asText());
      try(var connection=evidenceConnection(); var query=connection.prepareStatement("""
          SELECT operation_id,event_type,service_actor FROM task_run_start_audit
          WHERE tenant_id=? AND org_id=? AND space_id=? AND actor_id=?
          """)) {
        connection.setReadOnly(true);
        query.setString(1,business.tenant());query.setString(2,business.org());query.setString(3,business.space());
        query.setString(4,"sample-result-user");
        try(var rows=query.executeQuery()) {
          assertTrue(rows.next());
          assertEquals(operation,rows.getString(1));
          assertEquals("SAMPLE_REPORT_READ",rows.getString(2));
          assertEquals("control-runtime",rows.getString(3));
          assertFalse(rows.next());
        }
      }
      return Map.of("authorizedFields",List.of("count"),"rawDigestSuppressed",true,"correctReaderAuditCount",1,
          "controllerAndObserverDenied",true,"comparisonOfForbiddenFieldDenied",true,"crossScopeDenied",true,
          "runtimeChangeDenied",true,"distinctControlProcess",process.pid()!=control.pid());
    } finally { stop(process); }
  }

  private Map<String,Object> verifyScopedObservation(String observer,String ownRequest,String peerBase,JsonNode peerRun,
      String firstFrame) throws Exception {
    String observed=base()+"/observations/";
    String ownOperation=prepared.required("operationId").asText();
    String peerOperation=peerRun.required("operationId").asText();
    var result=send(observed+ownOperation,observer,"GET","");
    assertEquals("no-store",result.headers().firstValue("Cache-Control").orElseThrow());
    var summary=receipt(result,200);
    assertEquals(prepared.required("runId"),summary.required("runId"));
    assertEquals(1,summary.required("capturedEffects").asInt());
    assertEquals(1,summary.required("recoveryConfirmedPosition").asInt());
    assertEquals(receipt(send(ownRequest+"/sample-execution/progress",business.userToken(),"GET",""),200),summary);
    assertFalse(summary.has("effects"));
    assertFalse(summary.has("eventPayload"));
    assertFalse(summary.has("planPayload"));
    assertFalse(summary.has("actorId"));
    assertEquals(receipt(send(observed+UUID.randomUUID(),observer,"GET",""),404),
        receipt(send(observed+peerOperation,observer,"GET",""),404));
    assertEquals(403,send(peerBase+"/observations/"+peerOperation,observer,"GET","").statusCode());
    assertEquals(403,send(observed+ownOperation,reader,"GET","").statusCode());
    assertEquals(403,send(observed+ownOperation,business.userToken(),"GET","").statusCode());
    assertEquals(403,send(firstFrame+"/capture",observer,"GET","").statusCode());
    assertEquals(403,send(ownRequest+"/sample-execution/report/2",observer,"GET","").statusCode());
    assertEquals(403,send(ownRequest+"/prepare",observer,"POST","").statusCode());
    assertEquals(403,send(firstFrame,observer,"POST","").statusCode());
    return Map.of("capturedEffects",summary.required("capturedEffects").asInt(),"scopeMatchesOperatorRead",true,
        "foreignOperationIndistinguishableFromMissing",true,"foreignSpaceDenied",true,"catalogReaderDenied",true,
        "operatorNeedsExplicitViewGrant",true,"payloadAndMutationDenied",true,"cacheControl","no-store");
  }

  private JsonNode scopeCapture(String path,String token,int position,String device,String count,String max) throws Exception {
    String frame=path+"/sample-execution/positions/"+position;
    var committed=receipt(send(frame,token,"POST",""),200);
    assertEquals("COMMITTED",committed.path("state").asText());
    assertEquals("RECOVERY_CONFIRMED",confirm(frame,token,committed,200).path("state").asText());
    var captured=receipt(send(frame+"/capture",token,"POST",""),200);
    assertStatistics(captured,"e"+position,device,count,max);
    return captured;
  }

  private JsonNode stopScopedSample(String path,String token,boolean responseLost) throws Exception {
    String execution=path+"/sample-execution";
    var stopping=receipt(send(execution+"/stop",token,"POST",""),202);
    assertEquals(3,stopping.path("decision").path("cutoff").asInt());
    String advance=execution+"/termination/advance";
    if (responseLost)
      assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(advance,token,"POST",""),503).path("code").asText());
    var stopped=receipt(send(advance,token,"POST",""),200);
    assertEquals("STOPPED",stopped.path("phase").asText());
    assertTrue(stopped.path("workerClosed").asBoolean());
    assertEquals(0,stopped.path("pendingPackageReferences").asInt(-1));
    return stopped;
  }

  Map<String,Object> afterGraphChange(WhileRunning whileRunning) throws Exception {
    assertNotNull(prepared);
    assertEquals(prepared,receipt(send(requestPath()+"/prepare",business.userToken(),"POST",""),200));
    if (Boolean.getBoolean("wp05.state")) return runStatistics();
    if (verifyIngressGapEnabled()) return runSingleLaneIngressGap();
    if (receiptTarget!=null) return runExternalDelivery();
    String terminalReason=System.getProperty("wp04.termination");
    if (worker!=null && terminalReason!=null) return runTermination(terminalReason);
    JsonNode revoked = null;
    Map<String,Object> execution = Map.of();
    if (worker!=null) {
      assertEquals(stagedInput,receipt(send(requestPath()+"/sample-input",business.userToken(),"GET",""),200));
      execution=runExecution(whileRunning);
      var unknown = receipt(send(requestPath()+"/cancel",business.userToken(),"POST",""),503);
      assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",unknown.path("code").asText());
      var awaitingClose=receipt(send(requestPath(),business.userToken(),"GET",""),200);
      assertEquals("ABORTING",awaitingClose.path("phase").asText());
      assertEquals("ACQUIRED",referenceState(awaitingClose,false));
      String authorityPath = requestPath()+"/unit-authority";
      revoked = receipt(send(authorityPath,business.userToken(),"GET",""),200);
      assertEquals("CLOSED",revoked.path("gate").path("mode").asText());
      assertEquals(3,revoked.path("gate").path("revision").asInt());
      assertEquals(initialAuthority.path("gate").path("decisionId"),revoked.path("gate").path("decisionId"));
      assertEquals(initialAuthority.path("assignments").size(),revoked.path("assignments").size());
      for (int index = 0; index < revoked.path("assignments").size(); index++) {
        var current = revoked.path("assignments").get(index);
        var former = initialAuthority.path("assignments").get(index);
        assertEquals("REVOKED",current.path("state").asText());
        assertEquals(2,current.path("assignmentRevision").asInt());
        for (String key : List.of("unitId","permitId","commitBranchId","ownerEpoch"))
          assertEquals(former.path(key),current.path(key));
      }
      assertEquals(409,send(authorityPath,business.userToken(),"POST","").statusCode());
    }
    var cancelled = receipt(send(requestPath()+"/cancel",business.userToken(),"POST",""),200);
    assertEquals("ABORTED",cancelled.path("phase").asText());
    assertEquals("CLOSED",referenceState(cancelled,true));
    assertEquals(cancelled,receipt(send(requestPath()+"/cancel",business.userToken(),"POST",""),200));
    var facts = new LinkedHashMap<String,Object>(Map.of("originalStartRecovered",true,
        "packageResponseDroppedAfterCommit",true,"packageAcquisitions",acquisitions.get(),
        "fixedRunSurvivedGraphEdit",true,"cancelledWithReleasedPackage",true,"prepared",prepared,"aborted",cancelled));
    if (worker!=null) {
      assertEquals(409,send(requestPath()+"/worker-preparation",business.userToken(),"POST","").statusCode());
      facts.put("worker",worker.verifyClosed(workerPrepared));
      assertEquals(revoked,receipt(send(requestPath()+"/unit-authority",business.userToken(),"GET",""),200));
      verifyAuthorityAudit();
      worker.verifyUnitPosts(3);
      facts.put("unitAuthority",Map.of("armed",initialAuthority,"revoked",revoked,"closedBeforePackageRelease",true,
          "workerReadyResponseLostBeforeCommit",true,"workerUnitPostsIncludingActivation",3));
      String samplePath = requestPath()+"/sample-input";
      assertEquals(stagedInput,receipt(send(samplePath,business.userToken(),"GET",""),200));
      assertEquals(409,send(samplePath,business.userToken(),"POST",sample("sample-b","int64","300")).statusCode());
      facts.put("stagedSample",Map.of("receipt",stagedInput,"readAfterCancel",true,"responseBodyDiscardedBeforeRestart",true));
      String ingressPath = requestPath()+"/sample-ingress";
      var finalIngress=receipt(send(ingressPath,business.userToken(),"GET",""),200);
      assertEquals(2,finalIngress.path("source").path("acceptedPosition").asInt());
      assertEquals("SAMPLE_RUN_GATE_CLOSED",
          receipt(send(ingressPath+"/positions/1",business.userToken(),"POST",""),409).path("code").asText());
      assertEquals("DURABLE_ACCEPTED",receipt(send(ingressPath+"/positions/1",business.userToken(),"GET",""),200).path("state").asText());
      assertEquals("SAMPLE_RUN_GATE_CLOSED",receipt(send(requestPath()+"/sample-execution/positions/1/confirm",
          business.userToken(),"POST",""),409).path("code").asText());
      facts.put("sampleIngress",Map.of("ready",ingressReady,"gateBlockedBeforeAndAfterCancel",true,"acceptedDuringPreparation",0));
      assertEquals(execution.get("capture"),receipt(send(requestPath()+"/sample-execution/positions/1/capture",
          business.userToken(),"GET",""),200));
      facts.put("sampleExecution",execution);
    }
    return facts;
  }

  static String sampleSinkProfile() {
    return Boolean.getBoolean("wp07.delivery") ? "sample-receipt-out" : "sample-out";
  }

  Map<String,Object> verifyReplacementExecution(String graph,String fingerprint) throws Exception {
    String token=business.userToken();
    String replacementRequest=UUID.randomUUID().toString();
    String path=base()+"/"+replacementRequest;
    var command=json.writeValueAsString(Map.of("requestId",replacementRequest,"taskId","replacement-sample-task",
        "graphId",graph,"graphRevision","1","planFingerprint",fingerprint));
    var accepted=receipt(send(base(),token,"POST",command),202);
    var ready=receipt(send(path+"/prepare",token,"POST",""),200);
    assertEquals("PREPARED",ready.required("phase").asText());
    assertEquals(accepted.required("operationId"),ready.required("operationId"));
    assertNotEquals(prepared.required("runScope"),ready.required("runScope"));
    var replacementWorker=receipt(send(path+"/worker-preparation",token,"POST",""),200);
    assertEquals(workerPrepared.required("sessionId"),replacementWorker.required("sessionId"));
    assertNotEquals(workerPrepared.required("commandId"),replacementWorker.required("commandId"));
    receipt(send(path+"/unit-authority",token,"POST",""),200);
    String sample=json.writeValueAsString(Map.of("manifestId","replacement-sample","sourceNodeId","source","sourcePortId","out",
        "records",List.of(sampleEvent("c1","int64","300"))));
    receipt(send(path+"/sample-input",token,"POST",sample),200);
    receipt(send(path+"/sample-ingress",token,"POST",""),200);
    String execution=path+"/sample-execution";
    receipt(send(execution+"/activate",token,"POST",""),200);
    assertEquals("DURABLE_ACCEPTED",receipt(send(path+"/sample-ingress/positions/1",token,"POST",""),200).required("state").asText());
    String frame=execution+"/positions/1";
    var committed=receipt(send(frame,token,"POST",""),200);
    assertEquals("RECOVERY_CONFIRMED",confirm(frame,token,committed,200).required("state").asText());
    var result=receipt(send(frame+"/capture",token,"POST",""),200);
    // 只替换转换链中的 clean-a。它加 10，旧 clean-b 加 1，输出 311 才能证明按新摘要实例化。
    assertCaptured(result,"311","26.85");
    receipt(send(execution+"/end",token,"POST",""),202);
    var closed=receipt(send(execution+"/termination/advance",token,"POST",""),200);
    assertEquals("COMPLETED",closed.required("phase").asText());
    assertTrue(closed.required("workerClosed").asBoolean());
    assertEquals(0,closed.required("pendingPackageReferences").asInt(-1));
    return Map.of("graph",graph,"planFingerprint",fingerprint,"run",ready,"sameWorkerSession",true,"capture",result,"completion",closed);
  }

  private Map<String,Object> runExternalDelivery() throws Exception {
    String token=business.userToken();
    String base=requestPath()+"/sample-execution";
    String deliveries=requestPath()+"/sample-delivery";
    String frames=base+"/positions/";
    String termination=base+"/termination";
    var empty=receipt(send(deliveries,token,"GET",""),200);
    assertEquals(0,empty.path("pendingDeliveries").asInt());
    assertEquals("RUNNING",receipt(send(base+"/activate",token,"POST",""),200).path("gate").path("mode").asText());
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(frames+"1",token,"POST",""),503).path("code").asText());
    Map<String,Object> permitProof=Map.of();
    if (Boolean.getBoolean("wp08.expireCommitPermit")) {
      var auditFailure=Boolean.getBoolean("wp08.auditFaultDuringPermit")
          ? failStopDuringPendingCommit(frames+"1",termination,token) : null;
      var expired=receipt(auditFailure==null ? send(frames+"1",token,"POST","") : auditFailure.response(),409);
      assertEquals("SAMPLE_COMMIT_PERMIT_EXPIRED",expired.path("code").asText());
      var before=receipt(send(frames+"1",token,"GET",""),200);
      assertEquals("ISSUED",before.path("state").asText());
      assertEquals(404,send(frames+"1/capture",token,"GET","").statusCode());
      assertEquals(0,receipt(send(deliveries,token,"GET",""),200).path("pendingDeliveries").asInt());
      assertEquals(0,receiptTarget.appliedEffects());
      var reissued=receipt(send(frames+"1",token,"POST",""),200);
      assertEquals("COMMITTED",reissued.path("state").asText());
      assertEquals(before.path("workDigest"),reissued.path("workDigest"));
      var details=new LinkedHashMap<String,Object>(Map.of("expired",expired,"before",before,"reissued",reissued));
      if (auditFailure!=null) {
        assertEquals(before.path("workDigest").asText(),auditFailure.proof().get("workDigest"));
        details.put("concurrentStopAuditFailure",auditFailure.proof());
        Files.writeString(evidence.resolve("stop-audit-permit-facts.json"),
            json.writerWithDefaultPrettyPrinter().writeValueAsString(details));
      }
      permitProof=details;
    } else {
      assertEquals("COMMITTED",receipt(send(frames+"1",token,"POST",""),200).path("state").asText());
    }
    assertEquals("SAMPLE_FRAME_RECOVERY_REQUIRED",receipt(send(frames+"1/capture",token,"POST",""),409).path("code").asText());
    assertEquals(0,receipt(send(deliveries,token,"GET",""),200).path("pendingDeliveries").asInt());
    assertEquals(0,receiptTarget.appliedEffects());
    if (Boolean.getBoolean("wp08.sampleObservation")) {
      var progress=sampleObservation(base,token);
      assertEquals(1,progress.path("settledPositions").intValue());
      assertTrue(progress.path("recoveryConfirmedPosition").isNull());
      assertEquals(0,progress.path("capturedEffects").intValue());
    }
    receipt(send(frames+"1/confirm",token,"POST",""),200);
    var first=receipt(send(frames+"1/capture",token,"POST",""),200);
    assertCaptured(first,"302","26.85");
    assertEquals("COMMITTED",receipt(send(frames+"2",token,"POST",""),200).path("state").asText());
    receipt(send(frames+"2/confirm",token,"POST",""),200);
    var second=receipt(send(frames+"2/capture",token,"POST",""),200);
    assertCaptured(second,"9007199254740995","27.85");
    var e1=first.path("effects").get(0);
    var e2=second.path("effects").get(0);
    String id1=e1.path("effectId").asText(),id2=e2.path("effectId").asText();
    String one=deliveries+"/"+id1,two=deliveries+"/"+id2;
    var ready=receipt(send(deliveries,token,"GET",""),200);
    assertEquals(2,ready.path("pendingDeliveries").asInt());
    assertEquals(id1,ready.path("firstPendingEffectId").asText());
    assertEquals(403,send(one+"/advance",reader,"POST","").statusCode());
    assertEquals("SAMPLE_DELIVERY_ORDER_BLOCKED",receipt(send(two+"/advance",token,"POST",""),409).path("code").asText());
    assertEquals("SAMPLE_DELIVERY_GATE_CLOSED",receipt(send(one+"/reconcile",token,"POST",""),409).path("code").asText());
    assertEquals(0,receiptTarget.appliedEffects());

    var unknown=receipt(send(one+"/advance",token,"POST",""),202);
    assertEquals("UNKNOWN",unknown.path("state").asText());
    assertEquals(1,unknown.path("attemptCount").asInt());
    assertEquals(e1.path("eventPayload").asText(),receiptTarget.applied(id1));
    if (Boolean.getBoolean("wp08.sampleObservation")) {
      var progress=sampleObservation(base,token);
      assertEquals(2,progress.path("settledPositions").intValue());
      assertEquals(2,progress.path("recoveryConfirmedPosition").intValue());
      assertEquals(2,progress.path("capturedEffects").intValue());
      assertEquals(1,progress.path("pendingDeliveries").intValue());
      assertEquals(1,progress.path("unknownDeliveries").intValue());
      assertEquals(0,progress.path("acknowledgedDeliveries").intValue());
    }
    assertEquals(List.of(id1+" "+unknown.path("attemptId").asText()),receiptTarget.puts());
    if (Boolean.getBoolean("wp06.deliveryUnqueryable")) return stopWithUnqueryableDelivery(token,base,one,two,unknown);
    long oldTarget=receiptTarget.pid();
    receiptTarget.stopForFailure();
    assertEquals(unknown,receipt(send(one+"/advance",token,"POST",""),202));

    if ("END".equals(System.getProperty("wp04.termination")))
      return finishExternalEnd(token,base,e1,e2,unknown,oldTarget);

    var decision=receipt(send(base+"/stop",token,"POST",""),202);
    if (Boolean.getBoolean("wp08.auditFaultDuringPermit")) assertEquals(1,authoritativeStopAuditCount());
    assertTrue(decision.path("deliveryPending").asBoolean());
    assertEquals(2,decision.path("pendingDeliveries").asInt());
    assertEquals("SAMPLE_DELIVERY_GATE_CLOSED",receipt(send(two+"/advance",token,"POST",""),409).path("code").asText());
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(termination+"/advance",token,"POST",""),503).path("code").asText());
    restart();
    var stopped=receipt(send(termination+"/advance",token,"POST",""),200);
    assertEquals("STOPPED",stopped.path("phase").asText());
    assertEquals(decision.path("decision"),stopped.path("decision"));
    assertTrue(stopped.path("workerClosed").asBoolean());
    assertEquals(0,stopped.path("pendingPackageReferences").asInt());
    assertTrue(stopped.path("deliveryPending").asBoolean());
    assertEquals(2,stopped.path("pendingDeliveries").asInt());
    assertEquals("SAMPLE_DELIVERY_GATE_CLOSED",receipt(send(one+"/advance",token,"POST",""),409).path("code").asText());
    assertEquals(unknown,receipt(send(one+"/reconcile",token,"POST",""),202));
    var discarded=receipt(send(requestPath()+"/sample-checkpoint/discard",token,"POST",""),200);
    assertEquals("DISCARDED",discarded.path("phase").asText());
    assertEquals(2,receipt(send(deliveries,token,"GET",""),200).path("pendingDeliveries").asInt());

    receiptTarget.start();
    assertNotEquals(oldTarget,receiptTarget.pid());
    var ack=receipt(send(one+"/reconcile",token,"POST",""),200);
    assertEquals("ACKNOWLEDGED",ack.path("state").asText());
    assertEquals(unknown.path("attemptId"),ack.path("attemptId"));
    assertEquals(1,ack.path("attemptCount").asInt());
    assertFalse(ack.path("receiptId").asText().isBlank());
    assertEquals(ack,receipt(send(one+"/reconcile",token,"POST",""),200));
    assertEquals(1,receiptTarget.puts().size());
    var secondAck=receipt(send(two+"/reconcile",token,"POST",""),200);
    assertEquals("ACKNOWLEDGED",secondAck.path("state").asText());
    assertEquals(e2.path("eventPayload").asText(),receiptTarget.applied(id2));
    assertEquals(2,receiptTarget.appliedEffects());
    assertEquals(List.of(id1+" "+unknown.path("attemptId").asText(),id2+" "+secondAck.path("attemptId").asText()),
        receiptTarget.puts());
    restart();
    assertEquals(ack,readAfterRestart(one,token));
    assertEquals(secondAck,readAfterRestart(two,token));
    assertEquals(0,readAfterRestart(deliveries,token).path("pendingDeliveries").asInt());
    if (Boolean.getBoolean("wp08.sampleObservation")) {
      var progress=sampleObservation(base,token);
      assertEquals("STOPPED",progress.path("phase").asText());
      assertEquals(2,progress.path("acknowledgedDeliveries").intValue());
      assertEquals(0,progress.path("unknownDeliveries").intValue());
    }
    var cleared=receipt(send(termination,token,"GET",""),200);
    assertEquals(stopped.path("decision"),cleared.path("decision"));
    assertFalse(cleared.path("deliveryPending").asBoolean());
    assertEquals(discarded,receipt(send(requestPath()+"/sample-checkpoint/discard",token,"POST",""),200));
    return Map.of("unknown",unknown,"stopped",stopped,"firstReceipt",ack,"secondReceipt",secondAck,"afterDelivery",cleared,
        "targetProcessReplaced",true,"targetEffects",receiptTarget.appliedEffects(),"targetPutRequests",receiptTarget.puts().size(),
        "checkpointDiscardedWhileDeliveryPending",true,"commitPermit",permitProof);
  }

  private record ExpiredCommit(HttpResponse<String> response,Map<String,Object> proof) {}

  private ExpiredCommit failStopDuringPendingCommit(String frame,String termination,String token) throws Exception {
    var fixture=Files.createDirectory(root.resolve("stop-audit-fault"));
    var context=new Properties();
    context.setProperty("connections",System.getProperty("t02.connections"));
    context.setProperty("tenant",business.tenant());
    context.setProperty("org",business.org());
    context.setProperty("space",business.space());
    context.setProperty("actor",business.actor());
    context.setProperty("service","control-runtime");
    context.setProperty("operation",prepared.path("operationId").asText());
    context.setProperty("request",requestId);
    save(fixture.resolve("context.properties"),context);
    var module=SourcePolicy.root().resolve("control-service/target");
    var artifact=module.resolve("control-service-0.1.0-SNAPSHOT.jar");
    var fixtureClass=module.resolve("test-classes/io/gewu/platform/control/RunStopAuditFaultProcess.class");
    assertTrue(Files.isRegularFile(fixtureClass),"compile the control-service test fixture");
    // Boot 加载器使用现有候选制品的存储实现，只从测试目录加载注入进程入口。
    var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin/java.exe").toString(),
        "-Dloader.main=io.gewu.platform.control.RunStopAuditFaultProcess",
        "-Dloader.path="+module.resolve("test-classes"),"-cp",artifact.toString(),
        "org.springframework.boot.loader.launch.PropertiesLauncher",fixture.toString())
        .redirectErrorStream(true).redirectOutput(evidence.resolve("stop-audit-fault-process.log").toFile()).start();
    owned.add(process);
    var ready=fixture.resolve("ready");
    long readyDeadline=System.nanoTime()+Duration.ofSeconds(30).toNanos();
    while (!Files.exists(ready)) {
      assertTrue(process.isAlive() && System.nanoTime()<readyDeadline,"STOP audit fault process not ready");
      Thread.sleep(25);
    }
    long started=System.nanoTime();
    var pending=http.sendAsync(request(frame,token,"POST",""),HttpResponse.BodyHandlers.ofString());
    Map<String,Object> proof;
    try {
      worker.awaitHeldAuditPermitReply();
      long held=System.nanoTime();
      Files.createFile(fixture.resolve("execute"));
      assertTrue(process.waitFor(12,java.util.concurrent.TimeUnit.SECONDS),"STOP audit transaction did not finish");
      assertEquals(0,process.exitValue(),"STOP audit fault did not produce a rollback witness");
      long rollbackMillis=Duration.ofNanos(System.nanoTime()-started).toMillis();
      assertTrue(rollbackMillis < WorkerStartScenario.AUDIT_FAULT_PERMIT_MILLIS,
          "STOP audit rollback must happen within the original permit interval");
      var results=new Properties();
      try (var input=Files.newBufferedReader(fixture.resolve("proof.properties"))) { results.load(input); }
      assertEquals("START_ATOMIC_WRITE_FAILED",results.getProperty("failure"));
      assertEquals("1",results.getProperty("stopAuditAttempts"));
      assertEquals("SAMPLE_TERMINATION_NOT_FOUND",receipt(send(termination,token,"GET",""),404).path("code").asText());
      var after=receipt(send(requestPath()+"/unit-authority",token,"GET",""),200).path("gate");
      assertEquals("RUNNING",after.path("mode").asText());
      assertEquals(results.getProperty("gateRevision"),after.path("revision").asText());
      assertEquals(0,authoritativeStopAuditCount());
      assertFalse(pending.isDone(),"actual Worker response must still be held");
      // 签发发生在 Worker 响应被扣留之前。以扣留时刻作为等待起点，保证交回时旧许可已到期。
      long release=held+Duration.ofMillis(WorkerStartScenario.AUDIT_FAULT_PERMIT_MILLIS+500L).toNanos();
      while (System.nanoTime()<release) Thread.sleep(50);
      proof=Map.of("workDigest",results.getProperty("workDigest"),"gateRevision",results.getProperty("gateRevision"),
          "stopFailure",results.getProperty("failure"),"stopAuditAttempts",1,"committedStopAuditsBeforeRetry",0,
          "rollbackElapsedMillis",rollbackMillis,"permitMillis",WorkerStartScenario.AUDIT_FAULT_PERMIT_MILLIS,
          "processId",process.pid(),"httpStopDecisionPresent",false);
    } finally {
      worker.releaseHeldAuditPermitReply();
    }
    return new ExpiredCommit(pending.get(35,java.util.concurrent.TimeUnit.SECONDS),proof);
  }

  private int authoritativeStopAuditCount() throws Exception {
    try (var connection=evidenceConnection(); var query=connection.prepareStatement("""
        SELECT COUNT(*) FROM task_run_start_audit
        WHERE tenant_id=? AND org_id=? AND space_id=? AND operation_id=? AND event_type='SAMPLE_STOP_REQUESTED'
        """)) {
      query.setString(1,business.tenant());
      query.setString(2,business.org());
      query.setString(3,business.space());
      query.setString(4,prepared.path("operationId").asText());
      try (var rows=query.executeQuery()) {
        assertTrue(rows.next());
        return rows.getInt(1);
      }
    }
  }

  private JsonNode sampleObservation(String executionPath,String token) throws Exception {
    var progress=receipt(send(executionPath+"/progress",token,"GET",""),200);
    assertEquals("NOT_COLLECTED",progress.path("attemptTelemetry").asText());
    return progress;
  }

  private Map<String,Object> finishExternalEnd(String token,String execution,JsonNode first,JsonNode second,
      JsonNode unknown,long oldTarget) throws Exception {
    String termination=execution+"/termination";
    String deliveries=requestPath()+"/sample-delivery/";
    String one=deliveries+effectId(first),two=deliveries+effectId(second);
    var end=receipt(send(execution+"/end",token,"POST",""),202);
    assertEquals("END",end.path("decision").path("reason").asText());
    assertEquals(2,end.path("decision").path("cutoff").asInt());
    assertEquals(3,end.path("decision").path("edgeSequence").asInt());
    assertEquals(3,end.path("decision").path("unitSequence").asInt());
    assertWaitingForDelivery(end,2);
    assertEquals(end,receipt(send(termination+"/advance",token,"POST",""),202));
    assertEquals("INCONCLUSIVE",receipt(send(execution+"/report/2",token,"GET",""),200).path("evidence").asText());
    restart();
    assertEquals(end,receipt(send(termination,token,"GET",""),200));
    assertEquals(unknown,receipt(send(one+"/advance",token,"POST",""),202));
    assertEquals("ACQUIRED",referenceState(prepared,false));

    receiptTarget.start();
    assertNotEquals(oldTarget,receiptTarget.pid());
    var firstAck=acknowledgeDelivery(requestPath(),token,first);
    assertEquals(unknown.path("attemptId"),firstAck.path("attemptId"));
    assertEquals(1,receiptTarget.puts().size());
    var remaining=receipt(send(termination+"/advance",token,"POST",""),202);
    assertEquals(end.path("decision"),remaining.path("decision"));
    assertWaitingForDelivery(remaining,1);
    assertEquals("INCONCLUSIVE",receipt(send(execution+"/report/2",token,"GET",""),200).path("evidence").asText());
    var secondAck=acknowledgeDelivery(requestPath(),token,second);
    assertEquals(List.of(effectId(first)+" "+firstAck.path("attemptId").asText(),effectId(second)+" "+secondAck.path("attemptId").asText()),receiptTarget.puts());
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(termination+"/advance",token,"POST",""),503).path("code").asText());
    restart();
    assertEquals(firstAck,receipt(send(one,token,"GET",""),200));
    assertEquals(secondAck,receipt(send(two,token,"GET",""),200));
    var completed=receipt(send(termination+"/advance",token,"POST",""),200);
    assertEquals("COMPLETED",completed.path("phase").asText());
    assertEquals(end.path("decision"),completed.path("decision"));
    assertTrue(completed.path("workerClosed").asBoolean());
    assertFalse(completed.path("deliveryPending").asBoolean());
    assertEquals(0,completed.path("pendingPackageReferences").asInt());
    assertEquals("CLOSED",referenceState(prepared,true));
    var report=receipt(send(execution+"/report/2",token,"GET",""),200);
    assertEquals("COMPLETE",report.path("evidence").asText());
    assertEquals(2,report.path("totalEffects").asInt());
    return Map.of("waiting",end,"remainingAfterOneAck",remaining,"unknown",unknown,"firstReceipt",firstAck,
        "secondReceipt",secondAck,"completed",completed,"report",report,"targetPutRequests",receiptTarget.puts().size(),
        "targetEffects",receiptTarget.appliedEffects());
  }

  private void assertWaitingForDelivery(JsonNode progress,int pending) {
    assertEquals("DRAINING",progress.path("gateMode").asText());
    assertEquals(2,progress.path("capturedPositions").asInt());
    assertEquals(pending,progress.path("pendingDeliveries").asInt());
    assertTrue(progress.path("deliveryPending").asBoolean());
    assertFalse(progress.path("workerClosed").asBoolean());
    assertEquals(1,progress.path("pendingPackageReferences").asInt());
  }

  private Map<String,Object> stopWithUnqueryableDelivery(String token,String execution,String first,String second,JsonNode unknown)
      throws Exception {
    String id=effectId(unknown);
    String termination=execution+"/termination";
    for (int retry=0;retry<2;retry++) assertEquals(unknown,receipt(send(first+"/advance",token,"POST",""),202));
    assertEquals(List.of(id,id),receiptTarget.rejectedQueries());
    assertEquals("SAMPLE_DELIVERY_ORDER_BLOCKED",receipt(send(second+"/advance",token,"POST",""),409).path("code").asText());
    var stopping=receipt(send(execution+"/stop",token,"POST",""),202);
    assertEquals(2,stopping.path("pendingDeliveries").asInt());
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(termination+"/advance",token,"POST",""),503).path("code").asText());
    restart();
    var stopped=receipt(send(termination+"/advance",token,"POST",""),200);
    assertEquals("STOPPED",stopped.path("phase").asText());
    assertEquals(stopping.path("decision"),stopped.path("decision"));
    assertTrue(stopped.path("workerClosed").asBoolean());
    assertTrue(stopped.path("deliveryPending").asBoolean());
    assertEquals(0,stopped.path("pendingPackageReferences").asInt());
    assertEquals("CLOSED",referenceState(prepared,true));
    assertEquals(2,stopped.path("pendingDeliveries").asInt());
    assertEquals("DISCARDED",receipt(send(requestPath()+"/sample-checkpoint/discard",token,"POST",""),200).path("phase").asText());
    for (int retry=0;retry<2;retry++) assertEquals(unknown,receipt(send(first+"/reconcile",token,"POST",""),202));
    assertEquals("SAMPLE_DELIVERY_ORDER_BLOCKED",receipt(send(second+"/reconcile",token,"POST",""),409).path("code").asText());
    assertEquals(unknown,receipt(send(first,token,"GET",""),200));
    assertEquals(stopped,receipt(send(termination,token,"GET",""),200));
    assertEquals("INCONCLUSIVE",receipt(send(execution+"/report/2",token,"GET",""),200).path("evidence").asText());
    assertEquals(List.of(id,id,id,id),receiptTarget.rejectedQueries());
    assertEquals(List.of(id+" "+unknown.path("attemptId").asText()),receiptTarget.puts());
    assertEquals(1,receiptTarget.appliedEffects());
    return Map.of("unknown",unknown,"stopped",stopped,"targetSupportsLookup",false,"targetDeduplicates",false,
        "rejectedQueries",receiptTarget.rejectedQueries().size(),"targetEffects",receiptTarget.appliedEffects(),
        "targetPutRequests",receiptTarget.puts().size(),"checkpointDiscardedWhileDeliveryPending",true);
  }

  private JsonNode acknowledgeDelivery(String run,String token,JsonNode effect) throws Exception {
    var ack=receipt(send(run+"/sample-delivery/"+effectId(effect)+"/advance",token,"POST",""),200);
    assertEquals("ACKNOWLEDGED",ack.path("state").asText());
    assertEquals(effectId(effect),ack.path("effectId").asText());
    assertEquals(1,ack.path("attemptCount").asInt());
    assertEquals(effect.path("eventPayload").asText(),receiptTarget.applied(effectId(effect)));
    return ack;
  }

  private static String effectId(JsonNode effect) { return effect.path("effectId").asText(); }

  private static boolean verifyIngressGapEnabled() {
    return Boolean.getBoolean("wp08.ingressGap");
  }

  private List<JsonNode> admitAcrossGap(String token) throws Exception {
    String registry=requestPath()+"/sample-ingress";
    String position=registry+"/positions/";
    // 接管已提交后丢弃响应体。重启后的 read-back 与原位置重传须共享同一组入箱责任。
    assertEquals(200,http.send(request(position+"1",token,"POST",""),HttpResponse.BodyHandlers.discarding()).statusCode());
    var first=receipt(send(position+"1",token,"GET",""),200);
    var before=receipt(send(registry,token,"GET",""),200);
    assertEquals("DURABLE_ACCEPTED",first.path("state").asText());
    assertEquals(1,before.path("source").path("acceptedPosition").asInt());
    assertEquals("SAMPLE_INGRESS_GAP",receipt(send(position+"3",token,"POST",""),409).path("code").asText());
    assertEquals(before,receipt(send(registry,token,"GET",""),200));
    assertEquals(404,send(position+"2",token,"GET","").statusCode());
    assertEquals(404,send(position+"3",token,"GET","").statusCode());
    restart();
    assertEquals(before,receipt(send(registry,token,"GET",""),200));
    assertEquals(first,receipt(send(position+"1",token,"GET",""),200));
    assertEquals(first,receipt(send(position+"1",token,"POST",""),200));
    assertEquals("SAMPLE_INGRESS_GAP",receipt(send(position+"3",token,"POST",""),409).path("code").asText());
    var second=receipt(send(position+"2",token,"POST",""),200);
    var third=receipt(send(position+"3",token,"POST",""),200);
    assertEquals("DURABLE_ACCEPTED",second.path("state").asText());
    assertEquals("DURABLE_ACCEPTED",third.path("state").asText());
    assertEquals(third,receipt(send(position+"3",token,"POST",""),200));
    assertEquals(3,receipt(send(registry,token,"GET",""),200).path("source").path("acceptedPosition").asInt());
    return List.of(first,second,third);
  }

  private Map<String,Object> runSingleLaneIngressGap() throws Exception {
    assertNotNull(receiptTarget,"the gap profile requires an independent receipt target");
    String token=business.userToken();
    String execution=requestPath()+"/sample-execution";
    String deliveries=requestPath()+"/sample-delivery";
    String termination=execution+"/termination";
    assertEquals("RUNNING",receipt(send(execution+"/activate",token,"POST",""),200).path("gate").path("mode").asText());
    var inputs=admitAcrossGap(token);
    JsonNode pressure=null;
    JsonNode splitWhileUnknown=null;
    Map<String,Object> captureLimitProof=Map.of();
    int effectsPerInput=Boolean.getBoolean("wp08.multipleEffects") ? 2 : 1;
    int expectedEffects=inputs.size()*effectsPerInput;
    var distinctEffects=new HashSet<String>();
    var distinctEvents=new HashSet<String>();
    var first=inputs.get(0).path("deliveries").get(0);
    var counts=List.of("302","9007199254740995","304");
    var temperatures=List.of("26.85","27.85","28.85");
    var captures=new ArrayList<JsonNode>();
    var committedBeforeRecovery=new ArrayList<JsonNode>();
    var targetReceipts=new ArrayList<JsonNode>();
    Map<String,Object> materialRecovery=Map.of();
    for (int index=0;index<inputs.size();index++) {
      int position=index+1;
      var input=inputs.get(index);
      assertEquals(position,input.path("sourcePosition").asInt());
      assertEquals(1,input.path("deliveries").size());
      var routed=input.path("deliveries").get(0);
      assertEquals("c"+position,routed.path("eventId").asText());
      assertEquals(first.path("laneId"),routed.path("laneId"));
      assertEquals(first.path("targetUnitId"),routed.path("targetUnitId"));
      assertEquals(first.path("inboxEpoch"),routed.path("inboxEpoch"));
      assertEquals(position,routed.path("edgeSequence").asLong());
      assertEquals(position,routed.path("unitSequence").asLong());

      String frame=execution+"/positions/"+position;
      if (position==1)
        assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(frame,token,"POST",""),503).path("code").asText());
      JsonNode committed;
      if (position==1 && Boolean.getBoolean("wp08.commitReceiptLoss")) {
        committed=commitFrameAfterLostResponse(frame,token);
      } else {
        committed=receipt(send(frame,token,"POST",""),200);
        assertEquals("COMMITTED",committed.path("state").asText());
        if(position==1 && Boolean.getBoolean("wp08.telemetryPressure")) {
          pressure=receipt(send(execution+"/attempt-telemetry",token,"GET",""),200);
          assertEquals("PROCESS_LOCAL_SAMPLE",pressure.path("availability").asText());
          assertTrue(pressure.path("ingressRequests").path("observed").asInt()>3);
          assertTrue(pressure.path("ingressRequests").path("dropped").asInt()>0);
          assertEquals(2,pressure.path("workerRounds").path("observed").asInt());
          assertTrue(pressure.path("workerRounds").path("dropped").asInt()>0);
        }
        if (position==1) restart();
        assertEquals(committed,receipt(send(frame,token,"GET",""),200));
      }
      assertEquals("SAMPLE_FRAME_RECOVERY_REQUIRED",
          receipt(send(frame+"/capture",token,"POST",""),409).path("code").asText());
      assertEquals(404,send(frame+"/capture",token,"GET","").statusCode());
      assertEquals(0,receipt(send(deliveries,token,"GET",""),200).path("pendingDeliveries").asInt());
      assertEquals(effectsPerInput,committed.path("outputCount").asInt());
      assertEquals(index*effectsPerInput,receiptTarget.puts().size());
      committedBeforeRecovery.add(committed);

      if (position==2 && !materialRecovery.isEmpty()) {
        assertEquals("SAMPLE_FRAME_EXPECTED_WORK_REQUIRED",receipt(send(frame+"/confirm",token,"POST",""),409).path("code").asText());
        assertEquals("SAMPLE_FRAME_EXPECTED_WORK_MISMATCH",
            confirm(frame,token,committedBeforeRecovery.get(0),409).path("code").asText());
      }
      var confirmed=confirm(frame,token,committed,200);
      assertEquals("RECOVERY_CONFIRMED",confirmed.path("state").asText());
      if (position==1 && Boolean.getBoolean("wp08.captureLimit"))
        captureLimitProof=verifyCaptureLimit(execution,frame,token,confirmed,expectedEffects);
      var capture=receipt(send(frame+"/capture",token,"POST",""),200);
      assertEquals("CAPTURED",capture.path("frame").path("state").asText());
      assertEquals(effectsPerInput,capture.path("effects").size());
      assertEquals(capture,receipt(send(frame+"/capture",token,"POST",""),200));
      captures.add(capture);
      for(int ordinal=0;ordinal<effectsPerInput;ordinal++) {
        var effect=capture.path("effects").get(ordinal);
        assertEquals(position,effect.path("sourcePosition").asInt());
        assertEquals(ordinal+1,effect.path("outputPosition").asInt());
        assertTrue(distinctEffects.add(effectId(effect)));
        assertTrue(distinctEvents.add(effect.required("eventId").asText()));
        String count=Long.toString(Math.addExact(Long.parseLong(counts.get(index)),ordinal*10L));
        assertEffectPayload(effect,count,temperatures.get(index));
        if(position==1 && ordinal==0) {
          String address=deliveries+"/"+effectId(effect)+"/advance";
          assertEquals("UNKNOWN",receipt(send(address,token,"POST",""),202).path("state").asText());
          if(effectsPerInput>1) {
            splitWhileUnknown=sampleObservation(execution,token);
            for(var field:List.of("stagedRecords","admittedPosition","inboxDeliveries"))
              assertEquals(3,splitWhileUnknown.path(field).asInt(-1),field);
            for(var field:List.of("settledPositions","recoveryConfirmedPosition","capturedPositions","unknownDeliveries","pendingDeliveries"))
              assertEquals(1,splitWhileUnknown.path(field).asInt(-1),field);
            assertEquals(2,splitWhileUnknown.path("capturedEffects").asInt(-1));
            assertEquals(0,splitWhileUnknown.path("acknowledgedDeliveries").asInt(-1));
          }
        }
        targetReceipts.add(acknowledgeDelivery(requestPath(),token,effect));
      }
      assertEquals(position*effectsPerInput,receiptTarget.puts().size());
      if (position==1 && Boolean.getBoolean("wp08.sourceMaterialRecovery"))
        materialRecovery=recoverSingleLaneInputs(token,inputs,frame,capture);
    }
    assertEquals(expectedEffects,receiptTarget.appliedEffects());
    if(effectsPerInput>1) {
      var received=sampleObservation(execution,token);
      assertEquals(expectedEffects,received.path("acknowledgedDeliveries").asInt(-1));
      Files.writeString(evidence.resolve("multiple-effects-before-end.json"),json.writerWithDefaultPrettyPrinter()
          .writeValueAsString(Map.of("attempts",pressure,"atFirstUnknown",splitWhileUnknown,"beforeEnd",received,
              "distinctEffects",distinctEffects.size(),"targetPuts",receiptTarget.puts().size())));
    }
    var ending=receipt(send(execution+"/end",token,"POST",""),202);
    assertEquals(4,ending.path("decision").path("edgeSequence").asInt());
    assertEquals(4,ending.path("decision").path("unitSequence").asInt());
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",
        receipt(send(termination+"/advance",token,"POST",""),503).path("code").asText());
    restart();
    var advance=send(termination+"/advance",token,"POST","");
    JsonNode closed;
    if(advance.statusCode()==503 && "START_RESULT_UNKNOWN".equals(json.readTree(advance.body()).path("code").asText())) {
      // 恢复控制端后写入结果未知，先查询同一终止决定。只有原决定仍待结算时才继续。
      var current=readAfterRestart(termination,token);
      assertEquals(ending.path("decision"),current.path("decision"));
      if("COMPLETED".equals(current.path("phase").asText())) closed=current;
      else {
        assertEquals("STOPPING",current.path("phase").asText());
        closed=receipt(send(termination+"/advance",token,"POST",""),200);
      }
    } else closed=receipt(advance,200);
    assertEquals("COMPLETED",closed.path("phase").asText());
    assertEquals(ending.path("decision"),closed.path("decision"));
    assertEquals(0,closed.path("pendingPackageReferences").asInt(-1));
    assertEquals("CLOSED",referenceState(prepared,true));
    var report=receipt(send(execution+"/report/"+expectedEffects,token,"GET",""),200);
    assertEquals("COMPLETE",report.path("evidence").asText());
    assertEquals(expectedEffects,report.path("totalEffects").asInt());
    assertEquals(expectedEffects,report.path("effects").size());
    var workerProof=materialRecovery.isEmpty() ? worker.verifyClosed(workerPrepared,3) : worker.verifyRecoveredSingleLaneClosed();
    var result=new LinkedHashMap<String,Object>(Map.of("inputs",inputs,"committedBeforeRecovery",committedBeforeRecovery,"captures",captures,
        "targetReceipts",targetReceipts,"puts",receiptTarget.puts().size(),"completion",closed,"report",report,
        "worker",workerProof,"materialRecovery",materialRecovery,"commitResponseDiscarded",Boolean.getBoolean("wp08.commitReceiptLoss")));
    if(pressure!=null) {
      var durable=sampleObservation(execution,token);
      for(var field:List.of("stagedRecords","admittedPosition","inboxDeliveries","settledPositions","recoveryConfirmedPosition",
          "capturedPositions"))
        assertEquals(3,durable.path(field).asInt(-1),field);
      for(var field:List.of("capturedEffects","acknowledgedDeliveries"))
        assertEquals(expectedEffects,durable.path(field).asInt(-1),field);
      result.put("attemptTelemetryBeforeRestart",pressure);
      result.put("durableProgressAfterDelivery",durable);
    }
    if(splitWhileUnknown!=null) {
      var bounded=receipt(send(execution+"/report/3",token,"GET",""),200);
      assertEquals("INCONCLUSIVE",bounded.path("evidence").asText());
      assertEquals(3,bounded.path("capturedPositions").asInt());
      assertEquals(6,bounded.path("totalEffects").asInt());
      assertEquals(3,bounded.path("effects").size());
      assertTrue(bounded.path("truncated").asBoolean());
      result.put("firstPositionWithOneUnknownAndOnePendingEffect",splitWhileUnknown);
      result.put("boundedReport",bounded);
      result.put("distinctDeliveredEffects",distinctEffects.size());
    }
    if (!captureLimitProof.isEmpty()) result.put("captureWriteLimit",captureLimitProof);
    return result;
  }

  private Map<String,Object> verifyCaptureLimit(String execution,String frame,String token,JsonNode confirmed,
      int restoredCapacity) throws Exception {
    var refused=receipt(send(frame+"/capture",token,"POST",""),429);
    assertEquals("SAMPLE_CAPTURE_CAPACITY_EXHAUSTED",refused.required("code").asText());
    assertEquals(confirmed,receipt(send(frame,token,"GET",""),200));
    assertEquals(404,send(frame+"/capture",token,"GET","").statusCode());
    var progress=sampleObservation(execution,token);
    assertEquals(1,progress.path("recoveryConfirmedPosition").asInt(-1));
    for (var field : List.of("capturedPositions","capturedEffects","pendingDeliveries","unknownDeliveries","acknowledgedDeliveries"))
      assertEquals(0,progress.path(field).asInt(-1),field);
    assertTrue(receiptTarget.puts().isEmpty());
    var report=receipt(send(execution+"/report/6",token,"GET",""),200);
    assertEquals("INCONCLUSIVE",report.required("evidence").asText());
    assertFalse(report.required("truncated").asBoolean());
    assertEquals(0,report.required("totalEffects").asInt(-1));

    // 恢复操作只调整容量。查回原确认帧再继续同一位置，保留运行、恢复前沿和输出责任身份。
    settings.setProperty("gewu.run-start.sample-capture-max-effects",Integer.toString(restoredCapacity));
    restart();
    assertEquals(confirmed,readAfterRestart(frame,token));
    return Map.of("initialLimit",1,"requiredEffects",confirmed.required("outputCount").asInt(),"restoredLimit",restoredCapacity,
        "refused",refused.required("code").asText(),"recoveryConfirmedFrame",confirmed,"durableProgress",progress,
        "reportAssessment",report.required("evidence").asText(),"reportTruncated",false);
  }

  private JsonNode commitFrameAfterLostResponse(String frame,String token) throws Exception {
    // 真实控制 HTTP 请求已完成提交，客户端丢弃响应体。重启后先查询原帧，再验证同位置重传没有新增副作用。
    assertEquals(200,http.send(request(frame,token,"POST",""),HttpResponse.BodyHandlers.discarding()).statusCode());
    restart();
    var committed=readAfterRestart(frame,token);
    assertEquals("COMMITTED",committed.path("state").asText());
    assertEquals(1,committed.path("outputCount").asInt());
    assertEquals(committed,receipt(send(frame,token,"POST",""),200));
    return committed;
  }

  private Map<String,Object> recoverSingleLaneInputs(String token,List<JsonNode> inputs,String firstFrame,JsonNode capture)
      throws Exception {
    String authority=requestPath()+"/unit-authority";
    String ingress=requestPath()+"/sample-ingress/positions/";
    var before=receipt(send(authority,token,"GET",""),200);
    var processProof=worker.replaceForRecovery();
    restart();
    // A 的原目录已撤下，B 尚未加载算子。输入字节和入箱回执均由控制面的持久化保管端读回。
    assertEquals(stagedInput,readAfterRestart(requestPath()+"/sample-input",token));
    verifySampleStorage();
    for (var original : inputs)
      assertEquals(original,receipt(send(ingress+original.path("sourcePosition").asInt(),token,"GET",""),200));

    String recovery=requestPath()+"/sample-recovery/"+UUID.randomUUID();
    String command=json.writeValueAsString(Map.of("expectedGateRevision",before.path("gate").path("revision").asText()));
    var fenced=receipt(send(recovery,token,"POST",command),202);
    assertEquals("FENCED",fenced.path("state").asText());
    assertEquals(1,fenced.path("protectedPosition").asInt());
    assertEquals(3,fenced.path("acceptedPosition").asInt());
    assertEquals(409,send(firstFrame+"/confirm",token,"POST","").statusCode());
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(recovery+"/advance",token,"POST",""),503).path("code").asText());
    assertEquals(fenced,receipt(send(recovery,token,"GET",""),200));
    var active=receipt(send(recovery+"/advance",token,"POST",""),200);
    assertEquals("ACTIVE",active.path("state").asText());
    var after=receipt(send(authority,token,"GET",""),200);
    assertEquals("RUNNING",after.path("gate").path("mode").asText());
    assertEquals(before.path("gate").path("runScope"),after.path("gate").path("runScope"));
    assertEquals(before.path("gate").path("runId"),after.path("gate").path("runId"));
    assertNotEquals(before.path("gate").path("sessionId"),after.path("gate").path("sessionId"));
    assertEquals(capture,receipt(send(firstFrame+"/capture",token,"GET",""),200));
    assertEquals(1,receiptTarget.puts().size());
    return Map.of("workerProcesses",processProof,"recovery",active,"originalInputsReadBeforeReplacementActivation",true);
  }

  private Map<String,Object> runTermination(String reason) throws Exception {
    assertTrue(Set.of("END","STOP").contains(reason));
    boolean end=reason.equals("END");
    String activation=requestPath()+"/sample-execution";
    String ingress=requestPath()+"/sample-ingress/positions/";
    String termination=activation+"/termination";
    String token=business.userToken();
    String kind=end ? "/end" : "/stop";
    String opposite=end ? "/stop" : "/end";
    assertEquals("RUNNING",receipt(send(activation+"/activate",token,"POST",""),200).path("gate").path("mode").asText());
    assertEquals(404,send(termination,token,"GET","").statusCode());
    assertEquals("SAMPLE_END_BEFORE_INPUT_ACCEPTED",receipt(send(activation+"/end",token,"POST",""),409).path("code").asText());
    assertEquals("DURABLE_ACCEPTED",receipt(send(ingress+"1",token,"POST",""),200).path("state").asText());
    if (end) assertEquals("DURABLE_ACCEPTED",receipt(send(ingress+"2",token,"POST",""),200).path("state").asText());
    int cutoff=end ? 2 : 1;

    var requested=receipt(send(activation+kind,token,"POST",""),202);
    var decision=requested.path("decision");
    assertEquals(reason,decision.path("reason").asText());
    assertEquals(cutoff,decision.path("cutoff").asInt());
    assertEquals(0,requested.path("capturedPositions").asInt(-1));
    assertEquals("DRAINING",requested.path("gateMode").asText());
    assertEquals(decision,receipt(send(activation+kind,token,"POST",""),202).path("decision"));
    assertEquals(409,send(activation+opposite,token,"POST","").statusCode());
    assertEquals("SAMPLE_TERMINATION_ALREADY_REQUESTED",
        receipt(send(requestPath()+"/cancel",token,"POST",""),409).path("code").asText());
    var registered=receipt(send(requestPath()+"/sample-ingress",token,"GET",""),200);
    assertEquals(cutoff,registered.path("source").path("acceptedPosition").asInt());
    assertEquals(cutoff+(end ? 1 : 0),registered.path("lanes").get(0).path("acceptedSequence").asLong());
    assertEquals(cutoff+(end ? 1 : 0),registered.path("inboxes").get(0).path("acceptedSequence").asLong());
    if (end) {
      assertEquals(3,decision.path("edgeSequence").asLong());
      assertEquals(3,decision.path("unitSequence").asLong());
      assertEquals(registered.path("lanes").get(0).path("laneId"),decision.path("laneId"));
    } else {
      assertTrue(decision.path("edgeSequence").isNull());
      assertTrue(decision.path("unitSequence").isNull());
    }
    assertEquals("SAMPLE_RUN_GATE_CLOSED",receipt(send(ingress+(cutoff+1),token,"POST",""),409).path("code").asText());
    assertEquals("SAMPLE_DRAIN_CUTOFF",receipt(send(activation+"/positions/"+(cutoff+1),token,"POST",""),409).path("code").asText());

    // 首次 Worker 成功回执由代理丢弃。排空保持原轮次和原接受责任，重启控制面后接续。
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",
        receipt(send(termination+"/advance",token,"POST",""),503).path("code").asText());
    assertEquals("ISSUED",receipt(send(activation+"/positions/1",token,"GET",""),200).path("state").asText());
    restart();
    assertEquals(decision,receipt(send(termination,token,"GET",""),200).path("decision"));
    var captured=receipt(send(termination+"/advance",token,"POST",""),202);
    assertEquals(1,captured.path("capturedPositions").asInt());
    var partial=receipt(send(activation+"/report/2",token,"GET",""),200);
    assertEquals("INCONCLUSIVE",partial.path("evidence").asText());
    assertEquals(1,partial.path("totalEffects").asInt());
    if (end)
      assertEquals(2,receipt(send(termination+"/advance",token,"POST",""),202).path("capturedPositions").asInt());
    else
      assertEquals(404,send(activation+"/positions/2",token,"GET","").statusCode());

    // 保留私有材料时 Worker 本身不能关闭，否则使用已关闭但丢回执的原场景。两者均须继续护住包引用。
    var retained=Boolean.getBoolean("wp08.partialCleanup") ? worker.retainCleanupMember() : null;
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",
        receipt(send(termination+"/advance",token,"POST",""),503).path("code").asText());
    var closing=receipt(send(termination,token,"GET",""),200);
    assertEquals("STOPPING",closing.path("phase").asText());
    assertEquals("CLOSED",closing.path("gateMode").asText());
    assertEquals(1,closing.path("pendingPackageReferences").asInt());
    assertEquals("ACQUIRED",referenceState(prepared,false));
    restart();
    if (retained!=null) {
      assertEquals(closing,readAfterRestart(termination,token));
      assertEquals("ACQUIRED",referenceState(prepared,false));
      worker.verifyClosing(workerPrepared);
      assertTrue(Files.isRegularFile(retained));
      Files.delete(retained);
    }
    var settled=receipt(send(termination+"/advance",token,"POST",""),200);
    assertEquals(end ? "COMPLETED" : "STOPPED",settled.path("phase").asText());
    assertEquals(decision,settled.path("decision"));
    assertTrue(settled.path("workerClosed").asBoolean());
    assertEquals(0,settled.path("pendingPackageReferences").asInt(-1));
    assertEquals("CLOSED",referenceState(prepared,true));
    assertEquals(settled,receipt(send(activation+kind,token,"POST",""),200));
    assertEquals(settled,receipt(send(termination+"/advance",token,"POST",""),200));
    assertEquals(end ? "COMPLETED" : "STOPPED",receipt(send(requestPath(),token,"GET",""),200).path("phase").asText());

    var report=receipt(send(activation+"/report/2",token,"GET",""),200);
    assertEquals(end ? "COMPLETE" : "INCONCLUSIVE",report.path("evidence").asText());
    assertEquals(cutoff,report.path("capturedPositions").asInt());
    assertEquals(cutoff,report.path("effects").size());
    assertFalse(report.path("truncated").asBoolean());
    assertEquals("26.85",json.readTree(report.path("effects").get(0).path("eventPayload").asText())
        .at("/value/payload/data/values/temperature/data/value").asText());
    var shortReport=receipt(send(activation+"/report/1",token,"GET",""),200);
    assertEquals("INCONCLUSIVE",shortReport.path("evidence").asText());
    assertEquals(end,shortReport.path("truncated").asBoolean());
    String check=json.writeValueAsString(Map.of("sourcePosition","1","outputPosition","1","field","temperature","expected","26.85"));
    assertEquals(end ? "PASS" : "INCONCLUSIVE",
        receipt(send(activation+"/report/2/check",token,"POST",check),200).path("verdict").asText());
    assertEquals("INCONCLUSIVE",receipt(send(activation+"/report/1/check",token,"POST",check),200).path("verdict").asText());
    if (end) {
      assertEquals("PASS",receipt(send(activation+"/report/2/check",token,"POST",check.replace("26.85","26.850")),200)
          .path("verdict").asText());
      assertEquals("FAIL",receipt(send(activation+"/report/2/check",token,"POST",check.replace("26.85","26.86")),200)
          .path("verdict").asText());
    }
    var workerFacts=worker.verifyClosed(workerPrepared,cutoff);
    String closeProof=retained==null ? "closingAfterLostResponse" : "closingWhileMaterialRetained";
    return Map.of("reason",reason,"request",requested,closeProof,closing,"settled",settled,
        "report",report,"truncatedOrPartialReport",shortReport,"worker",workerFacts,"unknownRecovered",true);
  }

  private Map<String,Object> runStatistics() throws Exception {
    String token=business.userToken();
    String base=requestPath()+"/sample-execution";
    String prefix=base+"/positions/";
    String ingress=requestPath()+"/sample-ingress/positions/";
    assertEquals("RUNNING",receipt(send(base+"/activate",token,"POST",""),200).path("gate").path("mode").asText());
    var gapInputs=verifyIngressGapEnabled() ? admitAcrossGap(token) : List.<JsonNode>of();
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(prefix+"1",token,"POST",""),503).path("code").asText());
    var captures=new ArrayList<JsonNode>();
    boolean testPause=Boolean.getBoolean("wp07.pause");
    for (int position=1;position<=3;position++) {
      if (position==3 && testPause) {
        assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(prefix+"3",token,"POST",""),503).path("code").asText());
        assertEquals("ISSUED",receipt(send(prefix+"3",token,"GET",""),200).path("state").asText());
        continue;
      }
      assertEquals("COMMITTED",receipt(send(prefix+position,token,"POST",""),200).path("state").asText());
      receipt(send(prefix+position+"/confirm",token,"POST",""),200);
      if (position<3 || !Boolean.getBoolean("wp06.takeover"))
        captures.add(receipt(send(prefix+position+"/capture",token,"POST",""),200));
    }
    var pauseFacts=testPause ? pauseStatistics(token,prefix,ingress,captures) : Map.<String,Object>of();
    assertStatistics(captures.get(0),"e1","D1","1","10.00");
    assertStatistics(captures.get(1),"e2","D2","1","7.00");
    if (captures.size()==3) assertStatistics(captures.get(2),"e3","D1","2","15.00");
    var first=receipt(send(ingress+"1",token,"GET",""),200).path("deliveries").get(0);
    var second=receipt(send(ingress+"2",token,"GET",""),200).path("deliveries").get(0);
    var third=receipt(send(ingress+"3",token,"GET",""),200).path("deliveries").get(0);
    String d1=first.path("targetUnitId").asText(),d2=second.path("targetUnitId").asText();
    assertNotEquals(d1,d2);
    assertEquals(d1,third.path("targetUnitId").asText());
    assertEquals(1,first.path("unitSequence").asLong());
    assertEquals(1,second.path("unitSequence").asLong());
    assertEquals(2,third.path("unitSequence").asLong());
    assertEquals("WORKER_CALLBACK_FAILED",receipt(send(prefix+"4",token,"POST",""),422).path("code").asText());
    assertEquals("ISSUED",receipt(send(prefix+"4",token,"GET",""),200).path("state").asText());
    assertEquals(404,send(prefix+"4/capture",token,"GET","").statusCode());
    assertEquals(Map.of(d1,3,d2,2),stateHeads());
    restart();
    boolean loseCommitResponse=Boolean.getBoolean("wp08.commitReceiptLoss");
    var committed=loseCommitResponse ? commitFrameAfterLostResponse(prefix+"4",token)
        : receipt(send(prefix+"4",token,"POST",""),200);
    assertEquals("COMMITTED",committed.path("state").asText());
    assertEquals(Map.of(d1,4,d2,2),stateHeads());
    assertEquals("SAMPLE_FRAME_RECOVERY_REQUIRED",
        receipt(send(prefix+"4/capture",token,"POST",""),409).path("code").asText());
    JsonNode deliveryBeforeRecovery=null;
    if (!gapInputs.isEmpty()) {
      assertNotNull(receiptTarget,"the keyed gap profile requires an independent receipt target");
      deliveryBeforeRecovery=receipt(send(requestPath()+"/sample-delivery",token,"GET",""),200);
      assertEquals(captures.size(),deliveryBeforeRecovery.path("pendingDeliveries").asInt(-1));
      assertEquals(404,send(prefix+"4/capture",token,"GET","").statusCode());
      assertTrue(receiptTarget.puts().isEmpty());
    }
    if (testPause && Boolean.getBoolean("wp07.stopWhilePausing"))
      return stopWhilePausing(base,token,prefix,ingress,pauseFacts);
    if (Boolean.getBoolean("wp06.takeover")) {
      String pauseTakeover=System.getProperty("wp07.pauseTakeover");
      if (pauseTakeover!=null) return recoverPausedStatistics(base,token,prefix,ingress,d1,d2,pauseTakeover);
      if (Boolean.getBoolean("wp07.drainTakeover"))
        return recoverDrainingStatistics(base,token,prefix,ingress,d1,d2);
      boolean inheritedTail=Boolean.getBoolean("wp06.confirmedTail");
      if (inheritedTail) receipt(send(prefix+"4/confirm",token,"POST",""),200);
      var recovered=recoverStatistics(base,token,prefix,captures,d1,d2,inheritedTail);
      if (gapInputs.isEmpty() && !loseCommitResponse) return recovered;
      for (var input : gapInputs) {
        assertEquals(input,receipt(send(ingress+input.path("sourcePosition").asInt(),token,"GET",""),200));
      }
      var evidence=new LinkedHashMap<>(recovered);
      if (!gapInputs.isEmpty()) {
        evidence.put("inputsAdmittedAcrossGap",gapInputs);
        evidence.put("deliveryBeforeRecovery",deliveryBeforeRecovery);
        evidence.put("originalInputReceiptsQueriedAfterWorkerReplacement",true);
      }
      if (loseCommitResponse) evidence.put("committedFrameQueriedAfterLostResponse",committed);
      return evidence;
    }
    receipt(send(prefix+"4/confirm",token,"POST",""),200);
    var last=receipt(send(prefix+"4/capture",token,"POST",""),200);
    assertStatistics(last,"e4","D1","3","15.00");
    assertEquals(last,receipt(send(prefix+"4/capture",token,"POST",""),200));
    assertEquals("CAPTURED",receipt(send(prefix+"4",token,"POST",""),200).path("state").asText());
    captures.add(last);
    if (Boolean.getBoolean("wp07.checkpoint")) return checkpointStatistics(base,token,captures);
    String supersededPause=testPause ? beginSecondPause(token) : null;
    if (testPause) {
      String oldPause=requestPath()+"/sample-pause/"+((JsonNode)pauseFacts.get("pause")).path("pauseId").asText();
      assertEquals(pauseFacts.get("resumed"),receipt(send(oldPause+"/resume",token,"POST",""),200));
      assertEquals("PAUSED",receipt(send(requestPath()+"/unit-authority",token,"GET",""),200).path("gate").path("mode").asText());
    }
    assertEquals(4,receipt(send(base+"/stop",token,"POST",""),202).path("decision").path("cutoff").asInt());
    if (testPause) {
      assertEquals("SUPERSEDED",receipt(send(supersededPause,token,"GET",""),200).path("phase").asText());
      assertEquals(409,send(supersededPause+"/resume",token,"POST","").statusCode());
    }
    assertEquals(503,send(base+"/termination/advance",token,"POST","").statusCode());
    assertEquals("STOPPED",receipt(send(base+"/termination/advance",token,"POST",""),200).path("phase").asText());
    assertEquals("CLOSED",referenceState(prepared,true));
    assertEquals(404,send(prefix+"5",token,"GET","").statusCode());
    return Map.of("captures",captures,"heads",stateHeads(),"firstInbox",first,"otherInbox",second,
        "failedRoundRetainedPredecessor",true,"workerLifecycle",worker.verifyStatisticsClosed(workerPrepared),"pause",pauseFacts);
  }

  private Map<String,Object> checkpointStatistics(String base,String token,List<JsonNode> captures) throws Exception {
    var backlog=receiptTarget==null ? null : interruptDeliveryBeforeResume(token,captures);
    var stop=receipt(send(base+"/stop",token,"POST",""),202);
    assertEquals(4,stop.path("decision").path("cutoff").asInt());
    assertEquals("START_UPSTREAM_RESULT_UNKNOWN",receipt(send(base+"/termination/advance",token,"POST",""),503).path("code").asText());
    String path=requestPath()+"/sample-checkpoint";
    var pending=receipt(send(path,token,"GET",""),200);
    assertEquals("PREPARING",pending.path("phase").asText());
    assertEquals("PENDING",pending.path("references").get(0).path("state").asText());
    assertEquals("ACTIVE",recoveryUse(pending).get("state"));
    assertEquals("ACQUIRED",referenceState(prepared,false));
    restart();
    String termination=base+"/termination";
    var advance=send(termination+"/advance",token,"POST","");
    if (advance.statusCode()==503 && "START_RESULT_UNKNOWN".equals(json.readTree(advance.body()).path("code").asText())) {
      // 建连失败时读回原停止决定，再推进同一终止操作。Worker 丢回执的独立断言仍需成立。
      var original=readAfterRestart(termination,token);
      assertEquals(stop.path("decision"),original.path("decision"));
      assertEquals("STOPPING",original.path("phase").asText());
      advance=send(termination+"/advance",token,"POST","");
    }
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(advance,503).path("code").asText());
    var ready=receipt(send(path,token,"GET",""),200);
    assertEquals("READY",ready.path("phase").asText());
    assertEquals(stop.path("decision").path("terminationId"),ready.path("checkpointId"));
    assertEquals(4,ready.path("acceptedPosition").asInt());
    assertEquals(5,ready.path("manifestRecords").asInt());
    assertEquals(captures.get(3).path("frame").path("prefixDigest"),ready.path("confirmedPrefix"));
    assertEquals("ACQUIRED",ready.path("references").get(0).path("state").asText());
    assertEquals(409,send(path+"/discard",token,"POST","").statusCode());
    var terminal=receipt(send(base+"/termination/advance",token,"POST",""),200);
    assertEquals("STOPPED",terminal.path("phase").asText());
    if (backlog!=null) {
      assertTrue(terminal.path("deliveryPending").asBoolean());
      assertEquals(4,terminal.path("pendingDeliveries").asInt());
      assertEquals(backlog.unknown(),receipt(send(requestPath()+"/sample-delivery/"+effectId(backlog.effects().get(0)),
          token,"GET",""),200));
    }
    assertEquals("CLOSED",referenceState(prepared,true));
    assertEquals(1,recoveryPosts.get());
    assertEquals("ACTIVE",recoveryUse(ready).get("state"));
    assertEquals(403,send(path+"/discard",reader,"POST","").statusCode());
    if (Boolean.getBoolean("wp07.resume")) return resumeStatistics(token,ready,terminal,captures,backlog);
    assertEquals("START_UPSTREAM_RESULT_UNKNOWN",receipt(send(path+"/discard",token,"POST",""),503).path("code").asText());
    assertEquals("DISCARDING",receipt(send(path,token,"GET",""),200).path("phase").asText());
    assertEquals("RELEASED",recoveryUse(ready).get("state"));
    restart();
    var discarded=receipt(send(path+"/discard",token,"POST",""),200);
    assertEquals("DISCARDED",discarded.path("phase").asText());
    assertEquals(discarded,receipt(send(path+"/discard",token,"POST",""),200));
    var released=recoveryUse(ready);
    assertEquals("RELEASED",released.get("state"));
    assertEquals(1,recoveryReleasePosts.get());
    return Map.of("checkpoint",ready,"terminal",terminal,"discarded",discarded,"packageReference",released,
        "workerLifecycle",worker.verifyStatisticsClosed(workerPrepared));
  }

  private Map<String,Object> resumeStatistics(String token,JsonNode checkpoint,JsonNode terminal,List<JsonNode> captures,DeliveryBacklog backlog)
      throws Exception {
    String resume=requestPath()+"/resume";
    String newRequest=UUID.randomUUID().toString();
    String fingerprint=checkpoint.path("runSpecFingerprint").asText();
    String checkpointId=checkpoint.path("checkpointId").asText();
    var command=new LinkedHashMap<>(Map.of("requestId",newRequest,"checkpointId",checkpointId,
        "runSpecFingerprint",fingerprint));
    String body=json.writeValueAsString(command);
    var changed=new HashMap<>(command);
    changed.put("runSpecFingerprint",SampleRound.hash("changed-plan"));
    assertEquals("SAMPLE_RESUME_RUN_SPEC_MISMATCH",
        receipt(send(resume,token,"POST",json.writeValueAsString(changed)),409).path("code").asText());
    var cancelled=receipt(send(resume,token,"POST",body),202);
    var abort=receipt(send(base()+"/"+newRequest+"/cancel",token,"POST",""),200);
    assertEquals("ABORTED",abort.path("phase").asText());
    assertEquals(cancelled.path("operationId"),abort.path("operationId"));
    assertEquals("ACTIVE",recoveryUse(checkpoint).get("state"));

    String candidateA=UUID.randomUUID().toString(),candidateB=UUID.randomUUID().toString();
    command.put("requestId",candidateA);
    String aBody=json.writeValueAsString(command);
    command.put("requestId",candidateB);
    String bBody=json.writeValueAsString(command);
    var a=http.sendAsync(request(resume,token,"POST",aBody),HttpResponse.BodyHandlers.ofString());
    var b=http.sendAsync(request(resume,token,"POST",bBody),HttpResponse.BodyHandlers.ofString());
    var resultA=a.get(); var resultB=b.get();
    assertEquals(Set.of(202,409),Set.of(resultA.statusCode(),resultB.statusCode()));
    boolean choseA=resultA.statusCode()==202;
    var accepted=receipt(choseA ? resultA : resultB,202);
    newRequest=choseA ? candidateA : candidateB;
    body=choseA ? aBody : bBody;
    assertEquals("PREPARING",accepted.path("phase").asText());
    assertNotEquals(prepared.path("runId"),accepted.path("runId"));
    assertEquals(prepared.path("runScope"),accepted.path("runScope"));
    assertEquals(accepted,receipt(send(resume,token,"POST",body),202));
    command.put("requestId",newRequest);
    command.put("runSpecFingerprint",SampleRound.hash("changed-plan"));
    assertEquals(409,send(resume,token,"POST",json.writeValueAsString(command)).statusCode());
    command.put("runSpecFingerprint",fingerprint);
    command.put("requestId",UUID.randomUUID().toString());
    assertEquals(409,send(resume,token,"POST",json.writeValueAsString(command)).statusCode());
    assertEquals(409,send(requestPath()+"/sample-checkpoint/discard",token,"POST","").statusCode());
    restart();
    String next=base()+"/"+newRequest;
    assertEquals(accepted,readAfterRestart(next,token));
    if (backlog!=null) {
      assertEquals("SAMPLE_DELIVERY_GATE_CLOSED",receipt(send(next+"/sample-delivery/"+effectId(backlog.effects().get(0))+"/advance",
          token,"POST",""),409).path("code").asText());
      assertEquals(1,receiptTarget.puts().size());
    }
    assertEquals("START_UPSTREAM_RESULT_UNKNOWN",receipt(send(next+"/prepare",token,"POST",""),503).path("code").asText());
    assertEquals("PENDING",referenceState(accepted,false));
    restart();
    next=base()+"/"+newRequest;
    assertEquals("PREPARED",receipt(send(next+"/prepare",token,"POST",""),200).path("phase").asText());
    assertEquals(1,recoveredRunPosts.get());
    var workerNext=receipt(send(next+"/worker-preparation",token,"POST",""),200);
    assertEquals(4,workerNext.path("recoveryPosition").asInt());
    var authority=receipt(send(next+"/unit-authority",token,"POST",""),200);
    assertEquals("PREPARING",authority.path("gate").path("mode").asText());
    for (var unit : authority.path("assignments")) {
      assertEquals(2,unit.path("ownerEpoch").asInt());
      assertEquals(3,unit.path("assignmentRevision").asInt());
    }
    var restored=receipt(send(next+"/sample-ingress",token,"GET",""),200);
    assertEquals(4,restored.path("source").path("acceptedPosition").asInt());
    String execution=next+"/sample-execution";
    assertEquals("RUNNING",receipt(send(execution+"/activate",token,"POST",""),200).path("gate").path("mode").asText());
    var priorCallbacks=worker.statisticsLifecycle();
    var inherited=receipt(send(execution+"/positions/4/capture",token,"POST",""),200);
    assertEquals(captures.get(3).path("effects").get(0).path("effectId"),inherited.path("effects").get(0).path("effectId"));
    assertEquals(captures.get(3).path("frame").path("prefixDigest"),inherited.path("frame").path("prefixDigest"));
    var inheritedD2=receipt(send(execution+"/positions/2/capture",token,"GET",""),200);
    assertStatistics(inheritedD2,"e2","D2","1","7.00");
    assertEquals(captures.get(1).path("effects").get(0).path("effectId"),inheritedD2.path("effects").get(0).path("effectId"));
    assertEquals("CAPTURED",receipt(send(execution+"/positions/4",token,"POST",""),200).path("state").asText());
    assertEquals("COMMITTED",receipt(send(execution+"/positions/5",token,"POST",""),200).path("state").asText());
    assertEquals("RECOVERY_CONFIRMED",receipt(send(execution+"/positions/5/confirm",token,"POST",""),200).path("state").asText());
    var last=receipt(send(execution+"/positions/5/capture",token,"POST",""),200);
    assertStatistics(last,"e5","D1","4","22.00");
    var expectedCallbacks=new ArrayList<>(priorCallbacks);
    expectedCallbacks.add("EVENT stat");
    assertEquals(expectedCallbacks,worker.statisticsLifecycle());
    assertEquals(404,send(requestPath()+"/sample-execution/positions/5",token,"GET","").statusCode());
    var deliveryProof=backlog==null ? Map.<String,Object>of() : settleResumedDelivery(token,next,backlog,last.path("effects").get(0));
    String discard=requestPath()+"/sample-checkpoint/discard";
    assertEquals(503,send(discard,token,"POST","").statusCode());
    var discarded=receipt(send(discard,token,"POST",""),200);
    assertEquals("DISCARDED",discarded.path("phase").asText());
    assertEquals("ACQUIRED",referenceState(accepted,false));
    var stopped=stopStatisticsTestRun(next,token,5);
    var fresh=freshStatistics(token,last);
    return Map.ofEntries(Map.entry("checkpoint",checkpoint),Map.entry("terminal",terminal),Map.entry("accepted",accepted),
        Map.entry("worker",workerNext),Map.entry("authority",authority),Map.entry("restored",restored),
        Map.entry("inherited",inherited),Map.entry("inheritedD2",inheritedD2),Map.entry("last",last),Map.entry("discarded",discarded),
        Map.entry("stopped",stopped),Map.entry("fresh",fresh),Map.entry("recoveredRunPosts",recoveredRunPosts.get()),
        Map.entry("externalDelivery",deliveryProof));
  }

  private record DeliveryBacklog(List<JsonNode> effects,JsonNode unknown,long targetPid) {}

  private DeliveryBacklog interruptDeliveryBeforeResume(String token,List<JsonNode> captures) throws Exception {
    assertTrue(Boolean.getBoolean("wp07.resume"));
    var effects=captures.stream().map(capture->capture.path("effects").get(0)).toList();
    assertEquals(4,effects.size());
    var first=effects.get(0);
    var unknown=receipt(send(requestPath()+"/sample-delivery/"+effectId(first)+"/advance",token,"POST",""),202);
    assertEquals("UNKNOWN",unknown.path("state").asText());
    assertEquals(1,unknown.path("attemptCount").asInt());
    assertEquals(first.path("eventPayload").asText(),receiptTarget.applied(effectId(first)));
    assertEquals(1,receiptTarget.puts().size());
    long pid=receiptTarget.pid();
    receiptTarget.stopForFailure();
    return new DeliveryBacklog(effects,unknown,pid);
  }

  private Map<String,Object> settleResumedDelivery(String token,String next,DeliveryBacklog backlog,JsonNode resumedEffect) throws Exception {
    String old=requestPath()+"/sample-delivery",current=next+"/sample-delivery";
    var first=backlog.effects().get(0);
    String firstId=effectId(first),newId=effectId(resumedEffect);
    var pending=receipt(send(current,token,"GET",""),200);
    assertEquals(5,pending.path("pendingDeliveries").asInt());
    assertEquals(firstId,pending.path("firstPendingEffectId").asText());
    assertEquals(4,receipt(send(old,token,"GET",""),200).path("pendingDeliveries").asInt());
    if (Boolean.getBoolean("wp08.sampleObservation")) {
      var prior=sampleObservation(requestPath()+"/sample-execution",token);
      var resumed=sampleObservation(next+"/sample-execution",token);
      assertEquals("STOPPED",prior.path("phase").asText());
      assertEquals(prior.path("runScope"),resumed.path("runScope"));
      assertNotEquals(prior.path("runId"),resumed.path("runId"));
      assertEquals(3,prior.path("pendingDeliveries").intValue());
      assertEquals(4,resumed.path("pendingDeliveries").intValue());
      assertEquals(1,prior.path("unknownDeliveries").intValue());
      assertEquals(1,resumed.path("unknownDeliveries").intValue());
    }
    assertEquals(backlog.unknown(),receipt(send(current+"/"+firstId+"/advance",token,"POST",""),202));
    assertEquals("SAMPLE_DELIVERY_ORDER_BLOCKED",receipt(send(current+"/"+newId+"/advance",token,"POST",""),409).path("code").asText());
    assertEquals("SAMPLE_DELIVERY_STOP_CUTOFF",receipt(send(old+"/"+newId,token,"GET",""),409).path("code").asText());
    assertEquals("SAMPLE_DELIVERY_STOP_CUTOFF",receipt(send(old+"/"+newId+"/reconcile",token,"POST",""),409).path("code").asText());
    receiptTarget.start();
    assertNotEquals(backlog.targetPid(),receiptTarget.pid());

    // 原 STOP 和新 RESUME 并发确认同一真实效果。两条路径必须共用原尝试和回执。
    var oldResult=http.sendAsync(request(old+"/"+firstId+"/reconcile",token,"POST",""),HttpResponse.BodyHandlers.ofString());
    var newResult=http.sendAsync(request(current+"/"+firstId+"/advance",token,"POST",""),HttpResponse.BodyHandlers.ofString());
    var originalAck=receipt(oldResult.get(),200);
    assertEquals(originalAck,receipt(newResult.get(),200));
    assertEquals("ACKNOWLEDGED",originalAck.path("state").asText());
    assertEquals(backlog.unknown().path("attemptId"),originalAck.path("attemptId"));
    assertEquals(1,receiptTarget.puts().size());
    var acknowledgements=new ArrayList<JsonNode>();
    acknowledgements.add(originalAck);
    for (var effect : backlog.effects().subList(1,backlog.effects().size()))
      acknowledgements.add(acknowledgeDelivery(next,token,effect));
    acknowledgements.add(acknowledgeDelivery(next,token,resumedEffect));
    var expectedPuts=acknowledgements.stream().map(ack->effectId(ack)+" "+ack.path("attemptId").asText()).toList();
    assertEquals(expectedPuts,receiptTarget.puts());
    assertEquals(5,receiptTarget.appliedEffects());
    restart();
    for (int i=0;i<acknowledgements.size();i++) {
      var ack=acknowledgements.get(i);
      assertEquals(ack,receipt(send(current+"/"+effectId(ack),token,"GET",""),200));
      if (i<backlog.effects().size()) assertEquals(ack,receipt(send(old+"/"+effectId(ack),token,"GET",""),200));
    }
    assertEquals(0,receipt(send(current,token,"GET",""),200).path("pendingDeliveries").asInt());
    assertEquals(0,receipt(send(old,token,"GET",""),200).path("pendingDeliveries").asInt());
    return Map.of("pendingAfterResume",pending,"receipts",acknowledgements,"putsBeforeFreshRun",expectedPuts,
        "originalReceiptShared",true,"oldStopCutoffEnforced",true);
  }

  private JsonNode stopStatisticsTestRun(String runPath,String token,int position) throws Exception {
    // 分键样本走已准入的主动停止协议。自然 INPUT_END 目前仅支持单直连 Lane。
    String execution=runPath+"/sample-execution";
    var stopping=receipt(send(execution+"/stop",token,"POST",""),202);
    assertEquals(position,stopping.path("decision").path("cutoff").asInt());
    var terminal=receipt(send(execution+"/termination/advance",token,"POST",""),200);
    assertEquals("STOPPED",terminal.path("phase").asText());
    assertTrue(terminal.path("workerClosed").asBoolean());
    assertEquals(0,terminal.path("pendingPackageReferences").asInt());
    assertFalse(terminal.path("deliveryPending").asBoolean());
    String checkpoint=runPath+"/sample-checkpoint";
    var ready=receipt(send(checkpoint,token,"GET",""),200);
    assertEquals("READY",ready.path("phase").asText());
    assertEquals(position,ready.path("acceptedPosition").asInt());
    assertEquals("DISCARDED",receipt(send(checkpoint+"/discard",token,"POST",""),200).path("phase").asText());
    return terminal;
  }

  private Map<String,Object> freshStatistics(String token,JsonNode oldCapture) throws Exception {
    String request=UUID.randomUUID().toString();
    String body=json.writeValueAsString(Map.of("requestId",request,"taskId",prepared.path("taskId").asText(),
        "graphId",prepared.path("graphId").asText(),"graphRevision",freshGraphRevision,"planFingerprint",freshPlanFingerprint));
    assertEquals("START_MODE_REQUIRED",receipt(send(base(),token,"POST",body),409).path("code").asText());
    var fresh=receipt(send(base()+"/fresh",token,"POST",body),202);
    assertNotEquals(prepared.path("runScope"),fresh.path("runScope"));
    assertEquals(fresh,receipt(send(base()+"/fresh",token,"POST",body),202));
    String next=base()+"/"+request;
    assertEquals("PREPARED",receipt(send(next+"/prepare",token,"POST",""),200).path("phase").asText());
    var freshWorker=receipt(send(next+"/worker-preparation",token,"POST",""),200);
    assertTrue(freshWorker.path("recoveryPosition").isMissingNode() || freshWorker.path("recoveryPosition").isNull());
    receipt(send(next+"/unit-authority",token,"POST",""),200);
    var sample=json.readTree(statisticsSamples());
    var records=(tools.jackson.databind.node.ArrayNode)sample.path("records");
    var selected=records.get(4); // 工程基线 A17-S12-02 从同一 e5 明确新建业务状态。
    records.removeAll().add(selected);
    receipt(send(next+"/sample-input",token,"POST",json.writeValueAsString(sample)),200);
    receipt(send(next+"/sample-ingress",token,"POST",""),200);
    String execution=next+"/sample-execution";
    receipt(send(execution+"/activate",token,"POST",""),200);
    assertEquals("COMMITTED",receipt(send(execution+"/positions/1",token,"POST",""),200).path("state").asText());
    receipt(send(execution+"/positions/1/confirm",token,"POST",""),200);
    var output=receipt(send(execution+"/positions/1/capture",token,"POST",""),200);
    assertStatistics(output,"e5","D1","1","22.00");
    assertNotEquals(oldCapture.path("effects").get(0).path("effectId"),output.path("effects").get(0).path("effectId"));
    JsonNode delivered=null;
    if (receiptTarget!=null) {
      assertEquals(404,send(next+"/sample-delivery/"+effectId(oldCapture.path("effects").get(0)),token,"GET","").statusCode());
      delivered=acknowledgeDelivery(next,token,output.path("effects").get(0));
      assertEquals(6,receiptTarget.appliedEffects());
      assertEquals(6,receiptTarget.puts().size());
    }
    var terminal=stopStatisticsTestRun(next,token,1);
    return delivered==null ? Map.of("accepted",fresh,"firstCapture",output,"terminal",terminal)
        : Map.of("accepted",fresh,"firstCapture",output,"terminal",terminal,"externalReceipt",delivered);
  }

  private Map<String,String> recoveryUse(JsonNode checkpoint) throws Exception {
    try (var db=evidenceConnection(); var query=db.prepareStatement("""
        SELECT p.state,m.purpose,m.holder_id FROM package_recovery_reference p JOIN package_material_reference m
          ON m.tenant_id=p.tenant_id AND m.org_id=p.org_id AND m.space_id=p.space_id AND m.use_id=p.material_use_id
        WHERE p.space_id=? AND p.reference_id=?
        """)) {
      query.setString(1,business.space());
      query.setString(2,checkpoint.path("references").get(0).path("referenceId").asText());
      try (var rows=query.executeQuery()) {
        assertTrue(rows.next());
        assertEquals("RECOVERY",rows.getString(2));
        assertEquals(checkpoint.path("checkpointId").asText(),rows.getString(3));
        return Map.of("state",rows.getString(1),"purpose",rows.getString(2),"holder",rows.getString(3));
      }
    }
  }

  private Map<String,Object> pauseStatistics(String token,String frames,String ingress,List<JsonNode> captures) throws Exception {
    String authority=requestPath()+"/unit-authority";
    var original=receipt(send(authority,token,"GET",""),200);
    var buffered=receipt(send(ingress+"4",token,"POST",""),200);
    String path=requestPath()+"/sample-pause/"+UUID.randomUUID();
    String command=pauseCommand(original);
    assertEquals(403,send(path,reader,"POST",command).statusCode());
    var pausing=receipt(send(path,token,"POST",command),202);
    assertEquals("PAUSING",pausing.path("phase").asText());
    assertEquals(4,pausing.path("acceptedPosition").asInt());
    assertEquals(3,pausing.path("issuedPosition").asInt());
    assertEquals(2,pausing.path("confirmedPosition").asInt());
    assertEquals(pausing,receipt(send(path,token,"POST",command),202));
    assertEquals("SAMPLE_PAUSE_REQUEST_CONFLICT",receipt(send(path,token,"POST",
        "{\"expectedGateRevision\":\"1\"}"),409).path("code").asText());
    assertEquals("SAMPLE_PAUSE_RUN_NOT_RUNNING",receipt(send(requestPath()+"/sample-pause/"+UUID.randomUUID(),token,"POST",command),409)
        .path("code").asText());
    assertEquals(409,send(path+"/resume",token,"POST","").statusCode());
    assertEquals(409,send(ingress+"5",token,"POST","").statusCode());
    assertEquals(409,send(frames+"4",token,"POST","").statusCode());
    restart();
    assertEquals(pausing,receipt(send(path,token,"GET",""),200));
    var paused=receipt(send(path+"/advance",token,"POST",""),200);
    assertEquals("PAUSED",paused.path("phase").asText());
    assertEquals(3,paused.path("confirmedPosition").asInt());
    assertFalse(paused.path("confirmedPrefix").asText().isBlank());
    assertEquals("ACQUIRED",referenceState(prepared,false));
    assertEquals(409,send(frames+"4",token,"POST","").statusCode());
    assertEquals(404,send(frames+"4",token,"GET","").statusCode());
    assertEquals(buffered,receipt(send(ingress+"4",token,"GET",""),200));
    assertEquals(List.of("OPEN stat","EVENT stat","EVENT stat","EVENT stat"),worker.statisticsLifecycle());
    var captured=receipt(send(frames+"3/capture",token,"POST",""),200);
    assertStatistics(captured,"e3","D1","2","15.00");
    captures.add(captured);
    assertEquals(paused,receipt(send(path,token,"GET",""),200));
    assertEquals(200,http.send(request(path+"/resume",token,"POST",""),HttpResponse.BodyHandlers.discarding()).statusCode());
    restart();
    var resumed=receipt(send(path,token,"GET",""),200);
    assertEquals("RESUMED",resumed.path("phase").asText());
    assertEquals(resumed,receipt(send(path+"/resume",token,"POST",""),200));
    var running=receipt(send(authority,token,"GET",""),200);
    assertEquals("RUNNING",running.path("gate").path("mode").asText());
    for (String field : List.of("runId","runScope","sessionId","commandId"))
      assertEquals(original.path("gate").path(field),running.path("gate").path(field));
    assertEquals(original.path("assignments"),running.path("assignments"));
    assertEquals(List.of("OPEN stat","EVENT stat","EVENT stat","EVENT stat"),worker.statisticsLifecycle());
    return Map.of("pause",pausing,"paused",paused,"resumed",resumed,"buffered",buffered,"captureWhilePaused",captured,
        "before",original,"after",running);
  }

  private String beginSecondPause(String token) throws Exception {
    String path=requestPause(token);
    assertEquals("PAUSED",receipt(send(path+"/advance",token,"POST",""),200).path("phase").asText());
    return path;
  }

  private String requestPause(String token) throws Exception {
    var current=receipt(send(requestPath()+"/unit-authority",token,"GET",""),200);
    String path=requestPath()+"/sample-pause/"+UUID.randomUUID();
    receipt(send(path,token,"POST",pauseCommand(current)),202);
    return path;
  }

  private Map<String,Object> stopWhilePausing(String base,String token,String frames,String ingress,Map<String,Object> pauseFacts)
      throws Exception {
    assertEquals("DURABLE_ACCEPTED",receipt(send(ingress+"5",token,"POST",""),200).path("state").asText());
    String path=requestPause(token);
    var pausing=receipt(send(path,token,"GET",""),200);
    assertEquals("PAUSING",pausing.path("phase").asText());
    assertEquals(5,pausing.path("acceptedPosition").asInt());
    assertEquals(4,pausing.path("issuedPosition").asInt());
    assertEquals(3,pausing.path("confirmedPosition").asInt());
    assertEquals(409,send(frames+"5",token,"POST","").statusCode());
    var stop=receipt(send(base+"/stop",token,"POST",""),202);
    assertEquals(5,stop.path("decision").path("cutoff").asInt());
    var superseded=receipt(send(path+"/advance",token,"POST",""),200);
    assertEquals("SUPERSEDED",superseded.path("phase").asText());
    assertEquals(409,send(path+"/resume",token,"POST","").statusCode());
    for (int captured=4;captured<=5;captured++) {
      var drained=receipt(send(base+"/termination/advance",token,"POST",""),202);
      assertEquals(captured,drained.path("capturedPositions").asInt());
    }
    var last=receipt(send(frames+"5/capture",token,"GET",""),200);
    assertStatistics(last,"e5","D1","4","22.00");
    assertEquals(503,send(base+"/termination/advance",token,"POST","").statusCode());
    var settled=receipt(send(base+"/termination/advance",token,"POST",""),200);
    assertEquals("STOPPED",settled.path("phase").asText());
    assertEquals("CLOSED",referenceState(prepared,true));
    return Map.of("pause",pauseFacts,"interruptedPause",pausing,"superseded",superseded,"stop",settled,
        "lastCapture",last,"workerLifecycle",worker.verifyStatisticsClosed(workerPrepared));
  }

  private String pauseCommand(JsonNode authority) throws Exception {
    return json.writeValueAsString(Map.of("expectedGateRevision",authority.path("gate").path("revision").asText()));
  }

  private Map<String,Object> recoverPausedStatistics(String base,String token,String frames,String ingress,
      String d1,String d2,String phase) throws Exception {
    assertTrue(Set.of("PAUSING","PAUSED").contains(phase));
    boolean replay=phase.equals("PAUSING");
    var workerFrame=receipt(send(frames+"4",token,"GET",""),200);
    var buffered=receipt(send(ingress+"5",token,"POST",""),200);
    String pausePath=requestPause(token);
    if (!replay) receipt(send(pausePath+"/advance",token,"POST",""),200);
    var originalPause=receipt(send(pausePath,token,"GET",""),200);
    assertEquals(phase,originalPause.path("phase").asText());
    assertEquals(5,originalPause.path("acceptedPosition").asInt());
    assertEquals(4,originalPause.path("issuedPosition").asInt());
    assertEquals(replay ? 3 : 4,originalPause.path("confirmedPosition").asInt());

    String authorityPath=requestPath()+"/unit-authority";
    var before=receipt(send(authorityPath,token,"GET",""),200);
    var processes=new LinkedHashMap<>(worker.replaceForRecovery());
    String recoveryPath=requestPath()+"/sample-recovery/"+UUID.randomUUID();
    var fenced=receipt(send(recoveryPath,token,"POST",pauseCommand(before)),202);
    assertEquals("FENCED",fenced.path("state").asText());
    assertEquals(replay ? 3 : 4,fenced.path("protectedPosition").asInt());
    assertEquals(5,fenced.path("acceptedPosition").asInt());
    assertEquals("RECOVERING",receipt(send(authorityPath,token,"GET",""),200).path("gate").path("mode").asText());
    assertEquals(originalPause,receipt(send(pausePath,token,"GET",""),200));
    assertEquals(409,send(frames+"4/confirm",token,"POST","").statusCode());
    assertEquals(409,send(ingress+"5",token,"POST","").statusCode());
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(recoveryPath+"/advance",token,"POST",""),503).path("code").asText());
    if (Boolean.getBoolean("wp06.candidateRetarget")) {
      var successor=replaceWithLateCandidateReady(token,authorityPath,recoveryPath,fenced,processes);
      recoveryPath=successor.path();
      fenced=successor.receipt();
    }
    restart();
    assertEquals(fenced,receipt(send(recoveryPath,token,"GET",""),200));
    var active=receipt(send(recoveryPath+"/advance",token,"POST",""),200);
    assertEquals("ACTIVE",active.path("state").asText());
    var after=receipt(send(authorityPath,token,"GET",""),200);
    assertEquals(phase,after.path("gate").path("mode").asText());
    for (String identity : List.of("runId","runScope","decisionId"))
      assertEquals(before.path("gate").path(identity),after.path("gate").path(identity));
    assertNotEquals(before.path("gate").path("sessionId"),after.path("gate").path("sessionId"));
    for (var assignment : after.path("assignments")) assertEquals(2,assignment.path("ownerEpoch").asInt());
    assertEquals(originalPause,receipt(send(pausePath,token,"GET",""),200));
    assertEquals(409,send(frames+"5",token,"POST","").statusCode());
    assertEquals(404,send(frames+"5",token,"GET","").statusCode());
    assertEquals(buffered,receipt(send(ingress+"5",token,"GET",""),200));
    Map<String,Object> archive;
    if (replay) {
      assertEquals(Map.of(d1,3,d2,2),stateHeads());
      assertEquals("WORKER_CALLBACK_FAILED",receipt(send(pausePath+"/advance",token,"POST",""),422).path("code").asText());
      assertEquals("SAMPLE_FRAME_EXPECTED_WORK_MISMATCH",confirm(frames+"4",token,workerFrame,409).path("code").asText());
      assertEquals("PAUSED",receipt(send(pausePath+"/advance",token,"POST",""),200).path("phase").asText());
      archive=recoveryArchive(workerFrame,receipt(send(frames+"4",token,"GET",""),200));
    } else {
      archive=verifyNoDiscardedRound();
    }
    assertStatistics(receipt(send(frames+"3/capture",token,"POST",""),200),"e3","D1","2","15.00");
    var captured=receipt(send(frames+"4/capture",token,"POST",""),200);
    assertStatistics(captured,"e4","D1","3","15.00");
    var resumed=receipt(send(pausePath+"/resume",token,"POST",""),200);
    assertEquals("RESUMED",resumed.path("phase").asText());
    assertEquals(4,resumed.path("confirmedPosition").asInt());
    assertEquals("RUNNING",receipt(send(authorityPath,token,"GET",""),200).path("gate").path("mode").asText());
    var fifth=receipt(send(frames+"5",token,"POST",""),200);
    assertEquals("COMMITTED",fifth.path("state").asText());
    assertEquals("SAMPLE_FRAME_EXPECTED_WORK_REQUIRED",receipt(send(frames+"5/confirm",token,"POST",""),409).path("code").asText());
    assertEquals("RECOVERY_CONFIRMED",confirm(frames+"5",token,fifth,200).path("state").asText());
    var last=receipt(send(frames+"5/capture",token,"POST",""),200);
    assertStatistics(last,"e5","D1","4","22.00");
    assertEquals(Map.of(d1,5,d2,2),stateHeads());
    var stop=receipt(send(base+"/stop",token,"POST",""),202);
    assertEquals(5,stop.path("decision").path("cutoff").asInt());
    assertEquals(503,send(base+"/termination/advance",token,"POST","").statusCode());
    var stopped=receipt(send(base+"/termination/advance",token,"POST",""),200);
    assertEquals("STOPPED",stopped.path("phase").asText());
    assertTrue(stopped.path("workerClosed").asBoolean());
    assertEquals("CLOSED",referenceState(prepared,true));
    assertEquals("DISCARDED",receipt(send(requestPath()+"/sample-checkpoint/discard",token,"POST",""),200).path("phase").asText());
    return Map.of("originalPause",originalPause,"replacementAuthority",after,"recovery",active,"resumed",resumed,
        "fifthCapture",last,"processes",processes,"archive",archive,"stopped",stopped,
        "lifecycle",worker.verifyPauseRecoveryClosed(replay));
  }

  private CandidateRecovery replaceWithLateCandidateReady(String token,String authorityPath,String oldPath,JsonNode prior,
      Map<String,Object> evidence) throws Exception {
    worker.withholdReadyFor(prior);
    var delayed=java.util.concurrent.CompletableFuture.supplyAsync(()->{
      try { return send(oldPath+"/advance",token,"POST",""); }
      catch (Exception failure) { throw new java.util.concurrent.CompletionException(failure); }
    });
    CandidateRecovery successor;
    try {
      assertTrue(worker.awaitWithheldReady(),"real candidate did not return its initial-unit proof");
      successor=replaceFailedCandidate(token,authorityPath,oldPath,prior,evidence);
    } finally {
      worker.releaseWithheldReady();
    }
    var late=receipt(delayed.get(10,java.util.concurrent.TimeUnit.SECONDS),200);
    assertEquals(evidence.get("supersededCandidate"),late);
    var after=receipt(send(authorityPath,token,"GET",""),200);
    assertEquals("RECOVERING",after.path("gate").path("mode").asText());
    for (var assignment : after.path("assignments")) assertEquals("REVOKED",assignment.path("state").asText());
    evidence.put("lateCandidateReadyDidNotActivate",true);
    return successor;
  }


  private CandidateRecovery replaceFailedCandidate(String token,String authorityPath,String oldPath,JsonNode prior,
      Map<String,Object> evidence) throws Exception {
    var closedGate=receipt(send(authorityPath,token,"GET",""),200);
    assertEquals("RECOVERING",closedGate.path("gate").path("mode").asText());
    String successorPath=requestPath()+"/sample-recovery/"+UUID.randomUUID();
    String command=pauseCommand(closedGate);
    assertEquals("SAMPLE_RECOVERY_REPLACEMENT_REQUIRED",receipt(send(successorPath,token,"POST",command),409).path("code").asText());
    evidence.put("candidateFailure",worker.losePreparedCandidate(prior));
    assertEquals("WORKER_SESSION_CHANGED",receipt(send(oldPath+"/advance",token,"POST",""),409).path("code").asText());
    assertEquals(403,send(successorPath,reader,"POST",command).statusCode());
    assertEquals("SAMPLE_RECOVERY_GATE_REVISION_MISMATCH",receipt(send(successorPath,token,"POST",
        json.writeValueAsString(Map.of("expectedGateRevision",prior.path("expectedGateRevision").asText()))),409).path("code").asText());
    var successor=receipt(send(successorPath,token,"POST",command),202);
    assertEquals("FENCED",successor.path("state").asText());
    assertEquals(successor,receipt(send(successorPath,token,"POST",command),202));
    assertNotEquals(prior.path("targetSessionId"),successor.path("targetSessionId"));
    assertNotEquals(prior.path("targetCommandId"),successor.path("targetCommandId"));
    for (String field : List.of("protectedPosition","protectedPrefix","acceptedPosition","priorSessionId"))
      assertEquals(prior.path(field),successor.path(field));
    var superseded=receipt(send(oldPath,token,"GET",""),200);
    assertEquals("SUPERSEDED",superseded.path("state").asText());
    assertEquals(prior.path("targetCommandId"),superseded.path("targetCommandId"));
    assertEquals(superseded,receipt(send(oldPath+"/advance",token,"POST",""),200));
    var current=receipt(send(authorityPath,token,"GET",""),200);
    assertEquals("RECOVERING",current.path("gate").path("mode").asText());
    assertEquals(closedGate.path("gate").path("revision").asLong()+1,current.path("gate").path("revision").asLong());
    assertEquals(closedGate.path("assignments"),current.path("assignments"));
    for (var assignment : current.path("assignments")) assertEquals("REVOKED",assignment.path("state").asText());
    evidence.put("supersededCandidate",superseded);
    evidence.put("replacementPreservedRevokedAssignments",true);
    return new CandidateRecovery(successorPath,successor);
  }

  private record CandidateRecovery(String path,JsonNode receipt) {}

  private Map<String,Object> recoverStatistics(String base,String token,String prefix,List<JsonNode> captures,String d1,String d2,
      boolean inheritedTail) throws Exception {
    String authorityPath=requestPath()+"/unit-authority";
    var before=receipt(send(authorityPath,token,"GET",""),200);
    var oldFrame=receipt(send(prefix+"4",token,"GET",""),200);
    var output=receiptTarget==null ? null : confirmBeforeWorkerFailure(token,captures.get(0).path("effects").get(0));
    var processes=new LinkedHashMap<>(worker.replaceForRecovery());
    if (output!=null) {
      receiptTarget.stopForFailure();
      assertEquals(output.committed(),readDelivery(token,output.effect()));
    }
    var recovery=requestPath()+"/sample-recovery/"+UUID.randomUUID();
    String command=json.writeValueAsString(Map.of("expectedGateRevision",before.path("gate").path("revision").asText()));
    assertEquals(403,send(recovery,reader,"POST",command).statusCode());
    boolean materialFaults=Boolean.getBoolean("wp06.materialFaults");
    if (materialFaults) {
      var missing=verifyMissingInbox(token,authorityPath,recovery,command,before,d1);
      processes.put("missingCursorBeforeFence",missing);
    }
    if (!inheritedTail) {
      setRecoveryFixtureFrameState("RECOVERY_CONFIRMED","COMMITTED");
      try {
        assertEquals("SAMPLE_RECOVERY_CONFIRMED_FRONTIER_MISSING",receipt(send(recovery,token,"POST",command),409).path("code").asText());
        assertEquals(404,send(recovery,token,"GET","").statusCode());
        assertEquals(before,receipt(send(authorityPath,token,"GET",""),200));
      } finally {
        setRecoveryFixtureFrameState("COMMITTED","RECOVERY_CONFIRMED");
      }
    }
    var accepted=receipt(send(recovery,token,"POST",command),202);
    assertEquals("FENCED",accepted.path("state").asText());
    assertEquals(inheritedTail ? 4 : 3,accepted.path("protectedPosition").asInt());
    assertEquals(4,accepted.path("acceptedPosition").asInt());
    assertEquals(accepted,receipt(send(recovery,token,"POST",command),202));
    assertEquals("SAMPLE_RECOVERY_REQUEST_CONFLICT",receipt(send(recovery,token,"POST",
        "{\"expectedGateRevision\":\"1\"}"),409).path("code").asText());
    assertEquals("RECOVERING",receipt(send(authorityPath,token,"GET",""),200).path("gate").path("mode").asText());
    assertEquals(409,send(prefix+"4/confirm",token,"POST","").statusCode());
    assertEquals("ACQUIRED",referenceState(prepared,false));
    assertEquals(Map.of(d1,inheritedTail ? 4 : 3,d2,2),stateHeads());
    restart();
    assertEquals(accepted,receipt(send(recovery,token,"GET",""),200));
    if (output!=null) assertEquals(output.committed(),readDelivery(token,output.effect()));
    if (materialFaults) processes.put("unavailableExactPackage",verifyUnavailablePackage(token,authorityPath,recovery,accepted));
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(recovery+"/advance",token,"POST",""),503).path("code").asText());
    assertEquals(accepted,receipt(send(recovery,token,"GET",""),200));
    if (materialFaults) {
      var fenced=receipt(send(authorityPath,token,"GET",""),200);
      processes.put("changedCursorBeforeActivation",verifyChangedCursor(token,authorityPath,recovery,accepted,fenced,d1));
      processes.put("missingRevocationProof",verifyMissingRevocation(token,authorityPath,recovery,accepted,fenced,d1));
    }
    restart();
    var active=receipt(send(recovery+"/advance",token,"POST",""),200);
    assertEquals("ACTIVE",active.path("state").asText());
    assertEquals(active,receipt(send(recovery+"/advance",token,"POST",""),200));
    var after=receipt(send(authorityPath,token,"GET",""),200);
    assertEquals("RUNNING",after.path("gate").path("mode").asText());
    assertEquals(before.path("gate").path("runId"),after.path("gate").path("runId"));
    assertEquals(before.path("gate").path("runScope"),after.path("gate").path("runScope"));
    assertNotEquals(before.path("gate").path("sessionId"),after.path("gate").path("sessionId"));
    for (var current : after.path("assignments")) {
      assertEquals(2,current.path("ownerEpoch").asInt());
      var prior=java.util.stream.StreamSupport.stream(before.path("assignments").spliterator(),false)
          .filter(unit -> unit.path("unitId").equals(current.path("unitId"))).findFirst().orElseThrow();
      assertNotEquals(prior.path("commitBranchId"),current.path("commitBranchId"));
    }
    for (int position=1;position<=2;position++)
      assertEquals(captures.get(position-1),receipt(send(prefix+position+"/capture",token,"POST",""),200));
    var third=receipt(send(prefix+"3/capture",token,"POST",""),200);
    assertStatistics(third,"e3","D1","2","15.00");
    var resultingFrame=inheritedTail ? inheritedRound(prefix,token,oldFrame) : replayRound(prefix,token,oldFrame);
    assertEquals(Map.of(d1,4,d2,2),stateHeads());
    assertEquals(200,http.send(request(prefix+"4/capture",token,"POST",""),HttpResponse.BodyHandlers.discarding()).statusCode());
    restart();
    var captured=readAfterRestart(prefix+"4/capture",token);
    assertStatistics(captured,"e4","D1","3","15.00");
    assertEquals(captured,receipt(send(prefix+"4/capture",token,"POST",""),200));
    if (output!=null) processes.put("deliveryAfterWorkerFailure",settleAfterWorkerFailure(token,output,
        List.of(captures.get(1),third,captured)));
    assertEquals(202,send(base+"/stop",token,"POST","").statusCode());
    assertEquals(503,send(base+"/termination/advance",token,"POST","").statusCode());
    assertEquals("STOPPED",receipt(send(base+"/termination/advance",token,"POST",""),200).path("phase").asText());
    assertEquals("CLOSED",referenceState(prepared,true));
    var archive=inheritedTail ? verifyNoDiscardedRound() : recoveryArchive(oldFrame,resultingFrame);
    return Map.of("previousAuthority",before,"replacementAuthority",after,"recovery",active,"originalFrame",oldFrame,
        "currentFrame",resultingFrame,"capture",captured,"heads",stateHeads(),"processes",processes,
        "lifecycle",worker.verifyRecoveredStatisticsClosed(inheritedTail),"archive",archive);
  }

  private record ConfirmedDelivery(JsonNode effect,JsonNode committed,long targetPid) {}

  private ConfirmedDelivery confirmBeforeWorkerFailure(String token,JsonNode effect) throws Exception {
    String path=requestPath()+"/sample-delivery/"+effectId(effect);
    var unknown=receipt(send(path+"/advance",token,"POST",""),202);
    assertEquals("UNKNOWN",unknown.path("state").asText());
    // HTTP 成功前控制面的确认事务已经提交。故意丢弃这次响应体，再让原 Worker 退出。
    assertEquals(200,http.send(request(path+"/advance",token,"POST",""),HttpResponse.BodyHandlers.discarding()).statusCode());
    var committed=readDelivery(token,effect);
    assertEquals("ACKNOWLEDGED",committed.path("state").asText());
    assertEquals(unknown.path("attemptId"),committed.path("attemptId"));
    assertEquals(1,committed.path("attemptCount").asInt());
    assertEquals(1,receiptTarget.appliedEffects());
    return new ConfirmedDelivery(effect,committed,receiptTarget.pid());
  }

  private Map<String,Object> settleAfterWorkerFailure(String token,ConfirmedDelivery original,List<JsonNode> captures) throws Exception {
    String path=requestPath()+"/sample-delivery/"+effectId(original.effect());
    // 已持久确认的效果在目标仍离线时也能按原回执完成，不能尝试重发或重新计算。
    assertEquals(original.committed(),receipt(send(path+"/advance",token,"POST",""),200));
    assertEquals(1,receiptTarget.puts().size());
    var pending=receipt(send(requestPath()+"/sample-delivery",token,"GET",""),200);
    assertEquals(3,pending.path("pendingDeliveries").asInt());
    receiptTarget.start();
    assertNotEquals(original.targetPid(),receiptTarget.pid());
    var acknowledgements=new ArrayList<JsonNode>();
    acknowledgements.add(original.committed());
    for (var capture : captures) acknowledgements.add(acknowledgeDelivery(requestPath(),token,capture.path("effects").get(0)));
    assertEquals(acknowledgements.stream().map(row->effectId(row)+" "+row.path("attemptId").asText()).toList(),receiptTarget.puts());
    assertEquals(4,receiptTarget.appliedEffects());
    assertEquals(original.effect().path("eventPayload").asText(),receiptTarget.applied(effectId(original.effect())));
    assertEquals(0,receipt(send(requestPath()+"/sample-delivery",token,"GET",""),200).path("pendingDeliveries").asInt());
    return Map.of("originalReceipt",original.committed(),"confirmedWhileTargetOffline",true,"pendingAfterWorkerReplacement",pending,
        "finalReceipts",acknowledgements,"targetEffects",receiptTarget.appliedEffects(),"targetPuts",receiptTarget.puts().size());
  }

  private JsonNode readDelivery(String token,JsonNode effect) throws Exception {
    return receipt(send(requestPath()+"/sample-delivery/"+effectId(effect),token,"GET",""),200);
  }

  private String verifyMissingInbox(String token,String authority,String recovery,String command,JsonNode before,String unit)
      throws Exception {
    var original=inbox(token,unit);
    String operation=prepared.path("operationId").asText();
    long epoch=original.path("inboxEpoch").asLong(), sequence=original.path("acceptedSequence").asLong();
    try (var db=evidenceConnection()) {
      // 可逆故障注入。只移走本运行该 Unit 的真实游标，始终按保存的原字段恢复。
      try (var remove=db.prepareStatement("DELETE FROM task_unit_inbox WHERE operation_id=? AND unit_id=? AND inbox_epoch=? AND accepted_sequence=?")) {
        remove.setString(1,operation); remove.setString(2,unit); remove.setLong(3,epoch); remove.setLong(4,sequence);
        assertEquals(1,remove.executeUpdate());
      }
      try {
        assertEquals("SAMPLE_RECOVERY_INPUT_CURSOR_MISSING",receipt(send(recovery,token,"POST",command),409).path("code").asText());
        assertEquals(404,send(recovery,token,"GET","").statusCode());
        assertEquals(before,receipt(send(authority,token,"GET",""),200));
        assertEquals("ACQUIRED",referenceState(prepared,false));
      } finally {
        try (var restore=db.prepareStatement("INSERT INTO task_unit_inbox (operation_id,unit_id,inbox_epoch,accepted_sequence) VALUES (?,?,?,?)")) {
          restore.setString(1,operation); restore.setString(2,unit); restore.setLong(3,epoch); restore.setLong(4,sequence);
          assertEquals(1,restore.executeUpdate());
        }
      }
    }
    assertEquals(original,inbox(token,unit));
    return "SAMPLE_RECOVERY_INPUT_CURSOR_MISSING";
  }

  private String verifyUnavailablePackage(String token,String authority,String recovery,JsonNode decision) throws Exception {
    var gate=receipt(send(authority,token,"GET",""),200);
    String reference;
    try (var db=evidenceConnection();var q=db.prepareStatement("""
        SELECT link.reference_id,link.digest FROM task_run_package_reference link
        JOIN task_run_start r ON link.operation_id=r.operation_id
        WHERE r.operation_id=? AND r.space_id=? AND link.state='ACQUIRED'
        """)) {
      q.setString(1,prepared.path("operationId").asText()); q.setString(2,business.space());
      try (var rows=q.executeQuery()) {
        assertTrue(rows.next()); reference=rows.getString(1);
        assertEquals(business.digest(),rows.getString(2)); assertFalse(rows.next());
      }
    }
    // 拒绝精确引用的原包 GET，底层对象与持久用途保留。解除故障后仍通过真实包服务与摘要验证。
    unavailableMaterialPath="/internal/package-runs/spaces/"+business.space()+"/references/"+reference+"/material";
    try {
      assertEquals("WORKER_PACKAGE_NOT_AVAILABLE",receipt(send(recovery+"/advance",token,"POST",""),409).path("code").asText());
      assertEquals(1,missingPackageReads.get());
      worker.requireCandidateUnprepared(decision);
      assertStillFenced(token,authority,recovery,decision,gate);
    } finally { unavailableMaterialPath=null; }
    return "WORKER_PACKAGE_NOT_AVAILABLE";
  }

  private String verifyChangedCursor(String token,String authority,String recovery,JsonNode decision,JsonNode gate,String unit)
      throws Exception {
    var original=inbox(token,unit);
    long sequence=original.path("acceptedSequence").asLong();
    String sql="UPDATE task_unit_inbox SET accepted_sequence=? WHERE operation_id=? AND unit_id=? AND accepted_sequence=?";
    changeFixtureCounter(sql,unit,sequence,sequence-1);
    try {
      assertEquals("SAMPLE_RECOVERY_INPUT_CURSOR_CHANGED",receipt(send(recovery+"/advance",token,"POST",""),409).path("code").asText());
      assertStillFenced(token,authority,recovery,decision,gate);
    } finally { changeFixtureCounter(sql,unit,sequence-1,sequence); }
    assertEquals(original,inbox(token,unit));
    return "SAMPLE_RECOVERY_INPUT_CURSOR_CHANGED";
  }

  private String verifyMissingRevocation(String token,String authority,String recovery,JsonNode decision,JsonNode gate,String unit)
      throws Exception {
    var assignment=java.util.stream.StreamSupport.stream(gate.path("assignments").spliterator(),false)
        .filter(row->row.path("unitId").asText().equals(unit)).findFirst().orElseThrow();
    long revision=assignment.path("assignmentRevision").asLong();
    String sql="UPDATE task_unit_assignment SET assignment_revision=? WHERE operation_id=? AND unit_id=? AND assignment_revision=? AND state='REVOKED'";
    changeFixtureCounter(sql,unit,revision,revision-1);
    try {
      assertEquals("SAMPLE_RECOVERY_REVOCATION_PROOF_MISSING",receipt(send(recovery+"/advance",token,"POST",""),409).path("code").asText());
      assertStillFenced(token,authority,recovery,decision,gate);
    } finally { changeFixtureCounter(sql,unit,revision-1,revision); }
    assertEquals(gate,receipt(send(authority,token,"GET",""),200));
    return "SAMPLE_RECOVERY_REVOCATION_PROOF_MISSING";
  }

  private void assertStillFenced(String token,String authority,String recovery,JsonNode decision,JsonNode gate) throws Exception {
    assertEquals(decision,receipt(send(recovery,token,"GET",""),200));
    var after=receipt(send(authority,token,"GET",""),200);
    assertEquals(gate.path("gate"),after.path("gate"));
    for (var assignment : after.path("assignments")) assertEquals("REVOKED",assignment.path("state").asText());
    assertEquals("ACQUIRED",referenceState(prepared,false));
  }

  private JsonNode inbox(String token,String unit) throws Exception {
    var ready=receipt(send(requestPath()+"/sample-ingress",token,"GET",""),200);
    return java.util.stream.StreamSupport.stream(ready.path("inboxes").spliterator(),false)
        .filter(row->row.path("unitId").asText().equals(unit)).findFirst().orElseThrow();
  }

  private void changeFixtureCounter(String sql,String unit,long prior,long next) throws Exception {
    try (var db=evidenceConnection();var query=db.prepareStatement(sql)) {
      query.setLong(1,next); query.setString(2,prepared.path("operationId").asText()); query.setString(3,unit);
      query.setLong(4,prior); assertEquals(1,query.executeUpdate());
    }
  }

  private Map<String,Object> recoverDrainingStatistics(String base,String token,String frames,String ingress,String d1,String d2)
      throws Exception {
    String termination=base+"/termination";
    String authorityPath=requestPath()+"/unit-authority";
    var oldFrame=receipt(send(frames+"4",token,"GET",""),200);
    var stopping=receipt(send(base+"/stop",token,"POST",""),202);
    var stop=stopping.path("decision");
    assertEquals(4,stop.path("cutoff").asInt());
    assertEquals("DRAINING",stopping.path("gateMode").asText());
    var before=receipt(send(authorityPath,token,"GET",""),200);
    var processes=worker.replaceForRecovery();
    String path=requestPath()+"/sample-recovery/"+UUID.randomUUID();
    var body=json.writeValueAsString(Map.of("expectedGateRevision",before.path("gate").path("revision").asText()));
    assertEquals(403,send(path,reader,"POST",body).statusCode());
    var fenced=receipt(send(path,token,"POST",body),202);
    assertEquals("FENCED",fenced.path("state").asText());
    assertEquals(3,fenced.path("protectedPosition").asInt());
    assertEquals(4,fenced.path("acceptedPosition").asInt());
    var waiting=receipt(send(termination+"/advance",token,"POST",""),202);
    assertEquals(stop,waiting.path("decision"));
    assertEquals("RECOVERING",waiting.path("gateMode").asText());
    assertEquals(2,waiting.path("capturedPositions").asInt());
    assertEquals(waiting,receipt(send(base+"/stop",token,"POST",""),202));
    assertEquals("SAMPLE_TERMINATION_ALREADY_REQUESTED",receipt(send(base+"/end",token,"POST",""),409).path("code").asText());
    assertEquals(409,send(ingress+"5",token,"POST","").statusCode());
    assertEquals(409,send(frames+"4/confirm",token,"POST","").statusCode());
    assertEquals("ACQUIRED",referenceState(prepared,false));
    restart();
    assertEquals(fenced,receipt(send(path,token,"GET",""),200));
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(path+"/advance",token,"POST",""),503).path("code").asText());
    restart();
    var active=receipt(send(path+"/advance",token,"POST",""),200);
    assertEquals("ACTIVE",active.path("state").asText());
    var replacement=receipt(send(authorityPath,token,"GET",""),200);
    assertEquals("DRAINING",replacement.path("gate").path("mode").asText());
    assertEquals(before.path("gate").path("runId"),replacement.path("gate").path("runId"));
    assertEquals(before.path("gate").path("runScope"),replacement.path("gate").path("runScope"));
    assertNotEquals(before.path("gate").path("sessionId"),replacement.path("gate").path("sessionId"));
    for (var current : replacement.path("assignments")) {
      assertEquals(2,current.path("ownerEpoch").asInt());
      var original=java.util.stream.StreamSupport.stream(before.path("assignments").spliterator(),false)
          .filter(unit -> unit.path("unitId").equals(current.path("unitId"))).findFirst().orElseThrow();
      assertNotEquals(original.path("commitBranchId"),current.path("commitBranchId"));
    }
    assertEquals(409,send(ingress+"5",token,"POST","").statusCode());
    assertEquals("SAMPLE_DRAIN_CUTOFF",receipt(send(frames+"5",token,"POST",""),409).path("code").asText());
    assertEquals(3,receipt(send(termination+"/advance",token,"POST",""),202).path("capturedPositions").asInt());
    assertStatistics(receipt(send(frames+"3/capture",token,"GET",""),200),"e3","D1","2","15.00");
    assertEquals("WORKER_CALLBACK_FAILED",receipt(send(termination+"/advance",token,"POST",""),422).path("code").asText());
    assertEquals("SAMPLE_FRAME_EXPECTED_WORK_MISMATCH",confirm(frames+"4",token,oldFrame,409).path("code").asText());
    assertEquals(4,receipt(send(termination+"/advance",token,"POST",""),202).path("capturedPositions").asInt());
    var captured=receipt(send(frames+"4/capture",token,"GET",""),200);
    assertStatistics(captured,"e4","D1","3","15.00");
    assertEquals(Map.of(d1,4,d2,2),stateHeads());
    assertEquals(503,send(termination+"/advance",token,"POST","").statusCode());
    restart();
    var stopped=receipt(send(termination+"/advance",token,"POST",""),200);
    assertEquals(stop,stopped.path("decision"));
    assertEquals("STOPPED",stopped.path("phase").asText());
    assertTrue(stopped.path("workerClosed").asBoolean());
    assertEquals(0,stopped.path("pendingPackageReferences").asInt());
    assertEquals("CLOSED",referenceState(prepared,true));
    assertEquals(404,send(frames+"5",token,"GET","").statusCode());
    var checkpoint=receipt(send(requestPath()+"/sample-checkpoint",token,"GET",""),200);
    assertEquals(stop.path("terminationId"),checkpoint.path("checkpointId"));
    assertEquals("READY",checkpoint.path("phase").asText());
    assertEquals("DISCARDED",receipt(send(requestPath()+"/sample-checkpoint/discard",token,"POST",""),200).path("phase").asText());
    return Map.of("stop",stopped,"waiting",waiting,"previousAuthority",before,"replacementAuthority",replacement,
        "capture",captured,"processes",processes,"lifecycle",worker.verifyRecoveredStatisticsClosed(false),
        "archive",recoveryArchive(oldFrame,captured.path("frame")),"checkpoint",checkpoint);
  }

  private JsonNode inheritedRound(String prefix,String token,JsonNode original) throws Exception {
    assertEquals("RECOVERY_CONFIRMED",original.path("state").asText());
    assertEquals(original,receipt(send(prefix+"4",token,"POST",""),200));
    assertEquals(original,confirm(prefix+"4",token,original,200));
    return original;
  }

  private JsonNode replayRound(String prefix,String token,JsonNode original) throws Exception {
    // B 第一次 e4 计算由真实夹具注入失败，重试仍应使用已恢复的同一状态头。
    assertEquals("WORKER_CALLBACK_FAILED",receipt(send(prefix+"4",token,"POST",""),422).path("code").asText());
    var replay=receipt(send(prefix+"4",token,"POST",""),200);
    assertEquals("COMMITTED",replay.path("state").asText());
    assertNotEquals(original.path("workDigest"),replay.path("workDigest"));
    assertEquals(409,send(prefix+"4/capture",token,"POST","").statusCode());
    assertEquals("SAMPLE_FRAME_EXPECTED_WORK_REQUIRED",receipt(send(prefix+"4/confirm",token,"POST",""),409)
        .path("code").asText());
    assertEquals("SAMPLE_FRAME_EXPECTED_WORK_MISMATCH",confirm(prefix+"4",token,original,409).path("code").asText());
    assertEquals("RECOVERY_CONFIRMED",confirm(prefix+"4",token,replay,200).path("state").asText());
    return replay;
  }

  private JsonNode confirm(String address,String token,JsonNode frame,int status) throws Exception {
    var request=HttpRequest.newBuilder(URI.create(address+"/confirm")).timeout(Duration.ofSeconds(60))
        .header("Authorization","Bearer "+token).header("X-Gewu-Expected-Work-Digest",frame.path("workDigest").asText())
        .POST(HttpRequest.BodyPublishers.noBody()).build();
    return receipt(http.send(request,HttpResponse.BodyHandlers.ofString()),status);
  }

  private void setRecoveryFixtureFrameState(String prior,String replacement) throws Exception {
    // 仅作用于本用例生成的 e3 持久帧，模拟确认事实的材料不可读；finally 恢复原字段。
    try (var db=evidenceConnection(); var query=db.prepareStatement("""
        UPDATE task_sample_frame SET state=? WHERE operation_id=? AND source_position=3 AND state=?
        """)) {
      query.setString(1,replacement);
      query.setString(2,prepared.path("operationId").asText());
      query.setString(3,prior);
      assertEquals(1,query.executeUpdate());
    }
  }

  private Map<String,Object> recoveryArchive(JsonNode original,JsonNode replay) throws Exception {
    try (var db=evidenceConnection(); var query=db.prepareStatement("""
        SELECT d.state,d.work_digest,d.work_payload,d.result_payload,f.work_digest,f.work_payload,f.result_payload
        FROM task_sample_discarded_frame d JOIN task_sample_frame f
          ON f.operation_id=d.operation_id AND f.source_position=d.source_position
        WHERE d.operation_id=? AND d.source_position=4
        """)) {
      query.setString(1,prepared.path("operationId").asText());
      try (var rows=query.executeQuery()) {
        assertTrue(rows.next());
        assertEquals("COMMITTED",rows.getString(1));
        assertEquals(original.path("workDigest").asText(),rows.getString(2));
        assertEquals(replay.path("workDigest").asText(),rows.getString(5));
        var oldWork=json.readTree(rows.getString(3));
        var newWork=json.readTree(rows.getString(6));
        assertEquals(oldWork.path("deliveryId"),newWork.path("deliveryId"));
        assertEquals(oldWork.path("observedMillis"),newWork.path("observedMillis"));
        assertEquals(3,newWork.path("state").path("previousPosition").asInt());
        assertEquals(2,newWork.path("ownerEpoch").asInt());
        assertEquals(json.readTree(rows.getString(4)).path("events"),json.readTree(rows.getString(7)).path("events"));
        assertFalse(rows.next());
        return Map.of("oldCandidateRetained",true,"stableDeliveryClockAndEffects",true);
      }
    }
  }

  private Map<String,Object> verifyNoDiscardedRound() throws Exception {
    try (var db=evidenceConnection(); var query=db.prepareStatement(
        "SELECT COUNT(*) FROM task_sample_discarded_frame WHERE operation_id=?")) {
      query.setString(1,prepared.path("operationId").asText());
      try (var rows=query.executeQuery()) {
        assertTrue(rows.next());
        assertEquals(0,rows.getInt(1));
        return Map.of("confirmedTailPreserved",true);
      }
    }
  }

  private Map<String,Integer> stateHeads() throws Exception {
    try (var db=evidenceConnection(); var query=db.prepareStatement("""
        SELECT unit_id,source_position FROM task_sample_state_head WHERE operation_id=?
        """)) {
      query.setString(1,prepared.path("operationId").asText());
      var heads=new HashMap<String,Integer>();
      try (var rows=query.executeQuery()) {
        while (rows.next()) heads.put(rows.getString(1),rows.getInt(2));
      }
      return heads;
    }
  }

  private void assertStatistics(JsonNode captured,String trigger,String device,String count,String max) throws Exception {
    assertEquals(1,captured.path("effects").size());
    var effect=captured.path("effects").get(0);
    var value=json.readTree(effect.path("eventPayload").asText()).path("value");
    assertEquals(device,value.at("/entityKey/data/value").asText());
    var fields=value.at("/payload/data/values");
    assertEquals(trigger,fields.at("/trigger/data/value").asText());
    assertEquals(count,fields.at("/count/data/value").asText());
    assertEquals(max,fields.at("/max/data/value").asText());
  }

  private String statisticsSamples() throws Exception {
    return statisticsSamples(List.of("10.00","7.00","15.00","12.00","22.00"));
  }

  private String statisticsSamples(List<String> values) throws Exception {
    var events=new ArrayList<Map<String,Object>>();
    for (int i=0;i<values.size();i++) {
      events.add(Map.of("eventId","e"+(i+1),"trace",Map.of(),"value",Map.of("recordKind","measurement","change","APPEND",
          "entityKey",Map.of("kind","text","data",Map.of("value",i==1 ? "D2" : "D1")),
          "eventTime",Map.of("kind","timestamp","data",Map.of("epochSeconds","1735689600","nanoAdjustment",i+1)),
          "quality",Map.of("flags",List.of("ORIGINAL_VALID"),"origins",List.of()),
          "payload",Map.of("kind","object","data",Map.of("values",Map.of("value",
              Map.of("kind","decimal","data",Map.of("value",values.get(i)))))))));
    }
    return json.writeValueAsString(Map.of("manifestId","e-stat","sourceNodeId","source","sourcePortId","out","records",events));
  }

  private Map<String,Object> runExecution(WhileRunning whileRunning) throws Exception {
    String base=requestPath()+"/sample-execution";
    String token=business.userToken();
    var gated=receipt(send(base+"/activate",token,"POST",""),200);
    assertEquals("RUNNING",gated.path("gate").path("mode").asText());
    assertEquals(2,gated.path("gate").path("revision").asInt());
    String first=base+"/positions/1", second=base+"/positions/2";
    assertEquals("SAMPLE_FRAME_PREVIOUS_REQUIRED",receipt(send(second,token,"POST",""),409).path("code").asText());
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",receipt(send(first,token,"POST",""),503).path("code").asText());
    assertEquals("ISSUED",receipt(send(first,token,"GET",""),200).path("state").asText());
    var committed=receipt(send(first,token,"POST",""),200);
    assertEquals("COMMITTED",committed.path("state").asText());
    assertEquals(1,committed.path("outputCount").asInt());
    assertEquals(committed,receipt(send(first,token,"POST",""),200));
    assertEquals("SAMPLE_FRAME_RECOVERY_REQUIRED",receipt(send(first+"/capture",token,"POST",""),409).path("code").asText());
    assertEquals(404,send(first+"/capture",token,"GET","").statusCode());
    Map<String,Object> liveProof=Map.of();
    if(whileRunning!=null) {
      assertEquals(prepared,receipt(send(requestPath(),token,"GET",""),200));
      liveProof=whileRunning.verify();
      assertEquals(prepared,receipt(send(requestPath(),token,"GET",""),200));
      assertEquals(gated,receipt(send(requestPath()+"/unit-authority",token,"GET",""),200));
      assertEquals(committed,receipt(send(first,token,"GET",""),200));
      assertEquals("ACQUIRED",referenceState(prepared,false));
    }
    assertEquals("COMMITTED",receipt(send(second,token,"POST",""),200).path("state").asText());
    assertEquals("SAMPLE_RECOVERY_PREVIOUS_REQUIRED",receipt(send(second+"/confirm",token,"POST",""),409).path("code").asText());
    restart();
    assertEquals(committed,receipt(send(first,token,"GET",""),200));
    assertEquals("RECOVERY_CONFIRMED",receipt(send(first+"/confirm",token,"POST",""),200).path("state").asText());
    assertEquals("RECOVERY_CONFIRMED",receipt(send(second+"/confirm",token,"POST",""),200).path("state").asText());
    assertEquals("SAMPLE_CAPTURE_PREVIOUS_REQUIRED",receipt(send(second+"/capture",token,"POST",""),409).path("code").asText());
    var capture=receipt(send(first+"/capture",token,"POST",""),200);
    assertCaptured(capture,"302","26.85");
    assertEquals(capture,receipt(send(first+"/capture",token,"POST",""),200));
    assertCaptured(receipt(send(second+"/capture",token,"POST",""),200),"9007199254740995","27.85");
    return Map.of("enabled",gated,"firstCommittedFrame",committed,"capture",capture,"lostWorkerResponseRecovered",true,
        "recoveryAndCaptureOrderChecked",true,"restartedBeforeRecoveryConfirmation",true,"installationWhileRunning",liveProof);
  }

  private void assertCaptured(JsonNode captured,String value,String temperature) throws Exception {
    assertEquals("CAPTURED",captured.path("frame").path("state").asText());
    assertEquals(1,captured.path("effects").size());
    assertEffectPayload(captured.path("effects").get(0),value,temperature);
  }

  private void assertEffectPayload(JsonNode effect,String value,String temperature) throws Exception {
    assertTrue(effect.path("effectId").asText().startsWith("effect-"));
    var payload=json.readTree(effect.path("eventPayload").asText()).at("/value/payload/data/values");
    assertEquals(value,payload.at("/count/data/value").asText());
    assertEquals(temperature,payload.at("/temperature/data/value").asText());
  }

  private String sample(String manifestId,String fieldKind,String count) throws Exception {
    var records=new ArrayList<>(List.of(sampleEvent("c1",fieldKind,count),sampleEvent("c2","int64","9007199254740993")));
    if (verifyIngressGapEnabled()) records.add(sampleEvent("c3","int64","302"));
    return json.writeValueAsString(Map.of("manifestId",manifestId,"sourceNodeId","source","sourcePortId","out",
        "records",records));
  }

  private Map<String,Object> sampleEvent(String id,String kind,String count) {
    return Map.of("eventId",id,"trace",Map.of(),"value",Map.of("recordKind","measurement","change","APPEND",
        "entityKey",Map.of("kind","text","data",Map.of("value","D1")),
        "eventTime",Map.of("kind","timestamp","data",Map.of("epochSeconds","1735689600","nanoAdjustment",1)),
        "quality",Map.of("flags",List.of("ORIGINAL_VALID"),"origins",List.of()),
        "payload",Map.of("kind","object","data",Map.of("values",Map.of(
            "count",Map.of("kind",kind,"data",Map.of("value",count)),
            "temperature",Map.of("kind","decimal","data",Map.of("value",switch (id) {
              case "c1" -> "300.00";
              case "c2" -> "301.00";
              case "c3" -> "302.00";
              default -> throw new IllegalArgumentException("unknown conversion sample event: "+id);
            })))))));
  }

  private void verifySampleStorage() throws Exception {
    try (var db = evidenceConnection(); var query = db.prepareStatement("""
        SELECT source_position,event_id,event_digest,event_payload
        FROM task_sample_source_record WHERE operation_id=? ORDER BY source_position
        """); var audit = db.prepareStatement("""
        SELECT COUNT(*) FROM task_run_start_audit
        WHERE space_id=? AND operation_id=? AND event_type='SAMPLE_INPUT_STAGED'
        """)) {
      String operation = prepared.path("operationId").asText();
      query.setString(1,operation);
      try (var rows = query.executeQuery()) {
        var counts = verifyIngressGapEnabled() ? List.of("300","9007199254740993","302") : List.of("300","9007199254740993");
        for (int i = 0; i<counts.size(); i++) {
          assertTrue(rows.next());
          assertEquals(i+1,rows.getInt("source_position"));
          String stored = rows.getString("event_payload");
          var item = stagedInput.path("positions").get(i);
          assertEquals("c"+(i+1),rows.getString("event_id"));
          assertEquals(item.path("eventDigest").asText(),rows.getString("event_digest"));
          assertEquals(counts.get(i),json.readTree(stored).at("/value/payload/data/values/count/data/value").asText());
        }
        assertFalse(rows.next());
      }
      audit.setString(1,business.space());
      audit.setString(2,operation);
      try (var rows = audit.executeQuery()) {
        assertTrue(rows.next());
        assertEquals(1,rows.getInt(1));
      }
    }
  }

  private void verifyAuthorityAudit() throws Exception {
    try (var db = evidenceConnection(); var query = db.prepareStatement("""
        SELECT event_type, COUNT(*) FROM task_run_start_audit
        WHERE space_id=? AND operation_id=?
          AND event_type IN ('INITIAL_UNIT_AUTHORITY_ARMED','INITIAL_UNIT_AUTHORITY_REVOKED')
        GROUP BY event_type
        """)) {
      query.setString(1,business.space());
      query.setString(2,prepared.path("operationId").asText());
      var totals = new HashMap<String,Integer>();
      try (var records = query.executeQuery()) {
        while (records.next()) totals.put(records.getString(1),records.getInt(2));
      }
      assertEquals(Map.of("INITIAL_UNIT_AUTHORITY_ARMED",1,"INITIAL_UNIT_AUTHORITY_REVOKED",1),totals);
    }
  }

  private String referenceState(JsonNode receipt, boolean released) throws Exception {
    return referenceState(business.space(),receipt,released);
  }

  private String referenceState(String space,JsonNode receipt,boolean released) throws Exception {
    try (var db = evidenceConnection(); var query = db.prepareStatement("""
        SELECT link.state, held.state, r.run_spec_fingerprint, r.plan_payload
        FROM task_run_start r
        JOIN task_run_package_reference link ON link.operation_id=r.operation_id
        JOIN package_run_reference held ON held.reference_id=link.reference_id AND held.space_id=r.space_id
        WHERE r.space_id=? AND r.operation_id=? AND held.run_id=r.run_id
          AND held.validation_attempt_id=link.validation_attempt_id
        """)) {
      query.setString(1,space);
      query.setString(2,receipt.path("operationId").asText());
      try (var rows = query.executeQuery()) {
        assertTrue(rows.next());
        String state = rows.getString(1);
        assertEquals(released ? "RELEASED" : "ACTIVE",rows.getString(2));
        assertEquals(receipt.path("runSpecFingerprint").asText(),rows.getString(3));
        assertFalse(rows.getString(4).isBlank());
        assertFalse(rows.next());
        return state;
      }
    }
  }

  private void restart() throws Exception {
    if (control!=null) stop(control);
    control = start("control-service",root,evidence,settings,trustAuditIndex ? auditIndex.trustOptions() : List.of());
    owned.add(control);
    awaitHttp(http,origin,control);
  }

  private String base() { return origin + "/api/control/spaces/" + business.space() + "/sample-starts"; }
  private String requestPath() { return base() + "/" + requestId; }

  private static HttpRequest request(String address,String token,String method,String body) {
    return HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(75)).header("Authorization","Bearer " + token)
        .header("Content-Type","application/json")
        .method(method,body.isEmpty() ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
  }

  private HttpResponse<String> send(String address,String token,String method,String body) throws Exception {
    return http.send(request(address,token,method,body),HttpResponse.BodyHandlers.ofString());
  }

  private JsonNode readAfterRestart(String address,String token) throws Exception {
    var result=send(address,token,"GET","");
    if (result.statusCode()==503 && "START_RESULT_UNKNOWN".equals(json.readTree(result.body()).path("code").asText())) {
      // 重启后的首次 JDBC 查询可能结果未知。只重读一次同一身份，业务断言仍由调用方校验。
      System.out.println("Original receipt read returned START_RESULT_UNKNOWN; retrying the same GET once");
      result=send(address,token,"GET","");
    }
    return receipt(result,200);
  }

  private JsonNode receipt(HttpResponse<String> response,int status) {
    var body = json.readTree(response.body());
    assertEquals(status,response.statusCode(),() -> "control response " + body.path("code").asText());
    return body;
  }

  @Override public void close() {
    proxy.stop(0);
    if (worker!=null) worker.close();
  }
}
