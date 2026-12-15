package io.gewu.platform.verification;

import static org.junit.jupiter.api.Assertions.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.*;
import org.junit.jupiter.api.Test;

/** Actual packaged services, MySQL and MinIO. Direct distinct origins, NOT Nginx or browser evidence. */
class PreviewApplicationsIT {
  final tools.jackson.databind.json.JsonMapper json=tools.jackson.databind.json.JsonMapper.builder().build();
  @Test void previewResponsibilitySurvivesWorkbenchDeathAndReleasesThroughRealPackageService() throws Exception {
    String suffix=UUID.randomUUID().toString(); Path root=Files.createTempDirectory("gewu-t06-apps-");
    Path evidence=SourcePolicy.root().resolve("evidence/t06/apps-"+suffix); Files.createDirectories(evidence);
    var business=new B1InstallationScenario(root,evidence,suffix,previewFixture());
    var facts=new LinkedHashMap<String,Object>(); facts.put("scope","T06-real-direct-origin-services-not-browser-or-nginx");
    int pp=port(),wp; do { wp=port(); } while(wp==pp);
    String packageOrigin="http://127.0.0.1:"+pp, workbenchOrigin="http://127.0.0.1:"+wp;
    var packageSettings=base(pp); business.configure(packageSettings); packageSettings.setProperty("gewu.t06.enabled","true");
    var preview=new Properties(); preview.setProperty("management.origin",workbenchOrigin); preview.setProperty("plugin.origin",packageOrigin);
    Path key=root.resolve("resource.key"); byte[] random=new byte[32]; new java.security.SecureRandom().nextBytes(random); Files.write(key,random);
    preview.setProperty("resource.key-file",key.toString()); preview.setProperty("resource.temp-directory",Files.createDirectory(root.resolve("resources")).toString());
    Path previewFile=save(root.resolve("preview.properties"),preview); packageSettings.setProperty("gewu.t06.runtime-file",previewFile.toString());
    var proxy=new Properties(); proxy.setProperty("service-bearer",business.serviceToken()); proxy.setProperty("package-service-url",packageOrigin);
    Path proxyFile=save(root.resolve("proxy.properties"),proxy);
    var workbenchSettings=base(wp); workbenchSettings.setProperty("gewu.t02.proxy-enabled","true"); workbenchSettings.setProperty("gewu.t05.proxy-enabled","true");
    workbenchSettings.setProperty("gewu.t06.workbench-enabled","true"); workbenchSettings.setProperty("gewu.t02.proxy-file",proxyFile.toString());
    var sessionSettings=new Properties(); sessionSettings.setProperty("connections.file",Objects.requireNonNull(System.getProperty("t02.connections")));
    sessionSettings.setProperty("service.actor",business.serviceActor()); sessionSettings.setProperty("management.origin",workbenchOrigin); sessionSettings.setProperty("plugin.origin",packageOrigin);
    sessionSettings.setProperty("reconcile.delay-millis","60000");
    Path sessionFile=save(root.resolve("sessions.properties"),sessionSettings); workbenchSettings.setProperty("gewu.t06.workbench-file",sessionFile.toString());
    var processes=new ArrayList<Process>(); var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    boolean previewClosed=false,previewAttempted=false; String session=null; Throwable primary=null;
    try {
      // Explicit authorized platform migrations only; applications themselves do not run DDL.
      preparePreviewSchema();
      var packageProcess=start("package-service",root,evidence,packageSettings); processes.add(packageProcess); awaitHttp(client,packageOrigin,packageProcess);
      var workbench=start("workbench-service",root,evidence,workbenchSettings); processes.add(workbench); awaitHttp(client,workbenchOrigin,workbench);
      business.install(client,workbenchOrigin,facts);
      var catalog=business.call(client,workbenchOrigin+"/api/t05/spaces/"+business.space()+"/catalog/"+business.digest(),"GET","");
      assertEquals(200,catalog.statusCode());
      String generation=new io.gewu.platform.json.TransportJsonCodec().read(catalog.body(),io.gewu.platform.contracts.InstallContracts.OperationSnapshot.class).catalogGeneration().value();
      String request=UUID.randomUUID().toString(); String base=workbenchOrigin+"/api/workbench/spaces/"+business.space();
      facts.put("previewRequestId",request);
      previewAttempted=true;
      var created=business.call(client,base+"/preview-sessions","POST","{\"requestId\":\""+request+"\",\"packageDigest\":\""+business.digest()+"\",\"expectedGeneration\":\""+generation+"\"}");
      assertEquals(200,created.statusCode(),"preview create must actually succeed; response deliberately not printed");
      // Ignore create body; original request resolves the same responsibility.
      var found=business.call(client,base+"/preview-session-requests/"+request,"GET",""); assertEquals(200,found.statusCode());
      var view=json.readTree(found.body()); session=view.path("sessionId").asText(); String page=view.path("pageInstanceId").asText();
      assertEquals("ACTIVE",view.path("phase").asText()); assertEquals("READY",view.path("resourceAccess").asText());
      String resource=view.path("resourceBase").asText()+"frontend/index.html";
      var resourceResponse=client.send(HttpRequest.newBuilder(URI.create(resource)).timeout(Duration.ofSeconds(10)).GET().build(),HttpResponse.BodyHandlers.ofString());
      assertEquals(200,resourceResponse.statusCode()); assertTrue(resourceResponse.body().contains("Configuration"));
      assertEquals("no-store",resourceResponse.headers().firstValue("Cache-Control").orElseThrow());
      facts.put("sessionId",session); facts.put("pageInstanceId",page); facts.put("resourceBytesVerified",true);
      kill(workbench); facts.put("firstWorkbenchKilledPid",workbench.pid());
      workbench=start("workbench-service",root,evidence,workbenchSettings); processes.add(workbench); awaitHttp(client,workbenchOrigin,workbench);
      var resumed=business.call(client,base+"/preview-sessions/"+session,"GET",""); assertEquals(200,resumed.statusCode());
      var resumedView=json.readTree(resumed.body()); assertEquals(session,resumedView.path("sessionId").asText()); assertEquals(page,resumedView.path("pageInstanceId").asText());
      assertEquals("ACTIVE",resumedView.path("phase").asText()); assertEquals(resource,resumedView.path("resourceBase").asText()+"frontend/index.html");
      facts.put("activeSessionSurvivedActualProcessDeath",true);
      var close=business.call(client,base+"/preview-sessions/"+session+"/close","POST",""); assertEquals(202,close.statusCode());
      assertEquals("CLOSING",json.readTree(close.body()).path("phase").asText());
      assertEquals("CLOSING",localPhase(session));
      kill(workbench); facts.put("closingWorkbenchKilledPid",workbench.pid());
      sessionSettings.setProperty("reconcile.delay-millis","100"); save(sessionFile,sessionSettings);
      workbench=start("workbench-service",root,evidence,workbenchSettings); processes.add(workbench); awaitHttp(client,workbenchOrigin,workbench);
      long deadline=System.nanoTime()+Duration.ofSeconds(30).toNanos(); String phase=null;
      do {
        var status=business.call(client,base+"/preview-sessions/"+session,"GET",""); assertEquals(200,status.statusCode());
        phase=json.readTree(status.body()).path("phase").asText(); if(phase.equals("CLOSED")) break; Thread.sleep(100);
      } while(System.nanoTime()<deadline);
      assertEquals("CLOSED",phase); previewClosed=true;
      var denied=client.send(HttpRequest.newBuilder(URI.create(resource)).timeout(Duration.ofSeconds(10)).GET().build(),HttpResponse.BodyHandlers.ofString());
      assertEquals(409,denied.statusCode());
      assertEquals("PREVIEW_CLOSED",new io.gewu.platform.json.TransportJsonCodec().read(denied.body(),io.gewu.platform.contracts.Diagnostic.class).code());
      facts.put("closedResourceStatus",denied.statusCode()); facts.put("durableCloseSurvivedActualProcessDeath",true);
      verifyPreviewFacts(session,business.space(),facts); business.verifyPersistentFacts(facts);
    } catch(Exception|AssertionError failure) { primary=failure; facts.put("failureType",failure.getClass().getSimpleName()); throw failure; }
    finally {
      for(var child:processes) try { stop(child); } catch(Exception cleanup) { if(primary!=null) primary.addSuppressed(cleanup); else throw cleanup; }
      Files.writeString(evidence.resolve("facts.json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(facts));
      if(business.mayRemovePrivateRoot() && (previewClosed || !previewAttempted)) {
        // Only this unique test root, never configured material or credential directories.
        try(var paths=Files.walk(root)) { for(var path:paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path); }
      } else Files.writeString(evidence.resolve("retained-private-root.txt"),root.toString());
    }
  }
  private static byte[] previewFixture() throws Exception {
    byte[] original=Files.readAllBytes(SourcePolicy.root().resolve("package-service/target/t05-b1-package.zip"));
    var result=new ByteArrayOutputStream(); boolean changed=false;
    try(var in=new ZipInputStream(new ByteArrayInputStream(original)); var out=new ZipOutputStream(result)) {
      for(var entry=in.getNextEntry();entry!=null;entry=in.getNextEntry()) {
        byte[] content=in.readAllBytes();
        if(entry.getName().equals("manifest.json")) {
          String manifest=new String(content,StandardCharsets.UTF_8); assertTrue(manifest.contains("\"mode\":\"iframe\""));
          content=manifest.replace("\"mode\":\"iframe\"","\"mode\":\"iframe\",\"previewContextProfile\":\"PACKAGE_PREVIEW_V1\"").getBytes(StandardCharsets.UTF_8); changed=true;
        }
        out.putNextEntry(new ZipEntry(entry.getName())); out.write(content); out.closeEntry();
      }
    }
    assertTrue(changed); return result.toByteArray();
  }
  static Connection connection() throws Exception {
    var p=new Properties(); try(var reader=Files.newBufferedReader(Path.of(System.getProperty("t02.connections")))) { p.load(reader); }
    var connection=DriverManager.getConnection(p.getProperty("jdbc.url"),p.getProperty("jdbc.username"),p.getProperty("jdbc.password"));
    assertEquals("gewu_it",connection.getCatalog()); return connection;
  }
  static Connection evidenceConnection() throws Exception {
    try {
      return connection();
    } catch (SQLException unavailable) {
      if (!"08S01".equals(unavailable.getSQLState())) throw unavailable;
      // 仅重试尚未发出 SQL 的连接建立，迁移、证据查询和断言仍各执行一次。
      System.err.println("Evidence connection handshake failed; retrying once before executing SQL");
      try {
        return connection();
      } catch (SQLException retryFailed) {
        retryFailed.addSuppressed(unavailable);
        throw retryFailed;
      }
    }
  }
  static void preparePreviewSchema() throws Exception {
    try(var connection=connection()) {
      var runner=new org.apache.ibatis.jdbc.ScriptRunner(connection); runner.setLogWriter(null); runner.setErrorLogWriter(null); runner.setStopOnError(true);
      for(String path:List.of("package-service/src/main/resources/db/migration/V010__wp01_t06_preview.sql",
          "package-service/src/main/resources/db/migration/V011__wp01_t06_preview_gate.sql",
          "workbench-service/src/main/resources/db/migration/V001__wp01_t06_workbench.sql"))
        try(var reader=Files.newBufferedReader(SourcePolicy.root().resolve(path))) { runner.runScript(reader); }
    }
  }
  private static String localPhase(String session) throws Exception {
    try(var c=connection()) { c.setReadOnly(true);
      try(var query=c.prepareStatement("SELECT phase FROM workbench_preview_session WHERE session_id=?")) {
        query.setString(1,session); try(var rows=query.executeQuery()) { assertTrue(rows.next()); return rows.getString(1); }
      }
    }
  }
  static void verifyPreviewFacts(String session,String space,Map<String,Object> facts) throws Exception {
    try(var c=connection()) {
      c.setReadOnly(true);
      verifyPreviewFacts(c,session,space,facts);
    }
  }
  static void verifyPreviewFacts(Connection c,String session,String space,Map<String,Object> facts) throws Exception {
    try(var query=c.prepareStatement("SELECT s.grant_id,s.phase,g.state FROM workbench_preview_session s JOIN package_preview_grant g ON s.grant_id=g.grant_id WHERE s.session_id=? AND s.space_id=?")) {
      query.setString(1,session); query.setString(2,space); try(var rows=query.executeQuery()) {
        assertTrue(rows.next()); facts.put("grantId",rows.getString(1)); assertEquals("CLOSED",rows.getString(2)); assertEquals("RELEASED",rows.getString(3)); assertFalse(rows.next());
      }
    }
    var audit=new ArrayList<String>();
    try(var query=c.prepareStatement("SELECT event_type FROM workbench_operation_audit WHERE session_id=? ORDER BY created_at,event_id")) {
      query.setString(1,session); try(var rows=query.executeQuery()) { while(rows.next()) audit.add(rows.getString(1)); }
    }
    assertEquals(1,audit.stream().filter("SESSION_ACCEPTED"::equals).count()); assertEquals(1,audit.stream().filter("SESSION_CLOSED"::equals).count());
    facts.put("workbenchAtomicAudit",audit); facts.put("packageGrantReleased",true);
  }
  static Properties base(int port) {
    var p=new Properties(); p.setProperty("spring.profiles.active","t02-isolated-test"); p.setProperty("server.address","127.0.0.1"); p.setProperty("server.port",Integer.toString(port)); return p;
  }
  static Path save(Path file,Properties properties) throws Exception { try(var writer=Files.newBufferedWriter(file)) { properties.store(writer,"private isolated acceptance only"); } return file; }
  static int port() throws Exception { try(var socket=new ServerSocket(0,0,InetAddress.getByName("127.0.0.1"))) { return socket.getLocalPort(); } }
  static Process start(String module,Path root,Path evidence,Properties settings) throws Exception {
    return start(module,root,evidence,settings,List.of());
  }
  static Process start(String module,Path root,Path evidence,Properties settings,List<String> jvmOptions) throws Exception {
    Path file=save(root.resolve(module+".properties"),settings); Path home=Files.createDirectories(root.resolve(module+"-home")),temp=Files.createDirectories(root.resolve(module+"-tmp"));
    Path artifact=serviceArtifact(module);
    String digest=CatalogLifecycleNginxIT.hashFile(artifact);
    Path witness=evidence.resolve(module+"-artifact.sha256");
    // 每次进程重启核对实际启动字节。单个场景若混入其他制品，不能归入同批候选证据。
    try { Files.writeString(witness,digest+"\n",StandardOpenOption.CREATE_NEW); }
    catch(FileAlreadyExistsException recorded) { assertEquals(Files.readString(witness).strip(),digest,"application artifact changed during acceptance"); }
    var command=new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin/java.exe").toString(),
        "-Dfile.encoding=UTF-8","-Duser.home="+home,"-Djava.io.tmpdir="+temp));
    // 单机上同时复跑多组四服务时限制每个测试子进程的资源。业务准入、超时和事务策略保持原配置。
    if (Boolean.getBoolean("verification.compact-fixture-processes")) {
      command.addAll(List.of("-Xms32m","-Xmx256m","-XX:+UseSerialGC","-XX:ActiveProcessorCount=2",
          "-XX:TieredStopAtLevel=1"));
    }
    command.addAll(jvmOptions);
    command.addAll(List.of("-jar",artifact.toString(),"--spring.config.additional-location="+file.toUri()));
    var builder=new ProcessBuilder(command);
    String systemRoot=builder.environment().get("SystemRoot"),windir=builder.environment().get("WINDIR"); builder.environment().clear();
    if(systemRoot!=null) builder.environment().put("SystemRoot",systemRoot); if(windir!=null) builder.environment().put("WINDIR",windir);
    return builder.redirectErrorStream(true).redirectOutput(evidence.resolve(module+"-"+UUID.randomUUID()+".log").toFile()).start();
  }
  /** 并发验收可共享显式固定的一组只读制品，避免其它构建替换正在联验的 JAR。 */
  static Path serviceArtifact(String module) {
    if (!Set.of("control-service","package-service","worker-service","workbench-service").contains(module)) {
      throw new IllegalArgumentException("UNKNOWN_FIXTURE_SERVICE");
    }
    var fixed = System.getProperty("verification.service-artifacts");
    var name = module + "-0.1.0-SNAPSHOT.jar";
    return fixed == null ? SourcePolicy.root().resolve(module).resolve("target").resolve(name) : Path.of(fixed).resolve(name);
  }
  static void awaitHttp(HttpClient client,String origin,Process process) throws Exception {
    long deadline=System.nanoTime()+Duration.ofSeconds(Long.getLong("gewu.fixture-service-startup-seconds",40L)).toNanos();
    do { assertTrue(process.isAlive(),"owned application exited; inspect sanitized application log");
      try { if(client.send(HttpRequest.newBuilder(URI.create(origin+"/t06-readiness-nonexistent")).timeout(Duration.ofSeconds(2)).GET().build(),HttpResponse.BodyHandlers.discarding()).statusCode()==404) return; }
      catch(IOException ignored) { } Thread.sleep(150);
    } while(System.nanoTime()<deadline); fail("application HTTP not ready");
  }
  private static void kill(Process child) throws Exception { child.destroyForcibly(); assertTrue(child.waitFor(10,TimeUnit.SECONDS)); }
  static void stop(Process child) throws Exception { if(child.isAlive()) { child.destroy(); if(!child.waitFor(10,TimeUnit.SECONDS)) kill(child); } }
}
