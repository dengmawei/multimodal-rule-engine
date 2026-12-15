package io.gewu.platform.verification;

import static io.gewu.platform.verification.PeriodApplicationsIT.*;
import static io.gewu.platform.verification.PreviewApplicationsIT.*;
import static io.gewu.platform.verification.GraphPlanningApplicationsIT.Browser;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.plan.DebugFixture;
import io.gewu.platform.plan.DebugFixture.Kind;
import io.gewu.platform.plan.DebugFixture.Step;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 固定包经正式安装、图保存、授权和 Worker 运行。外部维表只允许查询测试数据集。 */
class StrictAsyncApplicationsIT {
  private final PeriodApplicationsIT app = new PeriodApplicationsIT();
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String REVISION = "asset-2026-12";
  private static final String CONFIG = "{\"dimensionRevision\":\"asset-2026-12\",\"auditAfterLookup\":true}";
  private static final List<String> TYPES = List.of("lookup-measurement-source","device-area-lookup","lookup-area-capture");
  private boolean migrateInFlight;

  @Test @Timeout(value=12,unit=TimeUnit.MINUTES)
  void installedLookupAllowsControlledStepsAndVerifiesItsConfigurationPage() throws Exception {
    verifyLookup(false,false);
  }

  @Test @Timeout(value=12,unit=TimeUnit.MINUTES)
  void admittedLookupAndWatermarkFinishWithoutAnotherClientCommand() throws Exception {
    verifyLookup(true,false);
  }

  @Test @Timeout(value=15,unit=TimeUnit.MINUTES)
  void movesInFlightLookupAndRejectsOldWorkerCompletion() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("wp16.strict-migration"));
    migrateInFlight = true;
    verifyLookup(false, false);
  }

  @Test @Timeout(value=15,unit=TimeUnit.MINUTES)
  void isolatedDebugLookupUsesFrozenClockAndChromeCancelsInFlightWithoutExternalRead() throws Exception {
    verifyLookup(true,true);
  }

  private void verifyLookup(boolean automatic,boolean debug) throws Exception {
    verifyLookup(automatic,debug,false);
  }

  void verifyIsolatedNode() throws Exception {
    verifyLookup(true,true,true);
  }

  private void verifyLookup(boolean automatic,boolean debug,boolean nodeSample) throws Exception {
    String fixtureId = UUID.randomUUID().toString();
    Path privateRoot = Files.createTempDirectory("gewu-lookup-it-");
    Path evidence = Files.createDirectories(SourcePolicy.root().resolve(
        (migrateInFlight ? "evidence/wp16/strict-migration-" : nodeSample ? "evidence/wp15/node-application-"
            : debug ? "evidence/wp15/strict-application-" : "evidence/wp14/application-") + fixtureId));
    Path dist = Path.of(System.getProperty("wp14.packages",
        SourcePolicy.root().resolve("operator-examples/device-area-lookup/target").toString()));
    var children = new ArrayList<Process>();
    var facts = new LinkedHashMap<String,Object>();
    facts.put("automatic",automatic);
    var protocols = new TreeMap<String,String>();
    for (String service : List.of("control-service","worker-service")) {
      var jar = serviceArtifact(service);
      try (var zip = new java.util.zip.ZipFile(jar.toFile())) {
        var protocol = zip.getEntry("BOOT-INF/lib/execution-plan-0.1.0-SNAPSHOT.jar");
        assertNotNull(protocol,"候选服务缺少执行协议");
        try (var input = zip.getInputStream(protocol)) {
          protocols.put(service,io.gewu.platform.contracts.PackageDigest.ofBytes(input.readAllBytes()).value());
        }
      }
    }
    Files.writeString(evidence.resolve("service-protocols.json"),JSON.writeValueAsString(protocols));
    assertEquals(protocols.get("control-service"),protocols.get("worker-service"),"四服务验收需要同批协议制品");
    var packages = new ArrayList<B1InstallationScenario>();
    for (var type : TYPES) {
      var directory = Files.createDirectory(evidence.resolve(type));
      byte[] material = Files.readAllBytes(dist.resolve(type + ".zip"));
      if (packages.isEmpty()) packages.add(new B1InstallationScenario(privateRoot,directory,fixtureId,material));
      else packages.add(packages.get(0).trustReplacement(directory,material,
          packages.stream().map(B1InstallationScenario::digest).collect(java.util.stream.Collectors.toSet())));
    }
    var source = packages.get(0);
    var probe=debug ? new DebugApplicationProbe() : null;
    packages.forEach(B1InstallationScenario::allowRepeatOfUnknownReads);
    source.enableRunControl();
    source.enableRunObservation();
    if (debug) { DebugApplicationProbe.migrate(); source.enableDebug(); }
    String otherDebugger = debug ? source.addAccount("another-debugger",false,"READ,DEBUG_RUN,SAMPLE_RESULT_READ") : null;
    String controlAccount = source.addAccount("control-runtime",true,"DELEGATE,RUN_CONTROL");
    String workerAccount = source.addAccount("lookup-worker",true,"RUN_MATERIAL_READ");
    String bridge = UUID.randomUUID().toString();
    String workerToken = UUID.randomUUID().toString();
    var http = HttpClient.newHttpClient();
    var calls = new AtomicInteger();
    var totalReads = new AtomicInteger();
    var arrived = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var d7Replied = new CountDownLatch(1);
    var releaseOldOwner = new CountDownLatch(1);
    var target = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    var targetThreads = Executors.newFixedThreadPool(3);
    target.setExecutor(targetThreads);
    target.createContext("/areas/" + REVISION + "/", exchange -> {
      totalReads.incrementAndGet();
      try (exchange) {
        var path = exchange.getRequestURI().getRawPath();
        if (!exchange.getRequestMethod().equals("GET") || !(path.endsWith("/D42") || path.endsWith("/D7"))) {
          exchange.sendResponseHeaders(404,-1); return;
        }
        boolean firstDevice = path.endsWith("/D42");
        int deviceAttempt = firstDevice ? calls.incrementAndGet() : 0;
        if (firstDevice) arrived.countDown();
        try {
          // D42 必须等 D7 已完成外部读取。D7 等测试观察到 D42 的 W 确实仍在排队才可返回。
          var permit = firstDevice ? migrateInFlight && deviceAttempt == 1 ? releaseOldOwner : d7Replied : release;
          if (!permit.await(28,TimeUnit.SECONDS)) { exchange.sendResponseHeaders(504,-1); return; }
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
        var body = JSON.writeValueAsBytes(Map.of("area",path.endsWith("/D42") ? "装配区" : "检验区"));
        exchange.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
        exchange.sendResponseHeaders(200,body.length);
        exchange.getResponseBody().write(body);
        exchange.getResponseBody().close();
        if (!firstDevice) d7Replied.countDown();
      }
    });
    target.start();
    try {
      if (migrateInFlight) {
        PeriodApplicationsIT.applyCalendarMigration("task_stage_replica", "V037__task_stage_replica.sql");
        PeriodApplicationsIT.applyCalendarMigration("task_unit_migration", "V038__task_unit_migration.sql");
        PeriodApplicationsIT.applyCalendarMigration("task_time_position_completion", "V039__task_time_position_completion.sql");
      }
      var packageConfig = packageSettings(privateRoot,source);
      var ws = workbenchSettings(privateRoot,source,packages.get(1),bridge,"sample-out",null);
      Browser browser = null;
      if (debug) probe.configureWorkbench(ws);
      if (nodeSample) ws.setProperty("gewu.graph-workbench.planning-budget-millis","75000");
      if (debug || !automatic && Boolean.getBoolean("wp14.browser")) {
        int managementPort = port(), pluginPort = port();
        while (pluginPort == managementPort) pluginPort = port();
        browser = new Browser(managementPort,pluginPort,"http://localhost:"+managementPort,
            "http://127.0.0.1:"+pluginPort,null,Files.createDirectory(privateRoot.resolve("nginx")),required("t09.nginx"));
        GraphPlanningApplicationsIT.configurePreview(privateRoot,browser,source,packageConfig,ws);
      }
      var pkg = app.startApp("package-service",privateRoot,evidence,packageConfig,children);
      ws.setProperty("gewu.t02.proxy-file",save(privateRoot.resolve("proxy.properties"),
          properties("package-service-url",pkg,"service-bearer",source.serviceToken())).toString());
      var bindings = new ArrayList<Map<String,Object>>();
      for (int index = 0; index < TYPES.size(); index++) {
        var item = new LinkedHashMap<String,Object>();
        item.put("spaceId",source.space()); item.put("packageDigest",packages.get(index).digest());
        item.put("configJson",index == 1 ? CONFIG : "{}");
        item.put("role",List.of("SOURCE","OPERATOR","SINK").get(index));
        if (index != 1) {
          item.put("connectorProfile",index == 0 ? "sample-in" : "sample-out");
          item.put("connectorDescriptorDigest",packages.get(index).digest());
        }
        bindings.add(item);
      }
      var graphProfile = Map.of("profile","device-area","time",List.of("event-time"),
          "ordering",List.of("ordered","unordered"),"publication",List.of("append"),"resourceClasses",List.of("default"),
          "exchange",Map.of("KEY_BY",List.of("ordered"),"REBALANCE",List.of("unordered")),
          "keyEncodings",List.of("device-key"),"asyncModes",List.of("NONE","STRICT"),
          "lookupProviders",List.of(Map.of("spaceId",source.space(),"dimensionRevision",REVISION)),"bindings",bindings);
      Files.writeString(Path.of(ws.getProperty("gewu.graph-workbench.profile-file")),JSON.writeValueAsString(graphProfile));
      var wb = app.startApp("workbench-service",privateRoot,evidence,ws,children);
      var nodes = new ArrayList<Map<String,String>>();
      for (int i=0; i<packages.size(); i++) {
        var fixture = packages.get(i);
        var installation = new LinkedHashMap<String,Object>();
        fixture.install(http,wb,installation);
        fixture.verifyPersistentFacts(installation);
        facts.put(TYPES.get(i),installation);
        nodes.add(node(TYPES.get(i),fixture.digest(),"gewu.industrial." + TYPES.get(i),app.generation(pkg,fixture),i==1?CONFIG:"{}"));
      }
      String user = source.userToken();
      String graphs = graphPath(wb,source);
      String graph = app.call("POST",graphs,user,Map.of("requestId",fixtureId,"title","设备归属区域查询"),201)
          .required("graphId").asText();
      var body = Map.of("nodes",nodes,"edges",List.of(edge("in",TYPES.get(0),TYPES.get(1)),
          edge("out",TYPES.get(1),TYPES.get(2))),"terminals",List.of());
      app.saveGraph(graphs+"/"+graph,user,facts,Map.of("saveId",fixtureId,"expectedRevision","0",
          "title","设备归属区域查询","graphJson",JSON.writeValueAsString(body),"editorStateJson","{}"),nodeSample);
      var saved = app.call("GET",graphs+"/"+graph,user,null,200);
      facts.put("graphId",graph);
      facts.put("analysis",saved.path("analysis"));
      assertEquals("VALID",saved.at("/analysis/status").asText(),saved.at("/analysis/diagnostics")::toString);
      var execution = new GraphPlanningApplicationsIT()
          .readStoredAnalysis(graph,saved.required("revision").asText()).required("execution");
      Files.writeString(evidence.resolve("frozen-plan.json"),execution.required("payload").asText(),StandardCharsets.UTF_8);
      facts.put("frozenPayloadDigest",execution.required("payloadDigest").asText());
      if (browser != null && !debug) verifyPackagePage(browser,source,graph,pkg,wb,privateRoot,evidence);
      String plan = saved.at("/analysis/plan/planFingerprint").asText();
      var profile = Files.writeString(privateRoot.resolve("execution.json"),JSON.writeValueAsString(Map.of(
          "finiteSources",List.of(Map.of("profile",wire("sample-in"),"descriptorDigest",wire(source.digest()))),
          "captureSinks",List.of(Map.of("profile",wire("sample-out"),"descriptorDigest",wire(packages.get(2).digest()))),
          "timeProfiles",List.of(wire("event-time")),"orderingProfiles",List.of(wire("ordered"),wire("unordered")),
          "publicationProfiles",List.of(wire("append")),"resourceClasses",List.of(wire("default")))));
      var worker = workerSettings(privateRoot,pkg,workerAccount,workerToken,Files.createDirectory(privateRoot.resolve("worker")),profile);
      worker.setProperty("gewu.strict-async.enabled","true");
      worker.setProperty("gewu.strict-async.device-area-origin","http://127.0.0.1:"+target.getAddress().getPort());
      var workerUrl = app.startApp("worker-service",privateRoot,evidence,worker,children);
      var control = controlSettings(privateRoot,pkg,wb,workerUrl,bridge,controlAccount,workerToken,profile,null);
      control.setProperty("gewu.strict-async.enabled","true");
      if (migrateInFlight) {
        var secondaryRoot = Files.createDirectory(privateRoot.resolve("secondary-worker"));
        var secondary = workerSettings(secondaryRoot, pkg, workerAccount, workerToken,
            Files.createDirectory(secondaryRoot.resolve("workspace")), profile);
        Path workerFile = Path.of(secondary.getProperty("gewu.worker-preparation.runtime-file"));
        var environment = new Properties();
        try (var reader = Files.newBufferedReader(workerFile)) { environment.load(reader); }
        environment.setProperty("worker.id", "lookup-worker-b");
        save(workerFile, environment);
        secondary.setProperty("gewu.strict-async.enabled", "true");
        secondary.setProperty("gewu.strict-async.device-area-origin", "http://127.0.0.1:" + target.getAddress().getPort());
        String secondWorker = app.startApp("worker-service", secondaryRoot, Files.createDirectory(evidence.resolve("worker-b")),
            secondary, children);
        control.setProperty("gewu.stage-placement.enabled", "true");
        control.setProperty("gewu.stage-placement.worker-origins[lookup-worker-b]", secondWorker);
      }
      if (debug) probe.configureControl(control);
      // 让本例关注跨 Unit 并发；物理超时、逻辑超时及重试另有故障用例核对。
      control.setProperty("gewu.strict-async.attempt-millis", migrateInFlight ? "25000" : "45000");
      control.setProperty("gewu.strict-async.timeout-millis","100000");
      control.setProperty("gewu.strict-async.auto-advance",Boolean.toString(automatic));
      control.setProperty("gewu.strict-async.dispatch-group","lookup-"+fixtureId);
      Path controlFile = Path.of(control.getProperty("gewu.run-start.runtime-file"));
      var runtime = new Properties();
      try (var reader = Files.newBufferedReader(controlFile)) {runtime.load(reader);}
      runtime.setProperty("sample.result-fields","entityKey,eventTime,quality,recordKind,payload.area,payload.status,payload.dimensionRevision,payload.inputEventId");
      save(controlFile,runtime);
      var ctrl = app.startApp("control-service",privateRoot,evidence,control,children);
      if (debug) {
        if (nodeSample) {
          NodeSampleApplicationsIT.verify(app,source,otherDebugger,graph,nodes.get(1),browser,pkg,wb,privateRoot,evidence,facts);
        } else {
          verifyDebug(source,otherDebugger,browser,graph,saved.required("revision").asText(),plan,pkg,wb,ctrl,privateRoot,evidence,facts);
        }
        facts.put("externalResourceRequests",totalReads.get());
        assertEquals(0,totalReads.get(),"调试期间不能访问真实维表");
        return;
      }
      var starts = ctrl+"/api/control/spaces/"+source.space()+"/sample-starts";
      var run = app.call("POST",starts,user,Map.of("requestId",fixtureId,"taskId","lookup-"+fixtureId,"graphId",graph,
          "graphRevision",saved.required("revision").asText(),"planFingerprint",plan),202);
      facts.put("runScope",run.required("runScope").asText()); facts.put("operationId",run.required("operationId").asText());
      String base = starts+"/"+fixtureId;
      for (String action : List.of("/prepare","/worker-preparation","/unit-authority","/strict-async/activate"))
        app.call("POST",base+action,user,null,200);
      var api = base+"/strict-async/records";
      String migrationPlacement = null;
      if (migrateInFlight) {
        var compiled = io.gewu.platform.plan.ExecutionPlanCodec.read(new io.gewu.platform.plan.ExecutionPlanCodec.Frozen(
            new io.gewu.platform.contracts.PackageDigest(execution.required("payloadDigest").asText()),
            execution.required("payload").asText()));
        var stage = io.gewu.platform.plan.StrictAsyncPlan.verify(compiled).stage().stageId().value();
        migrationPlacement = base + "/stages/" + stage + "/replicas/lookup-secondary";
        var replica = app.call("POST", migrationPlacement, user, Map.of("workerId", "lookup-worker-b"), 200);
        assertEquals("READY", replica.path("state").asText());
        facts.put("strictStageReplica", replica);
      }
      // 样本构造器接收相对起点的毫秒数；控制 API 的 W 使用 Unix 毫秒。
      long watermarkMillis = time(2500).instant().toEpochMilli();
      for (String id : List.of("D42","D7")) {
        app.call("POST",api,user,Map.of("deliveryId",id,"event",event("input-"+id,id,1000,BigDecimal.ONE,"GOOD")),200);
      }
      if (migrateInFlight) {
        verifyInFlightMigration(base, api, user, arrived, release, releaseOldOwner, calls, facts);
      } else {
        var pool = Executors.newFixedThreadPool(2);
        try {
          var original = pool.submit(() -> finishRecord(api, "D42", user, automatic));
          var independent = pool.submit(() -> finishRecord(api, "D7", user, automatic));
          assertTrue(arrived.await(20, TimeUnit.SECONDS), "执行器未到达外部维表");
          app.call("POST", base + "/strict-async/markers", user, Map.of("deliveryId", "after-D42",
              "deviceId", "D42", "kind", "WATERMARK", "position", watermarkMillis), 200);
          var waiting = automatic ? app.call("GET", api + "/after-D42", user, null, 200)
              : app.call("POST", api + "/after-D42/next", user, null, 200);
          assertEquals("MARK_WAIT", waiting.required("phase").asText());
          release.countDown();
          var d7 = independent.get(60, TimeUnit.SECONDS);
          var d42 = original.get(60, TimeUnit.SECONDS);
          facts.put("D7-completed", d7);
          facts.put("D42-completed", d42);
          assertEquals("PROTECTED_END", d7.required("phase").asText());
          assertEquals("SUCCESS", d7.required("outcome").asText());
          assertEquals("PROTECTED_END", d42.required("phase").asText());
          assertEquals("SUCCESS", d42.required("outcome").asText());
        } finally {
          release.countDown();
          d7Replied.countDown();
          pool.shutdownNow();
        }
      }
      var results = app.call("GET",api+"/D42/results",user,null,200);
      assertEquals(1,results.required("events").size());
      var output = JSON.readTree(results.required("events").get(0).asText());
      assertEquals("D42",output.at("/value/entityKey/data/value").asText());
      assertEquals(time(1000).epochSeconds(),output.at("/value/eventTime/data/epochSeconds").asLong());
      assertEquals(0,output.at("/value/eventTime/data/nanoAdjustment").asInt());
      assertEquals("GOOD",output.at("/value/quality/flags/0").asText());
      var payload = output.at("/value/payload/data/values");
      assertEquals("装配区",payload.at("/area/data/value").asText());
      assertEquals("SUCCESS",payload.at("/status/data/value").asText());
      assertEquals(REVISION,payload.at("/dimensionRevision/data/value").asText());
      assertEquals("input-D42",payload.at("/inputEventId/data/value").asText());
      assertEquals(migrateInFlight ? 2 : 1,calls.get());
      facts.put("captured",results); facts.put("externalCallsD42",calls.get());
      facts.put("D7ReadReturnedBeforeD42Reply",true);
      var other = app.call("GET",api+"/D7/results",user,null,200).required("events");
      assertEquals(1,other.size());
      assertEquals("检验区",JSON.readTree(other.get(0).asText()).at("/value/payload/data/values/area/data/value").asText());
      for (String device : List.of("D42","D7")) {
        long completedSequence = app.call("GET",api+"/"+device,user,null,200).required("recordStateSeq").asLong();
        if (device.equals("D7")) app.call("POST",base+"/strict-async/markers",user,
            Map.of("deliveryId","after-D7","deviceId","D7","kind","WATERMARK","position",watermarkMillis),200);
        var published = finishRecord(api,"after-"+device,user,automatic);
        assertEquals("MARK_PROTECTED",published.required("phase").asText());
        assertEquals(watermarkMillis,published.at("/publishedMarker/position").asLong());
        // 自动调度可先于观察者。按本条 C 的固定序号、真实 timer 回执与本条 W 的固定序号核对。
        var timers = published.required("timerFrames");
        assertEquals(1,timers.size());
        assertEquals("lookup-audit",timers.get(0).required("name").asText());
        assertEquals(completedSequence+1,timers.get(0).required("stateSeq").asLong());
        assertEquals(completedSequence+2,published.required("recordStateSeq").asLong());
        facts.put("watermark-"+device,published);
      }
      var end = app.call("POST",base+"/strict-async/finish",user,null,200);
      assertEquals("COMPLETED",end.required("phase").asText(),end.toString());
      if (migrateInFlight) {
        assertEquals("CLOSED", app.call("GET", migrationPlacement, user, null, 200).path("state").asText());
      }
      facts.put("finish",end);
    } finally {
      release.countDown(); d7Replied.countDown(); releaseOldOwner.countDown(); target.stop(0); targetThreads.shutdownNow();
      Collections.reverse(children);
      try {for (var child : children) stop(child);}
      finally {Files.writeString(evidence.resolve("facts.json"),JSON.writeValueAsString(facts),StandardCharsets.UTF_8);}
    }
  }

  private void verifyInFlightMigration(String base, String api, String user, CountDownLatch arrived,
      CountDownLatch releaseOther, CountDownLatch releaseOld, AtomicInteger calls, Map<String,Object> facts) throws Exception {
    app.call("POST", api + "/D42/next", user, null, 200);
    var ready = app.call("POST", api + "/D42/next", user, null, 200);
    assertEquals("READY", ready.path("phase").asText());
    var pool = Executors.newSingleThreadExecutor();
    try {
      var oldCall = pool.submit(() -> app.call("POST", api + "/D42/next", user, null, 409));
      assertTrue(arrived.await(20, TimeUnit.SECONDS), "缺少原 Worker 的真实外部请求");
      var inFlight = app.call("GET", api + "/D42", user, null, 200);
      assertEquals("IN_FLIGHT", inFlight.path("phase").asText());
      var placement = (JsonNode) facts.get("strictStageReplica");
      String migration = base + "/unit-migrations/" + UUID.randomUUID();
      app.call("POST", migration, user, Map.of("stageId", placement.required("stageId").asText(),
          "unitId", inFlight.required("unitId").asText(), "targetPlacementId", "lookup-secondary", "expectedOwnerEpoch", 1), 200);
      app.call("POST", migration + "/copy", user, null, 200);
      var freeze = app.call("POST", migration + "/freeze", user, null, 200);
      assertEquals("FROZEN", freeze.path("state").asText());
      releaseOther.countDown();
      var unaffected = finishRecord(api, "D7", user, false);
      assertEquals("SUCCESS", unaffected.path("outcome").asText());
      assertEquals(1, calls.get(), "冻结期间不能重新发起 D42 的外部调用");
      var moved = app.call("POST", migration + "/switch", user, null, 200);
      assertEquals("SWITCHED", moved.path("state").asText());
      releaseOld.countDown();
      var late = oldCall.get(35, TimeUnit.SECONDS);
      assertEquals("STRICT_ASYNC_OWNER_STALE", late.path("code").asText());
      var finished = finishRecord(api, "D42", user, false);
      assertEquals(inFlight.path("requestId"), finished.path("requestId"));
      assertNotEquals(inFlight.path("attemptId"), finished.path("attemptId"));
      assertEquals("SUCCESS", finished.path("outcome").asText());
      facts.put("D42BeforeHandoff", inFlight);
      facts.put("D42Frozen", freeze);
      facts.put("D42Moved", moved);
      facts.put("D42AfterHandoff", finished);
      facts.put("D7CompletedDuringFreeze", unaffected);
      facts.put("lateCompletionHttpStatus", 409);
      facts.put("lateCompletionCode", late.path("code").asText());
      app.call("POST", base + "/strict-async/markers", user, Map.of("deliveryId", "after-D42", "deviceId", "D42",
          "kind", "WATERMARK", "position", time(2500).instant().toEpochMilli()), 200);
    } finally {
      releaseOther.countDown();
      releaseOld.countDown();
      pool.shutdownNow();
    }
  }

  private void verifyDebug(B1InstallationScenario source,String user,Browser browser,String graph,String revision,String plan,String pkg,String wb,String ctrl,
      Path privateRoot,Path evidence,Map<String,Object> facts) throws Exception {
    var data=new Step("reading",Kind.DATA,"devices",event("debug-reading","D42",1000,BigDecimal.ONE,"GOOD"),null,null,null);
    String tagged=new io.gewu.platform.json.PublicValueJsonCodec().encodeTagged(new io.gewu.platform.contracts.PublicValue.TextValue("模拟装配区"));
    var fixture=new DebugFixture(List.of("devices"),0,time(5000).instant().toEpochMilli(),0L,List.of(data,
        new Step("clock",Kind.ADVANCE_PROCESSING_TIME,null,null,500L,"reading",null),
        new Step("area",Kind.RELEASE_MOCK_RESPONSE,null,null,null,"reading","模拟装配区"),
        new Step("watermark",Kind.WATERMARK,"devices",null,time(2500).instant().toEpochMilli(),null,null),
        new Step("end",Kind.INPUT_END,"devices",null,null,null,null)),
        List.of(new DebugFixture.Expected("device-area-result","D42","area",tagged,1)),10);
    String url=wb+"/api/workbench/spaces/"+source.space();
    String request=UUID.randomUUID().toString();
    var spec=Map.of("graphId",graph,"graphRevision",revision,"planFingerprint",plan,"fixture",fixture);
    Files.writeString(evidence.resolve("fixture.json"),JSON.writeValueAsString(fixture));
    var session=app.call("POST",url+"/debug-requests/"+request,user,spec,200);
    String base=url+"/debug-sessions/"+session.required("sessionId").asText();
    assertEquals(fixture.digest().value(),session.required("fixtureDigest").asText());
    var receipts=new ArrayList<JsonNode>();
    for (int command=0;command<20 && !"COMPLETED".equals(session.required("phase").asText());command++) {
      var action=Map.of("commandId",UUID.randomUUID().toString(),"expectedVersion",session.required("version").asLong());
      session=app.call("POST",base+"/advance",user,action,200);
      assertEquals(session,app.call("POST",base+"/advance",user,action,200));
      receipts.add(session);
      if (session.required("driverCursor").asInt()==1) {
        var held=debugEvidence(session.required("operationId").asText());
        assertEquals(List.of("IN_FLIGHT"),held.get("inputPhase"));
        assertEquals(List.of("OPERATORS_PREPARED"),held.get("worker"));
        facts.put("beforeClockAndRelease",held);
      }
    }
    facts.put("confirmedSteps",receipts);
    assertEquals("COMPLETED",session.required("phase").asText());
    assertEquals("RELEASED",session.required("releaseState").asText());
    var report=app.call("GET",base+"/report",user,null,200);
    facts.put("fixedResponseReport",report);
    assertEquals(1,report.required("totalEffects").asInt());
    assertEquals("PASSED",report.required("assertionStatus").asText());
    var success=debugEvidence(session.required("operationId").asText());
    assertEquals(List.of("SUCCESS"),success.get("outcome"));
    assertEquals(List.of("CONFIRMED"),success.get("timer"));
    assertEquals(List.of("CLOSED"),success.get("worker"));
    assertEquals(List.of("RELEASED","RELEASED","RELEASED"),success.get("packageReferences"));
    facts.put("fixedResponseRuntime",success);

    var pending=new DebugFixture(fixture.partitions(),fixture.rangeStartMillis(),fixture.rangeEndMillis(),0L,
        List.of(data),List.of(),10);
    var privateConfig=privateRoot.resolve("debug-browser.json");
    var browserFacts=evidence.resolve("browser-facts.json");
    var proxy=new CatalogLifecycleNginxIT().startNginx(browser.nginxBinary(),browser.nginxPrefix(),browser.managementPort(),
        browser.pluginPort(),java.net.URI.create(wb).getPort(),java.net.URI.create(pkg).getPort(),browser.pluginOrigin());
    try {
      awaitHttp(HttpClient.newHttpClient(),browser.managementOrigin(),proxy);
      Files.writeString(privateConfig,JSON.writeValueAsString(Map.of("managementOrigin",browser.managementOrigin(),
          "spaceId",source.space(),"userToken",source.userToken(),"graphId",graph,"graphRevision",revision,"fixture",pending,
          "evidenceFile",browserFacts.toString(),"actions",List.of(Map.of("untilCursor",1,"maxAdvances",12),
              "advance",Map.of("untilPhase","CANCELLED","action","cancel","maxAdvances",12)),
          "expectedReport",Map.of("execution","CANCELLED","totalEffects",1,"captureCompleteness","PARTIAL"))));
      var ui=SourcePolicy.root().resolve("workbench-ui");
      var chrome=new ProcessBuilder(required("t07.node"),ui.resolve("tests/acceptance/debug-nginx-runner.mjs").toString(),
          privateConfig.toString()).directory(ui.toFile()).redirectErrorStream(true)
          .redirectOutput(evidence.resolve("browser.log").toFile()).start();
      try { assertTrue(chrome.waitFor(160,TimeUnit.SECONDS)); assertEquals(0,chrome.exitValue(),"核对 browser.log"); }
      finally { stop(chrome); }
    } finally {
      Files.deleteIfExists(privateConfig);
      CatalogLifecycleNginxIT.stopNginx(proxy,browser.nginxBinary(),browser.nginxPrefix(),privateRoot);
    }
    var browserResult=JSON.readTree(Files.readString(browserFacts));
    assertTrue(browserResult.required("complete").asBoolean());
    assertTrue(browserResult.required("phases").valueStream().anyMatch(v->"WAITING".equals(v.path("phase").asText())
        && "HELD".equals(v.path("releaseState").asText())));
    var cancelled=app.call("GET",url+"/debug-sessions/"+browserResult.required("sessionId").asText(),source.userToken(),null,200);
    assertEquals("RELEASED",cancelled.required("releaseState").asText());
    assertNotEquals(session.required("runScope"),cancelled.required("runScope"));
    var after=debugEvidence(cancelled.required("operationId").asText());
    assertEquals(List.of("CANCELLED"),after.get("outcome"));
    assertEquals(List.of("0"),after.get("clockMillis"));
    assertEquals(List.of("CLOSED"),after.get("worker"));
    assertEquals(List.of("CLOSED","CLOSED","CLOSED"),after.get("references"));
    assertEquals(List.of("RELEASED","RELEASED","RELEASED"),after.get("packageReferences"));
    facts.put("cancelledRuntime",after);
    verifyFreshAfterDebug(source,user,graph,revision,plan,ctrl,base,report,success,facts);
  }

  /** 从相同已保存修订重新申请独立运行。准备材料后即可验证释放，测试期间没有正式业务输入。 */
  private void verifyFreshAfterDebug(B1InstallationScenario source,String debugger,String graph,String revision,String plan,
      String control,String debugSession,JsonNode originalReport,Map<String,List<String>> debugRun,Map<String,Object> facts)
      throws Exception {
    String request=UUID.randomUUID().toString(),task="formal-"+UUID.randomUUID();
    String starts=control+"/api/control/spaces/"+source.space()+"/sample-starts";
    var command=Map.of("requestId",request,"taskId",task,"graphId",graph,"graphRevision",revision,"planFingerprint",plan);
    var denied=app.call("POST",starts+"/fresh",debugger,command,403);
    String operator=source.userToken();
    app.call("GET",starts+"/"+request,operator,null,404);

    var fresh=app.call("POST",starts+"/fresh",operator,command,202);
    var replay=app.call("POST",starts+"/fresh",operator,command,202);
    assertEquals(fresh,replay);
    assertEquals(graph,fresh.required("graphId").asText());
    assertEquals(revision,fresh.required("graphRevision").asText());
    assertEquals(task,fresh.required("taskId").asText());
    assertEquals(request,fresh.required("requestId").asText());
    assertNotEquals(originalReport.at("/session/operationId"),fresh.required("operationId"));
    assertNotEquals(originalReport.at("/session/runScope"),fresh.required("runScope"));
    assertNotEquals(debugRun.get("runId").get(0),fresh.required("runId").asText());
    assertNotEquals(debugRun.get("taskId").get(0),task);
    assertNotEquals(debugRun.get("requestId").get(0),request);

    String formal=starts+"/"+request;
    assertEquals(fresh,app.call("GET",formal,operator,null,200));
    var prepared=app.call("POST",formal+"/prepare",operator,null,200);
    assertEquals("PREPARED",prepared.required("phase").asText());
    app.call("POST",formal+"/worker-preparation",operator,null,200);
    var retained=debugEvidence(fresh.required("operationId").asText());
    assertEquals(List.of(plan),retained.get("planFingerprint"));
    assertEquals(debugRun.get("planPayloadDigest"),retained.get("planPayloadDigest"));
    assertEquals(debugRun.get("runSpecFingerprint"),List.of(prepared.required("runSpecFingerprint").asText()));
    assertEquals(List.of("ACTIVE","ACTIVE","ACTIVE"),retained.get("packageReferences"));
    assertEquals(List.of(),retained.get("clockMillis"));

    var cancelled=app.call("POST",formal+"/cancel",operator,null,200);
    assertEquals("ABORTED",cancelled.required("phase").asText());
    assertEquals(cancelled,app.call("GET",formal,operator,null,200));
    var released=debugEvidence(fresh.required("operationId").asText());
    assertEquals(List.of("CLOSED"),released.get("worker"));
    assertEquals(List.of("CLOSED","CLOSED","CLOSED"),released.get("references"));
    assertEquals(List.of("RELEASED","RELEASED","RELEASED"),released.get("packageReferences"));
    assertEquals(originalReport,app.call("GET",debugSession+"/report",debugger,null,200));
    facts.put("independentFresh",Map.of("debugAccountDenied",denied,"accepted",fresh,"retried",replay,
        "prepared",prepared,"retained",retained,"cancelled",cancelled,"released",released,
        "priorReportUnchanged",true));
  }

  private static Map<String,List<String>> debugEvidence(String operation) throws Exception {
    var evidence=new LinkedHashMap<String,List<String>>();
    try (var db=evidenceConnection()) {
      var queries=Map.of("inputPhase","SELECT phase FROM task_strict_async_operation WHERE operation_id=? AND delivery_id='reading'",
          "outcome","SELECT outcome_status FROM task_strict_async_operation WHERE operation_id=? AND outcome_status IS NOT NULL",
          "clockMillis","SELECT clock_millis FROM task_debug_business_clock WHERE operation_id=?",
          "timer","SELECT phase FROM task_strict_async_timer WHERE operation_id=?",
          "worker","SELECT state FROM task_worker_preparation WHERE operation_id=?",
          "references","SELECT state FROM task_run_package_reference WHERE operation_id=? ORDER BY digest");
      for (var query:queries.entrySet()) {
        try (var statement=db.prepareStatement(query.getValue())) {
          statement.setString(1,operation);
          try (var rows=statement.executeQuery()) {
            var values=new ArrayList<String>();
            while (rows.next()) values.add(rows.getString(1));
            evidence.put(query.getKey(),values);
          }
        }
      }
      try (var owner=db.prepareStatement("SELECT run_id,space_id,task_id,request_id,plan_fingerprint,plan_payload_digest,run_spec_fingerprint "
          +"FROM task_run_start WHERE operation_id=?")) {
        owner.setString(1,operation);
        try (var run=owner.executeQuery()) {
          assertTrue(run.next());
          evidence.put("runId",List.of(run.getString("run_id")));
          evidence.put("taskId",List.of(run.getString("task_id")));
          evidence.put("requestId",List.of(run.getString("request_id")));
          evidence.put("planFingerprint",List.of(run.getString("plan_fingerprint")));
          evidence.put("planPayloadDigest",List.of(run.getString("plan_payload_digest")));
          evidence.put("runSpecFingerprint",List.of(run.getString("run_spec_fingerprint")));
          try (var refs=db.prepareStatement("SELECT state FROM package_run_reference WHERE run_id=? AND space_id=? ORDER BY digest")) {
            refs.setString(1,run.getString("run_id"));
            refs.setString(2,run.getString("space_id"));
            try (var material=refs.executeQuery()) {
              var values=new ArrayList<String>();
              while (material.next()) values.add(material.getString(1));
              evidence.put("packageReferences",values);
            }
          }
        }
      }
    }
    return evidence;
  }

  private JsonNode finishRecord(String url,String delivery,String user,boolean automatic) throws Exception {
    long limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(60);
    while (System.nanoTime()<limit) {
      var row = automatic ? app.call("GET",url+"/"+delivery,user,null,200)
          : app.call("POST",url+"/"+delivery+"/next",user,null,200);
      if (Set.of("PROTECTED_END","MARK_PROTECTED").contains(row.path("phase").asText())) return row;
      Thread.sleep(60);
    }
    throw new AssertionError("未在时限内结算 "+delivery);
  }

  private void verifyPackagePage(Browser browser,B1InstallationScenario source,String graph,String pkg,String wb,
      Path privateRoot,Path evidence) throws Exception {
    var proxy = new CatalogLifecycleNginxIT().startNginx(browser.nginxBinary(),browser.nginxPrefix(),
        browser.managementPort(),browser.pluginPort(),java.net.URI.create(wb).getPort(),java.net.URI.create(pkg).getPort(),
        browser.pluginOrigin());
    Path privateSettings = privateRoot.resolve("lookup-browser.json");
    try {
      awaitHttp(HttpClient.newHttpClient(),browser.managementOrigin(),proxy);
      Path report = evidence.resolve("browser-facts.json");
      Files.writeString(privateSettings,JSON.writeValueAsString(Map.of("managementOrigin",browser.managementOrigin(),
          "pluginOrigin",browser.pluginOrigin(),"graphId",graph,"spaceId",source.space(),
          "userToken",source.userToken(),"evidenceFile",report.toString())));
      Path ui = SourcePolicy.root().resolve("workbench-ui");
      var chromium = new ProcessBuilder(required("t07.node"),ui.resolve("tests/acceptance/lookup-nginx-runner.mjs").toString(),
          privateSettings.toString()).directory(ui.toFile()).redirectErrorStream(true)
          .redirectOutput(evidence.resolve("browser.log").toFile()).start();
      try {
        assertTrue(chromium.waitFor(105,TimeUnit.SECONDS));
        assertEquals(0,chromium.exitValue(),"核对 browser-facts.json 和 browser.log");
        assertTrue(JSON.readTree(Files.readString(report)).required("complete").asBoolean());
      } finally { stop(chromium); }
    } finally {
      Files.deleteIfExists(privateSettings);
      CatalogLifecycleNginxIT.stopNginx(proxy,browser.nginxBinary(),browser.nginxPrefix(),privateRoot);
    }
  }
}
