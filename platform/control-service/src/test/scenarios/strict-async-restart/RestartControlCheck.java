package io.gewu.platform.verification;

import static io.gewu.platform.verification.PeriodApplicationsIT.*;
import static io.gewu.platform.verification.PreviewApplicationsIT.*;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 固定包经正式安装、图保存、授权和 Worker 运行。外部维表只允许查询测试数据集。 */
class RestartControlCheck {
  private final PeriodApplicationsIT app = new PeriodApplicationsIT();
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String REVISION = "asset-2026-12";
  private static final String CONFIG = "{\"dimensionRevision\":\"asset-2026-12\",\"auditAfterLookup\":true}";
  private static final List<String> TYPES = List.of("lookup-measurement-source","device-area-lookup","lookup-area-capture");

  public static void main(String[] args) throws Exception {
    new RestartControlCheck().run();
    System.out.println("AUTOMATIC_RESTART_ORIGINAL_SCOPE_PASS");
  }

  void run() throws Exception {
    String fixtureId = UUID.randomUUID().toString();
    Path privateRoot = Files.createTempDirectory("gewu-lookup-it-");
    Path evidence = Files.createDirectories(SourcePolicy.root().resolve("evidence/wp14/application-" + fixtureId));
    Path dist = Path.of(System.getProperty("wp14.packages",
        SourcePolicy.root().resolve("operator-examples/device-area-lookup/target").toString()));
    var children = new ArrayList<Process>();
    var facts = new LinkedHashMap<String,Object>();
    facts.put("scenario","accepted-before-control-exit");
    System.out.println("Evidence " + evidence);
    var protocols = new TreeMap<String,String>();
    for (String service : List.of("control-service","worker-service")) {
      var jar = SourcePolicy.root().resolve(service+"/target/"+service+"-0.1.0-SNAPSHOT.jar");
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
    packages.forEach(B1InstallationScenario::allowRepeatOfUnknownReads);
    source.enableRunControl();
    source.enableRunObservation();
    String controlAccount = source.addAccount("control-runtime",true,"DELEGATE,RUN_CONTROL");
    String workerAccount = source.addAccount("lookup-worker",true,"RUN_MATERIAL_READ");
    String bridge = UUID.randomUUID().toString();
    String workerToken = UUID.randomUUID().toString();
    var http = HttpClient.newHttpClient();
    var reads = Map.of("D42",new AtomicInteger(),"D7",new AtomicInteger());
    var target = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    var targetThreads = Executors.newFixedThreadPool(3);
    target.setExecutor(targetThreads);
    target.createContext("/areas/" + REVISION + "/", exchange -> {
      try (exchange) {
        var path = exchange.getRequestURI().getRawPath();
        if (!exchange.getRequestMethod().equals("GET") || !(path.endsWith("/D42") || path.endsWith("/D7"))) {
          exchange.sendResponseHeaders(404,-1); return;
        }
        reads.get(path.endsWith("/D42") ? "D42" : "D7").incrementAndGet();
        var body = JSON.writeValueAsBytes(Map.of("area",path.endsWith("/D42") ? "装配区" : "检验区"));
        exchange.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
        exchange.sendResponseHeaders(200,body.length);
        exchange.getResponseBody().write(body);
      }
    });
    target.start();
    try {
      var packageConfig = packageSettings(privateRoot,source);
      var ws = workbenchSettings(privateRoot,source,packages.get(1),bridge,"sample-out",null);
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
          "title","设备归属区域查询","graphJson",JSON.writeValueAsString(body),"editorStateJson","{}"));
      var saved = app.call("GET",graphs+"/"+graph,user,null,200);
      facts.put("graphId",graph);
      facts.put("analysis",saved.path("analysis"));
      assertEquals("VALID",saved.at("/analysis/status").asText(),saved.at("/analysis/diagnostics")::toString);
      var execution = new GraphPlanningApplicationsIT()
          .readStoredAnalysis(graph,saved.required("revision").asText()).required("execution");
      Files.writeString(evidence.resolve("frozen-plan.json"),execution.required("payload").asText(),StandardCharsets.UTF_8);
      facts.put("frozenPayloadDigest",execution.required("payloadDigest").asText());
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
      // 首次启动关闭调度，固定退出点在接管与第一帧之间。重启后由服务端接续。
      control.setProperty("gewu.strict-async.attempt-millis","45000");
      control.setProperty("gewu.strict-async.timeout-millis","100000");
      control.setProperty("gewu.strict-async.auto-advance","false");
      control.setProperty("gewu.strict-async.dispatch-group","lookup-"+fixtureId);
      Path controlFile = Path.of(control.getProperty("gewu.run-start.runtime-file"));
      var runtime = new Properties();
      try (var reader = Files.newBufferedReader(controlFile)) {runtime.load(reader);}
      runtime.setProperty("sample.result-fields","entityKey,eventTime,quality,recordKind,payload.area,payload.status,payload.dimensionRevision,payload.inputEventId");
      save(controlFile,runtime);
      var ctrl = app.startApp("control-service",privateRoot,evidence,control,children);
      var starts = ctrl+"/api/control/spaces/"+source.space()+"/sample-starts";
      var run = app.call("POST",starts,user,Map.of("requestId",fixtureId,"taskId","lookup-"+fixtureId,"graphId",graph,
          "graphRevision",saved.required("revision").asText(),"planFingerprint",plan),202);
      facts.put("runScope",run.required("runScope").asText()); facts.put("operationId",run.required("operationId").asText());
      String base = starts+"/"+fixtureId;
      for (String action : List.of("/prepare","/worker-preparation","/unit-authority","/strict-async/activate"))
        app.call("POST",base+action,user,null,200);
      var api = base+"/strict-async/records";
      // 样本构造器接收相对起点的毫秒数；控制 API 的 W 使用 Unix 毫秒。
      long watermarkMillis = time(2500).instant().toEpochMilli();
      var input = new LinkedHashMap<String,String>();
      var accepted = new LinkedHashMap<String,JsonNode>();
      for (String id : List.of("D42","D7")) {
        String original = event("input-"+id,id,1000,BigDecimal.ONE,"GOOD");
        input.put(id,original);
        accepted.put(id,app.call("POST",api,user,Map.of("deliveryId",id,"event",original),200));
        accepted.put("after-"+id,app.call("POST",base+"/strict-async/markers",user,
            Map.of("deliveryId","after-"+id,"deviceId",id,"kind","WATERMARK","position",watermarkMillis),200));
      }
      facts.put("inputs",input);
      facts.put("accepted",accepted);
      var before=app.call("GET",api,user,null,200).required("deliveries");
      assertEquals(4,before.size());
      var pendingIds = new HashSet<String>();
      before.forEach(value -> pendingIds.add(value.asText()));
      assertEquals(accepted.keySet(),pendingIds);
      for (String id : reads.keySet()) {
        var row=app.call("GET",api+"/"+id,user,null,200);
        assertEquals("ADMITTED",row.required("phase").asText());
        assertEquals(0,row.required("confirmedSeq").asLong());
        assertEquals(0,reads.get(id).get());
        assertEquals("MARK_WAIT",accepted.get("after-"+id).required("phase").asText());
      }
      facts.put("pendingAtExit",before);
      var prior=children.get(children.size()-1);
      long oldPid=prior.pid();
      prior.destroyForcibly();
      assertTrue(prior.waitFor(20,TimeUnit.SECONDS));
      control.setProperty("server.port",Integer.toString(java.net.URI.create(ctrl).getPort()));
      control.setProperty("gewu.strict-async.auto-advance","true");
      var afterRestart=Files.createDirectories(evidence.resolve("replacement-control"));
      assertEquals(ctrl,app.startApp("control-service",privateRoot,afterRestart,control,children));
      facts.put("replacementControlPid",children.get(children.size()-1).pid());
      facts.put("priorControlPid",oldPid);
      assertNotEquals(oldPid,children.get(children.size()-1).pid());
      for (String device : List.of("D42","D7")) {
        var terminal = pollProtected(api,device,user);
        facts.put("data-"+device,terminal);
        assertEquals(run.required("runScope").asText(),terminal.required("runScope").asText());
        assertEquals("PROTECTED_END",terminal.required("phase").asText());
        assertEquals(1,terminal.required("attemptNo").asInt());
        assertEquals("SUCCESS",terminal.required("outcome").asText());
        assertEquals(3,terminal.required("recordStateSeq").asLong());
        assertTrue(terminal.required("confirmedSeq").asLong()>=3);
        var results = app.call("GET",api+"/"+device+"/results",user,null,200);
        facts.put("captured-"+device,results);
        assertEquals(run.required("runScope").asText(),results.required("runScope").asText());
        assertEquals(terminal.required("requestId").asText(),results.required("requestId").asText());
        assertEquals(1,results.required("events").size());
        var output = JSON.readTree(results.required("events").get(0).asText());
        assertEquals(device,output.at("/value/entityKey/data/value").asText());
        assertEquals(time(1000).epochSeconds(),output.at("/value/eventTime/data/epochSeconds").asLong());
        assertEquals(0,output.at("/value/eventTime/data/nanoAdjustment").asInt());
        assertEquals("GOOD",output.at("/value/quality/flags/0").asText());
        var payload = output.at("/value/payload/data/values");
        assertEquals(device.equals("D42") ? "装配区" : "检验区",payload.at("/area/data/value").asText());
        assertEquals("SUCCESS",payload.at("/status/data/value").asText());
        assertEquals(REVISION,payload.at("/dimensionRevision/data/value").asText());
        assertEquals("input-"+device,payload.at("/inputEventId/data/value").asText());
        var published = pollProtected(api,"after-"+device,user);
        facts.put("watermark-"+device,published);
        assertEquals("MARK_PROTECTED",published.required("phase").asText());
        assertEquals(watermarkMillis,published.at("/publishedMarker/position").asLong());
        var timers = published.required("timerFrames");
        assertEquals(1,timers.size());
        assertEquals("lookup-audit",timers.get(0).required("name").asText());
        assertEquals(4,timers.get(0).required("stateSeq").asLong());
        assertEquals(5,published.required("recordStateSeq").asLong());
        assertEquals(5,published.required("confirmedSeq").asLong());
        assertEquals(1,reads.get(device).get());
      }
      facts.put("externalReads",Map.of("D42",reads.get("D42").get(),"D7",reads.get("D7").get()));
      var pending=app.call("GET",api,user,null,200).required("deliveries");
      facts.put("pendingAfterRecovery",pending);
      assertEquals(0,pending.size());
      var end = app.call("POST",base+"/strict-async/finish",user,null,200);
      assertEquals("COMPLETED",end.required("phase").asText(),end.toString());
      facts.put("finish",end);
    } finally {
      target.stop(0); targetThreads.shutdownNow();
      Collections.reverse(children);
      try {for (var child : children) stop(child);}
      finally {Files.writeString(evidence.resolve("facts.json"),JSON.writeValueAsString(facts),StandardCharsets.UTF_8);}
    }
  }

  private JsonNode pollProtected(String url,String delivery,String user) throws Exception {
    long limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(60);
    while (System.nanoTime()<limit) {
      var row = app.call("GET",url+"/"+delivery,user,null,200);
      if (Set.of("PROTECTED_END","MARK_PROTECTED").contains(row.path("phase").asText())) return row;
      Thread.sleep(60);
    }
    throw new AssertionError("未在时限内结算 "+delivery);
  }

}
