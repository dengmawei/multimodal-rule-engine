package io.gewu.platform.verification;

import static org.junit.jupiter.api.Assertions.*;
import static io.gewu.platform.verification.PreviewApplicationsIT.*;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.json.ManifestJsonCodec;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;

/** 真实制品/两服务安装/包引用 HTTP/包服务重启。没有冒充工作台已完成图保存协调。 */
class GraphReferenceApplicationsIT {
  final tools.jackson.databind.json.JsonMapper json = tools.jackson.databind.json.JsonMapper.builder().build();
  @Test @Timeout(240) void realReferenceSurvivesPackageRestartAndBlocksRemovalUntilHolderCloses() throws Exception {
    verifyApplications(false,false);
  }
  @Test @Timeout(240) void actualGraphSaveUsesInstalledPackageAndCompensatesLosingCas() throws Exception {
    verifyApplications(true,false);
  }
  @Test @Timeout(360) void realRunReferenceHasOwnAuthorityAndSurvivesRestartAndRevalidation() throws Exception {
    verifyApplications(false,true);
  }
  private void verifyApplications(boolean checkSave,boolean checkRun) throws Exception {
    String suffix = UUID.randomUUID().toString(); Path root = Files.createTempDirectory("gewu-graph-reference-");
    Path evidence = SourcePolicy.root().resolve("evidence/wp02/applications-" + suffix); Files.createDirectories(evidence);
    int pp = port(), wp; do { wp = port(); } while (wp == pp);
    String packageOrigin = "http://127.0.0.1:" + pp, workbenchOrigin = "http://127.0.0.1:" + wp;
    var business = new B1InstallationScenario(root, evidence, suffix); business.enableGraphEditing();
    String graphAuthor = null, graphService = null, otherController = null, worker = null;
    if (checkRun) {
      business.enableRunControl();
      graphAuthor = business.addAccount("graph-author",false,"READ,GRAPH_WRITE");
      graphService = business.addAccount("graph-service",true,"DELEGATE");
      otherController = business.addAccount("other-controller",true,"DELEGATE,RUN_CONTROL");
      if (Boolean.getBoolean("wp03.material")) worker = business.addAccount("sample-worker",true,"RUN_MATERIAL_READ");
    }
    var packageSettings = base(pp); business.configure(packageSettings);
    packageSettings.setProperty("gewu.graph-references.enabled", "true");
    if (checkRun) packageSettings.setProperty("gewu.run-references.enabled","true");
    if (worker!=null) {
      packageSettings.setProperty("gewu.run-materials.enabled","true");
      packageSettings.setProperty("gewu.run-materials.workspace",Files.createDirectory(root.resolve("run-materials")).toString());
    }
    packageSettings.setProperty("gewu.t06.enabled", "true"); packageSettings.setProperty("gewu.t08.enabled", "true");
    packageSettings.setProperty("gewu.package-removal.enabled", "true");
    var preview = new Properties(); preview.setProperty("management.origin", workbenchOrigin); preview.setProperty("plugin.origin", packageOrigin);
    byte[] secret = new byte[32]; new java.security.SecureRandom().nextBytes(secret); Files.write(root.resolve("resource.key"), secret);
    preview.setProperty("resource.key-file", root.resolve("resource.key").toString());
    preview.setProperty("resource.temp-directory", Files.createDirectory(root.resolve("resources")).toString());
    packageSettings.setProperty("gewu.t06.runtime-file", save(root.resolve("preview.properties"), preview).toString());
    var proxy = new Properties(); proxy.setProperty("service-bearer", business.serviceToken()); proxy.setProperty("package-service-url", packageOrigin);
    var workbenchSettings = base(wp); workbenchSettings.setProperty("gewu.t02.proxy-enabled", "true");
    workbenchSettings.setProperty("gewu.t05.proxy-enabled", "true");
    var proxyFile = save(root.resolve("proxy.properties"), proxy);
    workbenchSettings.setProperty("gewu.t02.proxy-file", proxyFile.toString());
    var graphSettings = new Properties();
    graphSettings.setProperty("connections.file",Objects.requireNonNull(System.getProperty("t02.connections")));
    graphSettings.setProperty("service.actor",business.serviceActor());
    var graphSettingsFile = save(root.resolve("graph.properties"),graphSettings);
    if (checkSave) {
      workbenchSettings.setProperty("gewu.graph-saves.enabled","true");
      workbenchSettings.setProperty("gewu.graph-saves.runtime-file",graphSettingsFile.toString());
    }
    var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    var processes = new ArrayList<Process>(); var facts = new LinkedHashMap<String,Object>(); boolean complete = false;
    facts.put("scope", checkSave ? "internal-graph-save-and-real-package-HTTP" :
        checkRun ? "real-run-reference-HTTP" : "real-package-reference-HTTP-and-process-restart-not-graph-save");
    try {
      preparePreviewSchema();
      try (var connection = connection()) {
        var runner = new org.apache.ibatis.jdbc.ScriptRunner(connection); runner.setLogWriter(null); runner.setErrorLogWriter(null); runner.setStopOnError(true);
        for (String name : List.of("V012__wp01_t08_catalog_action.sql", "V013__package_validation_inventory.sql", "V014__package_removal.sql", "V015__package_graph_references.sql", "V016__graph_reference_operator_type_length.sql", "V021__operator_version_decisions.sql"))
          try (var script = Files.newBufferedReader(SourcePolicy.root().resolve("package-service/src/main/resources/db/migration/" + name))) { runner.runScript(script); }
        if (checkRun) for (String name : List.of("V018__package_run_references.sql","V020__package_run_recovery_origin.sql"))
          try (var script = Files.newBufferedReader(SourcePolicy.root().resolve("package-service/src/main/resources/db/migration/" + name))) { runner.runScript(script); }
        if (worker!=null) try (var script = Files.newBufferedReader(SourcePolicy.root().resolve(
            "package-service/src/main/resources/db/migration/V017__package_planning_read.sql"))) { runner.runScript(script); }
        if (checkSave) for (String name : List.of("V002__rule_graph_drafts.sql","V003__rule_graph_save_intents.sql"))
          try (var script = Files.newBufferedReader(SourcePolicy.root().resolve("workbench-service/src/main/resources/db/migration/" + name))) { runner.runScript(script); }
      }
      var pkg = start("package-service", root, evidence, packageSettings); processes.add(pkg); awaitHttp(client, packageOrigin, pkg);
      var workbench = start("workbench-service", root, evidence, workbenchSettings); processes.add(workbench); awaitHttp(client, workbenchOrigin, workbench);
      business.install(client, workbenchOrigin, facts); business.verifyPersistentFacts(facts);
      String catalogPath = packageOrigin + "/api/t05/spaces/" + business.space() + "/catalog/" + business.digest();
      var catalog = call(client, business, catalogPath, "GET", "", true, 200);
      var descriptor = call(client, business, catalogPath + "/descriptor", "GET", "", true, 200);
      String generation = json.readTree(catalog).path("catalogGeneration").asText(); assertFalse(generation.isBlank());
      if (checkRun) {
        verifyRun(client,business,pkg,processes,packageSettings,root,evidence,packageOrigin,generation,
            new ManifestJsonCodec().read(descriptor).operatorType(),graphAuthor,graphService,otherController,worker,facts);
        facts.put("complete",true);complete=true;
        return;
      }
      if (checkSave) {
        facts.put("graphSave",runGraphSaveProbe(graphSettingsFile,proxyFile,business,
            new ManifestJsonCodec().read(descriptor).operatorType(),Long.parseLong(generation)));
        facts.put("complete",true); complete = true;
        return;
      }
      String ref = UUID.randomUUID().toString(), request = UUID.randomUUID().toString(), graph = UUID.randomUUID().toString();
      String base = packageOrigin + "/api/packages/spaces/" + business.space();
      String body = json.writeValueAsString(Map.of("referenceId", ref, "requestId", request, "graphId", graph,
          "packageDigest", business.digest(), "operatorType", new ManifestJsonCodec().read(descriptor).operatorType(), "expectedGeneration", generation));
      var authorized = json.readTree(call(client, business, base + "/graph-authorizations", "POST", "", true, 200));
      assertTrue(authorized.path("writable").asBoolean());
      // 请求真正完成后在客户端丢弃响应体，再重启本测试拥有的包服务；不伪造存储 ACK。
      var ignored = client.send(request(business, base + "/graph-references", "POST", body, true), HttpResponse.BodyHandlers.discarding());
      assertEquals(201, ignored.statusCode()); stop(pkg);
      assertThrows(IOException.class, () -> client.send(request(business, base + "/graph-reference-requests/" + request, "GET", "", true), HttpResponse.BodyHandlers.discarding()));
      pkg = start("package-service", root, evidence, packageSettings); processes.add(pkg); awaitHttp(client, packageOrigin, pkg);
      var recovered = json.readTree(call(client, business, base + "/graph-reference-requests/" + request, "GET", "", true, 200));
      assertEquals(ref, recovered.path("referenceId").asText()); assertEquals(graph, recovered.path("graphId").asText());
      assertEquals(facts.get("attempt"), recovered.path("validationAttemptId").asText());
      assertEquals(recovered, json.readTree(call(client, business, base + "/graph-references", "POST", body, true, 201)));
      String removalRequest = UUID.randomUUID().toString();
      String removalBase = packageOrigin + "/api/t08/spaces/" + business.space();
      call(client, business, removalBase + "/catalog/" + business.digest() + "/remove", "POST",
          json.writeValueAsString(Map.of("requestId", removalRequest, "expectedGeneration", generation, "reason", "图引用真实进程验收清理")), true, 202);
      long waitingUntil = System.nanoTime() + Duration.ofSeconds(20).toNanos();
      tools.jackson.databind.JsonNode waiting;
      do {
        waiting = json.readTree(call(client, business, removalBase + "/removal-requests/" + removalRequest, "GET", "", true, 200));
        assertEquals("DRAINING", waiting.path("status").asText());
        if (waiting.path("pendingCode").asText().equals("MATERIAL_REFERENCES_PENDING")) break;
        Thread.sleep(100);
      } while (System.nanoTime() < waitingUntil);
      assertEquals("MATERIAL_REFERENCES_PENDING", waiting.path("pendingCode").asText());
      var released = json.readTree(call(client, business, base + "/graph-references/" + ref + "/close", "POST", "", false, 200));
      assertEquals("RELEASED", released.path("state").asText());
      long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      tools.jackson.databind.JsonNode removed;
      do {
        removed = json.readTree(call(client, business, removalBase + "/removal-requests/" + removalRequest, "GET", "", true, 200));
        if (removed.path("status").asText().equals("REMOVED")) break;
        Thread.sleep(100);
      } while (System.nanoTime() < until);
      assertEquals("REMOVED", removed.path("status").asText());
      assertEquals("RELEASED", json.readTree(call(client, business, base + "/graph-references/" + ref, "GET", "", false, 200)).path("state").asText());
      facts.put("reference", recovered); facts.put("removal", removed); facts.put("closed", released);
      facts.put("realPackageRestart", true); facts.put("unknownResponseRecovered", true); facts.put("complete", true); complete = true;
    } finally {
      for (var child : processes) stop(child);
      Files.writeString(evidence.resolve("facts.json"), json.writerWithDefaultPrettyPrinter().writeValueAsString(facts));
      if (complete && business.mayRemovePrivateRoot()) {
        assertEquals(Path.of(System.getProperty("java.io.tmpdir")).toRealPath(), root.toRealPath().getParent());
        assertTrue(root.getFileName().toString().startsWith("gewu-graph-reference-"));
        try (var paths = Files.walk(root)) { for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path); }
      } else Files.writeString(evidence.resolve("retained-private-root.txt"), root.toString());
    }
  }

  private void verifyRun(HttpClient client,B1InstallationScenario business,Process pkg,List<Process> processes,
      Properties settings,Path root,Path evidence,String origin,String generation,String type,String graphAuthor,
      String graphService,String otherController,String worker,Map<String,Object> facts) throws Exception {
    String scope = business.space();
    String runBase = origin + "/internal/package-runs/spaces/" + scope;
    String graphBase = origin + "/api/packages/spaces/" + scope;
    String installationBase = origin + "/api/t05/spaces/" + scope;
    String lifecycleBase = origin + "/api/t08/spaces/" + scope;
    String digest = business.digest(), original = facts.get("attempt").toString();
    String spec = PackageDigest.ofBytes("fixed sample plan".getBytes(java.nio.charset.StandardCharsets.UTF_8)).value();
    var authorization = json.readTree(call(client,business,runBase+"/authorizations","POST","",true,200));
    assertEquals(scope,authorization.path("spaceId").asText());

    var command = runCommand(digest,type,generation,original,spec);
    String reference = command.get("referenceId"), requestId=command.get("requestId"), runId=command.get("runId");
    String body = json.writeValueAsString(command), acquire = runBase+"/references", item=acquire+"/"+reference;
    assertEquals(403,status(client,acquire,"POST",body,graphAuthor,business.serviceToken()));
    assertEquals(403,status(client,acquire,"POST",body,business.userToken(),graphService));
    assertEquals(401,status(client,acquire,"POST",body,null,business.serviceToken()));
    assertEquals(403,status(client,runBase.replace(scope,"unrelated-space")+"/references","POST",body,
        business.userToken(),business.serviceToken()));
    var expiredBinding = new LinkedHashMap<>(command);
    expiredBinding.put("expectedValidationAttemptId",UUID.randomUUID().toString());
    rejects(client,business,acquire,"POST",expiredBinding,409,"CATALOG_VALIDATION_ATTEMPT_CONFLICT");
    var closedFirst=runCommand(digest,type,generation,original,spec);
    var closeFirstPath=acquire+"/"+closedFirst.get("referenceId")+"/close";
    assertEquals("CLOSED_BEFORE_ACQUIRE",json.readTree(call(client,business,closeFirstPath,"POST","",false,200)).path("state").asText());
    rejects(client,business,acquire,"POST",closedFirst,409,"RUN_REFERENCE_CLOSED");
    var graphRef = json.readTree(call(client,business,graphBase+"/graph-references","POST",json.writeValueAsString(Map.of(
        "referenceId",reference,"requestId",requestId,"graphId",UUID.randomUUID().toString(),"packageDigest",digest,
        "operatorType",type,"expectedGeneration",generation)),true,201));

    // 丢弃真实接纳响应，停止本轮自有进程后查回同一请求。
    var ignored = client.send(request(business,acquire,"POST",body,true),HttpResponse.BodyHandlers.discarding());
    assertEquals(201,ignored.statusCode());
    stop(pkg);
    String query=runBase+"/requests/"+requestId;
    assertThrows(IOException.class,() -> client.send(request(business,query,"GET","",true),HttpResponse.BodyHandlers.discarding()));
    pkg=start("package-service",root,evidence,settings);processes.add(pkg);awaitHttp(client,origin,pkg);
    var receipt=json.readTree(call(client,business,query,"GET","",true,200));
    assertEquals(original,receipt.path("validationAttemptId").asText());
    assertEquals(spec,receipt.path("runSpecFingerprint").asText());
    assertEquals(runId,receipt.path("runId").asText());
    assertEquals(receipt,json.readTree(call(client,business,acquire,"POST",body,true,201)));
    assertEquals(403,status(client,item,"GET","",null,otherController));
    assertEquals(403,status(client,item+"/close","POST","",null,otherController));
    var changed = new LinkedHashMap<>(command); changed.put("runSpecFingerprint",digest);
    rejects(client,business,acquire,"POST",changed,409,"RUN_REFERENCE_REQUEST_CONFLICT");
    var duplicate = new LinkedHashMap<>(runCommand(digest,type,generation,original,spec));
    duplicate.put("runId",runId);
    rejects(client,business,acquire,"POST",duplicate,409,"RUN_PACKAGE_REFERENCE_EXISTS");

    var disabled=json.readTree(call(client,business,lifecycleBase+"/catalog/"+digest+"/disable","POST",json.writeValueAsString(Map.of(
        "requestId",UUID.randomUUID().toString(),"expectedGeneration",generation,"reason","验收运行引用在禁用后继续保留")),true,200));
    String disabledGeneration=disabled.path("resultGeneration").asText();
    if (disabledGeneration.isBlank()) disabledGeneration=json.readTree(call(client,business,installationBase+"/catalog/"+digest,
        "GET","",true,200)).path("catalogGeneration").asText();
    rejects(client,business,acquire,"POST",runCommand(digest,type,generation,original,spec),409,"CATALOG_NOT_AVAILABLE");
    assertEquals(receipt,json.readTree(call(client,business,item,"GET","",false,200)));
    if (worker!=null) {
      verifyMaterial(client,item,otherController,receipt,403);
      verifyMaterial(client,item,worker,receipt,200);
    }
    String installation=installationBase+"/installations/"+receipt.path("catalogOperationId").asText();
    var revalidation=json.readTree(call(client,business,installation+"/revalidate",
        "POST",json.writeValueAsString(Map.of("requestId",UUID.randomUUID().toString(),"expectedGeneration",disabledGeneration,
            "previousAttemptId",original,"reason","验证旧运行证据和新安装代次隔离")),true,202));
    assertEquals(original,revalidation.path("previousAttemptId").asText());
    var enabled=waitCatalog(client,business,installation,"AVAILABLE");
    var resources=json.readTree(call(client,business,installation+"/resources","GET","",true,200));
    String currentAttempt=resources.path("attemptId").asText("");
    assertFalse(currentAttempt.isBlank());assertNotEquals(original,currentAttempt);
    String currentGeneration=enabled.path("catalogGeneration").asText();
    assertEquals(currentGeneration,resources.path("catalogGeneration").asText());
    rejects(client,business,acquire,"POST",runCommand(digest,type,currentGeneration,original,spec),409,
        "CATALOG_VALIDATION_ATTEMPT_CONFLICT");
    var fresh=runCommand(digest,type,currentGeneration,currentAttempt,spec);
    assertEquals(currentAttempt,json.readTree(call(client,business,acquire,"POST",json.writeValueAsString(fresh),true,201))
        .path("validationAttemptId").asText());
    assertEquals("RELEASED",json.readTree(call(client,business,acquire+"/"+fresh.get("referenceId")+"/close","POST","",false,200))
        .path("state").asText());
    assertEquals(receipt,json.readTree(call(client,business,item,"GET","",false,200)));
    assertEquals("RELEASED",json.readTree(call(client,business,graphBase+"/graph-references/"+graphRef.path("referenceId").asText()+"/close",
        "POST","",false,200)).path("state").asText());

    String removalId=UUID.randomUUID().toString();
    call(client,business,lifecycleBase+"/catalog/"+digest+"/remove","POST",json.writeValueAsString(Map.of("requestId",removalId,
        "expectedGeneration",currentGeneration,"reason","验证运行用途独立阻止材料清理")),true,202);
    String removal=lifecycleBase+"/removal-requests/"+removalId;
    var waiting=waitRemoval(client,business,removal,"DRAINING","MATERIAL_REFERENCES_PENDING");
    assertEquals("ACTIVE",json.readTree(call(client,business,item,"GET","",false,200)).path("state").asText());
    if (worker!=null) verifyMaterial(client,item,worker,receipt,200);
    assertEquals("RELEASED",json.readTree(call(client,business,item+"/close","POST","",false,200)).path("state").asText());
    if (worker!=null) {
      verifyMaterial(client,item,worker,receipt,409);
      facts.put("materialVerifiedAgainstOriginalAttemptAfterRevalidation",true);
    }
    assertEquals("REMOVED",waitRemoval(client,business,removal,"REMOVED",null).path("status").asText());
    assertEquals("RELEASED",json.readTree(call(client,business,acquire,"POST",body,true,201)).path("state").asText());
    try (var c=connection(); var q=c.prepareStatement("""
        SELECT r.state,u.purpose,u.holder_id,u.released FROM package_run_reference r
        JOIN package_material_reference u ON u.use_id=r.material_use_id AND u.space_id=r.space_id
        WHERE r.space_id=? AND r.reference_id=?
        """)) {
      q.setString(1,scope);q.setString(2,reference);
      try (var rows=q.executeQuery()) {
        assertTrue(rows.next());assertEquals("RELEASED",rows.getString(1));assertEquals("RUN",rows.getString(2));
        assertEquals(runId,rows.getString(3));assertTrue(rows.getBoolean(4));assertFalse(rows.next());
      }
    }
    facts.put("runReference",receipt);facts.put("revalidationAttempt",currentAttempt);
    facts.put("independentRunUseDrained",waiting.path("pendingCode").asText());
    facts.put("originalReferenceRecoveredAfterRestart",true);facts.put("noAdditionalReferenceForSameRunPackage",true);
  }

  private static void verifyMaterial(HttpClient client,String item,String worker,tools.jackson.databind.JsonNode receipt,int status)
      throws Exception {
    var request=HttpRequest.newBuilder(URI.create(item+"/material")).timeout(Duration.ofSeconds(40))
        .header("X-Gewu-Service-Authorization","Bearer "+worker).GET().build();
    var response=client.send(request,HttpResponse.BodyHandlers.ofByteArray());
    // 503 只说明本次未能取得字节。对同一引用有界续读后仍须核对完整字节和原证据。
    for (int retry=0; status==200 && response.statusCode()==503 && retry<3; retry++) {
      assertEquals("RUN_MATERIAL_UNAVAILABLE",new io.gewu.platform.json.TransportJsonCodec().read(
          new String(response.body(),java.nio.charset.StandardCharsets.UTF_8),io.gewu.platform.contracts.Diagnostic.class).code());
      System.out.println("RUN_MATERIAL_RESULT_UNKNOWN_RETRY: " + (retry+1));
      Thread.sleep(250);
      response=client.send(request,HttpResponse.BodyHandlers.ofByteArray());
    }
    assertEquals(status,response.statusCode());
    if(status!=200)return;
    assertEquals(receipt.path("packageDigest").asText(),PackageDigest.ofBytes(response.body()).value());
    assertEquals(receipt.path("validationAttemptId").asText(),response.headers().firstValue("X-Gewu-Validation-Attempt").orElseThrow());
    assertEquals(receipt.path("runSpecFingerprint").asText(),response.headers().firstValue("X-Gewu-RunSpec-Fingerprint").orElseThrow());
    assertEquals(receipt.path("runId").asText(),response.headers().firstValue("X-Gewu-Run-Id").orElseThrow());
    assertEquals(receipt.path("catalogGeneration").asText(),response.headers().firstValue("X-Gewu-Catalog-Generation").orElseThrow());
    assertNotNull(new PackageDigest(response.headers().firstValue("X-Gewu-Validated-Sdk").orElseThrow()));
  }

  private static Map<String,String> runCommand(String digest,String type,String generation,String attempt,String plan) {
    return Map.of("referenceId",UUID.randomUUID().toString(),"requestId",UUID.randomUUID().toString(),"runId",UUID.randomUUID().toString(),
        "runSpecFingerprint",plan,"packageDigest",digest,"operatorType",type,"expectedGeneration",generation,"expectedValidationAttemptId",attempt);
  }

  private int status(HttpClient client,String url,String method,String body,String token,String delegate) throws Exception {
    var request=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(12))
        .header("X-Gewu-Service-Authorization","Bearer "+delegate).header("Content-Type","application/json");
    if (token!=null) request.header("Authorization","Bearer "+token);
    return client.send(request.method(method,body.isEmpty()?HttpRequest.BodyPublishers.noBody():
        HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.discarding()).statusCode();
  }

  private void rejects(HttpClient client,B1InstallationScenario business,String url,String method,Map<String,String> input,
      int status,String code) throws Exception {
    assertEquals(code,json.readTree(call(client,business,url,method,json.writeValueAsString(input),true,status)).path("code").asText());
  }

  private tools.jackson.databind.JsonNode waitCatalog(HttpClient client,B1InstallationScenario business,String url,String state)
      throws Exception {
    for (int i=0;i<200;i++) {
      var row=json.readTree(call(client,business,url,"GET","",true,200));
      if (row.path("packageState").asText().equals(state)) return row;
      Thread.sleep(150);
    }
    return fail("catalog state not reached");
  }

  private tools.jackson.databind.JsonNode waitRemoval(HttpClient client,B1InstallationScenario business,String url,String state,String code)
      throws Exception {
    for (int i=0;i<120;i++) {
      var row=json.readTree(call(client,business,url,"GET","",true,200));
      if (row.path("status").asText().equals(state) && (code==null || row.path("pendingCode").asText().equals(code))) return row;
      Thread.sleep(150);
    }
    return fail("removal state not reached");
  }
  private Map<?,?> runGraphSaveProbe(Path settings, Path proxy, B1InstallationScenario business,
      String operatorType, long generation) throws Exception {
    // 仅在验收 JVM 加载工作台的类和测试入口，避免将两个独立服务变成生产依赖。
    Path target = SourcePolicy.root().resolve("workbench-service/target");
    var urls = new java.net.URL[]{target.resolve("classes").toUri().toURL(),target.resolve("test-classes").toUri().toURL()};
    try (var loader = new java.net.URLClassLoader(urls,getClass().getClassLoader())) {
      var thread = Thread.currentThread();
      var prior = thread.getContextClassLoader();
      thread.setContextClassLoader(loader);
      try {
        var probe = Class.forName("io.gewu.platform.workbench.graph.GraphSaveWireProbe",true,loader);
        return (Map<?,?>)probe.getMethod("run",String.class,String.class,String.class,String.class,String.class,String.class,long.class)
            .invoke(null,settings.toString(),proxy.toString(),"Bearer " + business.userToken(),business.space(),business.digest(),operatorType,generation);
      } catch (java.lang.reflect.InvocationTargetException failure) {
        if (failure.getCause() instanceof Exception cause) throw cause;
        if (failure.getCause() instanceof Error cause) throw cause;
        throw failure;
      } finally {
        thread.setContextClassLoader(prior);
      }
    }
  }
  private HttpRequest request(B1InstallationScenario business, String url, String method, String body, boolean user) {
    var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(12))
        .header("X-Gewu-Service-Authorization", "Bearer " + business.serviceToken()).header("Content-Type", "application/json");
    if (user) request.header("Authorization", "Bearer " + business.userToken());
    return request.method(method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
  }
  private String call(HttpClient client, B1InstallationScenario business, String url, String method, String body, boolean user, int status) throws Exception {
    var response = client.send(request(business, url, method, body, user), HttpResponse.BodyHandlers.ofString());
    assertEquals(status, response.statusCode(), "real HTTP " + method + " " + URI.create(url).getPath());
    return response.body();
  }
}
