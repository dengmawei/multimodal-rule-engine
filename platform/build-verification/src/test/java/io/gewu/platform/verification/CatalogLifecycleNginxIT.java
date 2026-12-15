package io.gewu.platform.verification;

import static org.junit.jupiter.api.Assertions.*;
import static io.gewu.platform.verification.PreviewApplicationsIT.*;
import java.io.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.*;
import org.junit.jupiter.api.*;

/** Real B1 installation + built Vue + Chrome + two services + durable ownership evidence. */
class CatalogLifecycleNginxIT {
  final tools.jackson.databind.json.JsonMapper json=tools.jackson.databind.json.JsonMapper.builder().build();
  @Test @Timeout(360) void lifecycleUiAndOriginalRequestsSurviveRealServiceRestart() throws Exception {
    run(true);
  }
  void run(boolean disableAfterReload) throws Exception {
    String suffix=UUID.randomUUID().toString();Path root=Files.createTempDirectory("gewu-t09-nginx-");
    Path evidence=SourcePolicy.root().resolve("evidence/t09/nginx-"+suffix);Files.createDirectories(evidence);
    int pp=port(),wp;do{wp=port();}while(wp==pp);int mp;do{mp=port();}while(mp==pp||mp==wp);
    String packageOrigin="http://127.0.0.1:"+pp,workbenchOrigin="http://127.0.0.1:"+wp,managementOrigin="http://localhost:"+mp;
    int rp;do{rp=port();}while(rp==pp||rp==wp||rp==mp);String pluginOrigin="http://127.0.0.1:"+rp;
    var business=new B1InstallationScenario(root,evidence,suffix,fixture(managementOrigin));
    String readerToken=business.addReadOnlyAccount();
    var facts=new LinkedHashMap<String,Object>();facts.put("scope","T09-real-Chrome-Nginx-and-two-services");
    var packageSettings=base(pp);business.configure(packageSettings);packageSettings.setProperty("gewu.t06.enabled","true");
    if(disableAfterReload)packageSettings.setProperty("gewu.t08.enabled","true");
    packageSettings.setProperty("gewu.package-removal.enabled","true");
    byte[] key=new byte[32];new java.security.SecureRandom().nextBytes(key);Path keyFile=root.resolve("resource.key");Files.write(keyFile,key);
    var preview=new Properties();preview.setProperty("management.origin",managementOrigin);preview.setProperty("plugin.origin",pluginOrigin);
    preview.setProperty("resource.key-file",keyFile.toString());preview.setProperty("resource.temp-directory",Files.createDirectory(root.resolve("resources")).toString());
    packageSettings.setProperty("gewu.t06.runtime-file",save(root.resolve("preview.properties"),preview).toString());
    var proxy=new Properties();proxy.setProperty("service-bearer",business.serviceToken());proxy.setProperty("package-service-url",packageOrigin);
    var workbenchSettings=base(wp);workbenchSettings.setProperty("gewu.t02.proxy-enabled","true");workbenchSettings.setProperty("gewu.t05.proxy-enabled","true");
    if(disableAfterReload)workbenchSettings.setProperty("gewu.t08.proxy-enabled","true");
    workbenchSettings.setProperty("gewu.t06.workbench-enabled","true");workbenchSettings.setProperty("gewu.t02.proxy-file",save(root.resolve("proxy.properties"),proxy).toString());
    var sessionSettings=new Properties();sessionSettings.setProperty("connections.file",Objects.requireNonNull(System.getProperty("t02.connections")));
    sessionSettings.setProperty("service.actor",business.serviceActor());sessionSettings.setProperty("management.origin",managementOrigin);sessionSettings.setProperty("plugin.origin",pluginOrigin);
    sessionSettings.setProperty("reconcile.delay-millis","200");workbenchSettings.setProperty("gewu.t06.workbench-file",save(root.resolve("sessions.properties"),sessionSettings).toString());
    var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();var children=new ArrayList<Process>();boolean complete=false;
    Path nginxPrefix=Files.createDirectory(root.resolve("nginx"));Process nginx=null;String nginxExe=Objects.requireNonNull(System.getProperty("t09.nginx"));
    try {
      preparePreviewSchema();
      try(var connection=connection()){
        var runner=new org.apache.ibatis.jdbc.ScriptRunner(connection);runner.setLogWriter(null);runner.setErrorLogWriter(null);runner.setStopOnError(true);
        for(String name:List.of("V012__wp01_t08_catalog_action.sql","V013__package_validation_inventory.sql","V014__package_removal.sql"))
          try(var script=Files.newBufferedReader(SourcePolicy.root().resolve("package-service/src/main/resources/db/migration/"+name))){runner.runScript(script);}
      }
      var pkg=start("package-service",root,evidence,packageSettings);children.add(pkg);awaitHttp(client,packageOrigin,pkg);
      var workbench=start("workbench-service",root,evidence,workbenchSettings);children.add(workbench);awaitHttp(client,workbenchOrigin,workbench);
      business.install(client,workbenchOrigin,facts);
      business.verifyPersistentFacts(facts);
      nginx=startNginx(nginxExe,nginxPrefix,mp,rp,wp,pp,pluginOrigin);awaitHttp(client,managementOrigin+"/missing",nginx);
      var artifactHashes=new LinkedHashMap<String,String>();
      for(String module:List.of("package-service","workbench-service","plugin-verifier"))artifactHashes.put(module,hashFile(SourcePolicy.root().resolve(module+"/target/"+module+"-0.1.0-SNAPSHOT.jar")));
      artifactHashes.put("nginx.exe",hashFile(Path.of(nginxExe)));
      try(var files=Files.walk(nginxPrefix.resolve("ui"))){for(var file:files.filter(Files::isRegularFile).toList()){
        if(!file.getFileName().toString().equals("workbench-runtime.json"))artifactHashes.put("ui/"+nginxPrefix.resolve("ui").relativize(file).toString().replace('\\','/'),hashFile(file));}}
      facts.put("executedArtifactSha256",artifactHashes);
      var privateConfig=Map.ofEntries(Map.entry("managementOrigin",managementOrigin),Map.entry("pluginOrigin",pluginOrigin),Map.entry("workbenchOrigin",workbenchOrigin),
          Map.entry("spaceId",business.space()),Map.entry("userToken",business.userToken()),Map.entry("evidenceFile",evidence.resolve("browser-facts.json").toString()),
          Map.entry("privateFailureFile",root.resolve("browser-private-error.txt").toString()),Map.entry("readerToken",readerToken),Map.entry("controlRoot",root.toString()),Map.entry("screenshotFile",evidence.resolve("management.png").toString()));
      Path input=root.resolve("browser-private.json");Files.writeString(input,json.writeValueAsString(privateConfig));
      var runner=new ProcessBuilder(Objects.requireNonNull(System.getProperty("t07.node")),"tests/acceptance/lifecycle-nginx-runner.mjs",input.toString())
          .directory(SourcePolicy.root().resolve("workbench-ui").toFile()).redirectErrorStream(true).redirectOutput(evidence.resolve("browser-runner.log").toFile()).start();children.add(runner);
      long until=System.nanoTime()+Duration.ofSeconds(180).toNanos();boolean stopped=false,restarted=false;
      while(runner.isAlive()&&System.nanoTime()<until){
        if(!stopped&&Files.exists(root.resolve("stop-package"))){stop(pkg);stopped=true;Files.writeString(root.resolve("package-down"),"stopped");}
        if(stopped&&!restarted&&Files.exists(root.resolve("restart-package"))){pkg=start("package-service",root,evidence,packageSettings);children.add(pkg);awaitHttp(client,packageOrigin,pkg);restarted=true;Files.writeString(root.resolve("package-restarted"),"ready");}
        Thread.sleep(100);
      }
      assertFalse(runner.isAlive(),"owned browser timeout");
      assertEquals(0,runner.exitValue(),"B2 did not complete; inspect sanitized browser facts, private details remain outside repository");
      var browser=json.readTree(Files.readString(evidence.resolve("browser-facts.json")));assertTrue(browser.path("complete").asBoolean());
      assertEquals(3,browser.path("sessions").size());var sessions=new ArrayList<Map<String,Object>>();
      for(var row:browser.path("sessions")){var proof=new LinkedHashMap<String,Object>();proof.put("sessionId",row.path("sessionId").asText());
        verifyPreviewFacts(row.path("sessionId").asText(),business.space(),proof);sessions.add(proof);}
      assertTrue(restarted);assertTrue(sessions.stream().anyMatch(proof->((List<?>)proof.get("workbenchAtomicAudit")).contains("SESSION_ACCESS_RESTRICTED")));
      try(var c=evidenceConnection();var q=c.prepareStatement("SELECT r.status,c.state,(SELECT COUNT(*) FROM package_validation_attempt a WHERE a.operation_id=c.operation_id),(SELECT COUNT(*) FROM package_validation_inventory i WHERE i.operation_id=c.operation_id) FROM package_removal_operation r JOIN operator_package_catalog c ON c.operation_id=r.catalog_operation_id WHERE r.space_id=? AND r.request_id=?")){
        q.setString(1,business.space());q.setString(2,browser.path("removalRequest").asText());try(var rows=q.executeQuery()){assertTrue(rows.next());assertEquals("REMOVED",rows.getString(1));assertEquals("REMOVED",rows.getString(2));assertEquals(2,rows.getInt(3));assertEquals(2,rows.getInt(4));assertFalse(rows.next());}}
      facts.put("closedSessions",sessions);facts.put("twoAttemptInventoriesRetained",true);facts.put("realServiceRestart",true);facts.put("complete",true);complete=true;
    }finally{
      stopNginx(nginx,nginxExe,nginxPrefix,root);
      for(var child:children)stop(child);Files.writeString(evidence.resolve("facts.json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(facts));
      if(complete&&business.mayRemovePrivateRoot()) {
        assertEquals(Path.of(System.getProperty("java.io.tmpdir")).toRealPath(),root.toRealPath().getParent());
        assertTrue(root.getFileName().toString().startsWith("gewu-t09-nginx-"));
        try(var paths=Files.walk(root)){for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}
      }
      else Files.writeString(evidence.resolve("retained-private-root.txt"),root.toString());
    }
  }
  Process startNginx(String exe,Path prefix,int management,int plugin,int workbench,int packages,String pluginOrigin) throws Exception {
    return startNginx(exe,prefix,management,plugin,workbench,packages,pluginOrigin,null);
  }
  Process startNginx(String exe,Path prefix,int management,int plugin,int workbench,int packages,String pluginOrigin,
      Integer control) throws Exception {
    return startNginx(exe,prefix,management,plugin,workbench,packages,pluginOrigin,control,null);
  }
  Process startNginx(String exe,Path prefix,int management,int plugin,int workbench,int packages,String pluginOrigin,
      Integer control,String graphSaveFaultPath) throws Exception {
    Files.createDirectory(prefix.resolve("logs"));Files.createDirectory(prefix.resolve("temp"));Path ui=Files.createDirectory(prefix.resolve("ui"));Path dist=SourcePolicy.root().resolve("workbench-ui/dist");
    try(var paths=Files.walk(dist)){for(var path:paths.toList()){Path target=ui.resolve(dist.relativize(path));if(Files.isDirectory(path))Files.createDirectories(target);else Files.copy(path,target);}}
    Files.writeString(ui.resolve("workbench-runtime.json"),json.writeValueAsString(Map.of("pluginOrigin",pluginOrigin)));
    String controlRoute = control == null ? "" : "location ^~ /api/control/ { proxy_pass http://127.0.0.1:" + control
        + "; proxy_set_header Host $http_host; proxy_set_header Cookie \"\";"
        + " proxy_set_header X-Gewu-Service-Authorization \"\"; proxy_cache off;"
        + " proxy_next_upstream off; proxy_read_timeout 70s; }";
    String graphSaveFault = "";
    if (graphSaveFaultPath != null) {
      if (!graphSaveFaultPath.matches("/api/workbench/spaces/[A-Za-z0-9._:-]+/graphs/[A-Za-z0-9._:-]+/saves")) {
        throw new IllegalArgumentException("exact owned graph save path required");
      }
      // 仅此测试图的保存触发真实网关超时，原操作查询及接续沿正常代理路由。
      graphSaveFault = "location = " + graphSaveFaultPath + " { proxy_pass http://127.0.0.1:" + workbench
          + "; proxy_set_header Host $host; proxy_next_upstream off; proxy_read_timeout 5s; }";
    }
    String conf="worker_processes 1;\npid nginx.pid;\nerror_log logs/error.log warn;\nevents { worker_connections 128; }\nhttp { access_log off; default_type application/octet-stream; types { text/html html; text/css css; application/javascript js; application/json json; }\n"
        +"server { listen 127.0.0.1:"+management+"; server_name localhost; root \""+ui.toString().replace('\\','/')+"\"; location / { try_files $uri $uri/ =404; } location /api/ { proxy_pass http://127.0.0.1:"+workbench+"; proxy_set_header Host $host; } "+controlRoute+" "+graphSaveFault+" }\n"
        +"server { listen 127.0.0.1:"+plugin+"; server_name 127.0.0.1; location / { return 404; } location /plugin/t06/ { proxy_pass http://127.0.0.1:"+packages+"; proxy_set_header Host $http_host; proxy_set_header Authorization \"\"; proxy_set_header Cookie \"\"; proxy_hide_header Set-Cookie; } }\n}";
    Files.writeString(prefix.resolve("nginx.conf"),conf);
    var check=new ProcessBuilder(exe,"-p",prefix.toString()+"/","-c","nginx.conf","-t").redirectErrorStream(true).redirectOutput(prefix.resolve("check.log").toFile()).start();assertTrue(check.waitFor(10,TimeUnit.SECONDS));assertEquals(0,check.exitValue());
    return new ProcessBuilder(exe,"-p",prefix.toString()+"/","-c","nginx.conf").directory(prefix.toFile()).redirectErrorStream(true).redirectOutput(prefix.resolve("process.log").toFile()).start();
  }
  static void stopNginx(Process nginx,String exe,Path prefix,Path root) throws Exception {
    if(nginx==null)return;
    var quit=new ProcessBuilder(exe,"-p",prefix.toString()+"/","-c","nginx.conf","-s","quit")
        .redirectErrorStream(true).redirectOutput(root.resolve("nginx-quit.log").toFile()).start();
    quit.waitFor(10,TimeUnit.SECONDS);nginx.waitFor(10,TimeUnit.SECONDS);
    if(nginx.isAlive()){nginx.descendants().forEach(ProcessHandle::destroy);stop(nginx);}
  }
  static String hashFile(Path file) throws Exception {
    var hash=java.security.MessageDigest.getInstance("SHA-256");try(var in=Files.newInputStream(file)){byte[] block=new byte[8192];for(int n;(n=in.read(block))!=-1;)hash.update(block,0,n);}return HexFormat.of().formatHex(hash.digest());
  }
  byte[] fixture(String managementOrigin) throws Exception {
    byte[] original=Files.readAllBytes(SourcePolicy.root().resolve("package-service/target/t05-b1-package.zip"));
    String page=Files.readString(SourcePolicy.root().resolve("workbench-ui/tests/acceptance/b2-page.html")).replace("__MANAGEMENT_ORIGIN__",json.writeValueAsString(managementOrigin));
    String schema="{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",\"type\":\"object\",\"required\":[\"factor\"],\"additionalProperties\":false,\"properties\":{\"factor\":{\"type\":\"string\",\"minLength\":1},\"large\":{\"type\":\"string\"},\"nullable\":{\"type\":[\"string\",\"null\"]}}}";
    return previewFixture(original,page,schema);
  }
  static byte[] previewFixture(byte[] original,String page,String schema) throws Exception {
    var result=new ByteArrayOutputStream();int changed=0;
    try(var in=new ZipInputStream(new ByteArrayInputStream(original));var out=new ZipOutputStream(result)){
      for(var entry=in.getNextEntry();entry!=null;entry=in.getNextEntry()){
        byte[] content=in.readAllBytes();
        if(entry.getName().equals("manifest.json")){String manifest=new String(content,StandardCharsets.UTF_8);assertTrue(manifest.contains("config.validate"));
          content=manifest.replace("\"mode\":\"iframe\"","\"mode\":\"iframe\",\"previewContextProfile\":\"PACKAGE_PREVIEW_V1\"").getBytes(StandardCharsets.UTF_8);changed++;}
        if(entry.getName().equals("frontend/index.html")){content=page.getBytes(StandardCharsets.UTF_8);changed++;}
        if(entry.getName().equals("schemas/config.schema.json")&&schema!=null){content=schema.getBytes(StandardCharsets.UTF_8);changed++;}
        out.putNextEntry(new ZipEntry(entry.getName()));out.write(content);out.closeEntry();
      }
    }assertEquals(schema==null?2:3,changed);return result.toByteArray();
  }
}

