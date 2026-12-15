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
class PreviewBrowserIT {
  final tools.jackson.databind.json.JsonMapper json=tools.jackson.databind.json.JsonMapper.builder().build();
  @Test @Timeout(240) void browserConfigurationValidationReloadAndCloseReachRealDurableFacts() throws Exception {
    run(false);
  }
  void run(boolean disableAfterReload) throws Exception {
    String suffix=UUID.randomUUID().toString();Path root=Files.createTempDirectory("gewu-t07-b2-");
    Path evidence=SourcePolicy.root().resolve("evidence/"+(disableAfterReload?"t08":"t06")+"/b2-"+suffix);Files.createDirectories(evidence);
    int pp=port(),wp;do{wp=port();}while(wp==pp);int mp;do{mp=port();}while(mp==pp||mp==wp);
    String packageOrigin="http://127.0.0.1:"+pp,workbenchOrigin="http://127.0.0.1:"+wp,managementOrigin="http://localhost:"+mp;
    var business=new B1InstallationScenario(root,evidence,suffix,fixture(managementOrigin));
    var facts=new LinkedHashMap<String,Object>();facts.put("scope","B2-real-services-browser-local-proxy-not-Nginx");
    var packageSettings=base(pp);business.configure(packageSettings);packageSettings.setProperty("gewu.t06.enabled","true");
    if(disableAfterReload)packageSettings.setProperty("gewu.t08.enabled","true");
    byte[] key=new byte[32];new java.security.SecureRandom().nextBytes(key);Path keyFile=root.resolve("resource.key");Files.write(keyFile,key);
    var preview=new Properties();preview.setProperty("management.origin",managementOrigin);preview.setProperty("plugin.origin",packageOrigin);
    preview.setProperty("resource.key-file",keyFile.toString());preview.setProperty("resource.temp-directory",Files.createDirectory(root.resolve("resources")).toString());
    packageSettings.setProperty("gewu.t06.runtime-file",save(root.resolve("preview.properties"),preview).toString());
    var proxy=new Properties();proxy.setProperty("service-bearer",business.serviceToken());proxy.setProperty("package-service-url",packageOrigin);
    var workbenchSettings=base(wp);workbenchSettings.setProperty("gewu.t02.proxy-enabled","true");workbenchSettings.setProperty("gewu.t05.proxy-enabled","true");
    if(disableAfterReload)workbenchSettings.setProperty("gewu.t08.proxy-enabled","true");
    workbenchSettings.setProperty("gewu.t06.workbench-enabled","true");workbenchSettings.setProperty("gewu.t02.proxy-file",save(root.resolve("proxy.properties"),proxy).toString());
    var sessionSettings=new Properties();sessionSettings.setProperty("connections.file",Objects.requireNonNull(System.getProperty("t02.connections")));
    sessionSettings.setProperty("service.actor",business.serviceActor());sessionSettings.setProperty("management.origin",managementOrigin);sessionSettings.setProperty("plugin.origin",packageOrigin);
    sessionSettings.setProperty("reconcile.delay-millis","200");workbenchSettings.setProperty("gewu.t06.workbench-file",save(root.resolve("sessions.properties"),sessionSettings).toString());
    var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();var children=new ArrayList<Process>();boolean complete=false;
    try {
      preparePreviewSchema();
      if(disableAfterReload)try(var connection=connection();var script=Files.newBufferedReader(SourcePolicy.root().resolve("package-service/src/main/resources/db/migration/V012__wp01_t08_catalog_action.sql"))){
        var runner=new org.apache.ibatis.jdbc.ScriptRunner(connection);runner.setLogWriter(null);runner.setErrorLogWriter(null);runner.setStopOnError(true);runner.runScript(script);
      }
      var pkg=start("package-service",root,evidence,packageSettings);children.add(pkg);awaitHttp(client,packageOrigin,pkg);
      var workbench=start("workbench-service",root,evidence,workbenchSettings);children.add(workbench);awaitHttp(client,workbenchOrigin,workbench);
      business.install(client,workbenchOrigin,facts);
      var privateConfig=Map.of("managementOrigin",managementOrigin,"pluginOrigin",packageOrigin,"workbenchOrigin",workbenchOrigin,
          "spaceId",business.space(),"userToken",business.userToken(),"evidenceFile",evidence.resolve("browser-facts.json").toString(),
          "privateFailureFile",root.resolve("browser-private-error.txt").toString(),"disableAfterReload",disableAfterReload,"packageDigest",business.digest());
      Path input=root.resolve("browser-private.json");Files.writeString(input,json.writeValueAsString(privateConfig));
      var runner=new ProcessBuilder(Objects.requireNonNull(System.getProperty("t07.node")),"tests/acceptance/b2-runner.mjs",input.toString())
          .directory(SourcePolicy.root().resolve("workbench-ui").toFile()).redirectErrorStream(true).redirectOutput(evidence.resolve("browser-runner.log").toFile()).start();children.add(runner);
      assertTrue(runner.waitFor(100,TimeUnit.SECONDS),"owned B2 browser runner timeout");
      assertEquals(0,runner.exitValue(),"B2 did not complete; inspect sanitized browser facts, private details remain outside repository");
      var browser=json.readTree(Files.readString(evidence.resolve("browser-facts.json")));assertTrue(browser.path("complete").asBoolean());
      assertEquals(2,browser.path("sessions").size());var sessions=new ArrayList<Map<String,Object>>();
      for(var row:browser.path("sessions")){var proof=new LinkedHashMap<String,Object>();proof.put("sessionId",row.path("sessionId").asText());
        verifyPreviewFacts(row.path("sessionId").asText(),business.space(),proof);sessions.add(proof);}
      if(disableAfterReload){
        var action=browser.path("disableAction");assertEquals("SUCCEEDED",action.path("status").asText());
        try(var connection=connection();var query=connection.prepareStatement("SELECT c.state,c.catalog_generation,a.accepted_generation,a.status,(SELECT COUNT(*) FROM package_operation_audit i WHERE i.operation_id=a.operation_id AND i.event_type='CATALOG_DISABLED') AS audit_count FROM package_catalog_action a JOIN operator_package_catalog c ON c.operation_id=a.catalog_operation_id AND c.space_id=a.space_id WHERE a.space_id=? AND a.operation_id=?")){
          query.setString(1,business.space());query.setString(2,action.path("operationId").asText());
          try(var rows=query.executeQuery()){assertTrue(rows.next());assertEquals("DISABLED",rows.getString(1));assertEquals(rows.getLong(2),rows.getLong(3));assertEquals("SUCCEEDED",rows.getString(4));assertEquals(1,rows.getInt(5));assertFalse(rows.next());}
        }
        assertTrue(sessions.stream().anyMatch(proof->((List<?>)proof.get("workbenchAtomicAudit")).contains("SESSION_ACCESS_RESTRICTED")));
        facts.put("disableOperationId",action.path("operationId").asText());facts.put("durableDisableAndReadOnlyVerified",true);
      }
      facts.put("closedSessions",sessions);business.verifyPersistentFacts(facts);facts.put("complete",true);complete=true;
    }finally{
      for(var child:children)stop(child);Files.writeString(evidence.resolve("facts.json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(facts));
      if(complete&&business.mayRemovePrivateRoot()) {
        assertEquals(Path.of(System.getProperty("java.io.tmpdir")).toRealPath(),root.toRealPath().getParent());
        assertTrue(root.getFileName().toString().startsWith("gewu-t07-b2-"));
        try(var paths=Files.walk(root)){for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}
      }
      else Files.writeString(evidence.resolve("retained-private-root.txt"),root.toString());
    }
  }
  byte[] fixture(String managementOrigin) throws Exception {
    byte[] original=Files.readAllBytes(SourcePolicy.root().resolve("package-service/target/t05-b1-package.zip"));
    String page=Files.readString(SourcePolicy.root().resolve("workbench-ui/tests/acceptance/b2-page.html")).replace("__MANAGEMENT_ORIGIN__",json.writeValueAsString(managementOrigin));
    String schema="{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",\"type\":\"object\",\"required\":[\"factor\"],\"additionalProperties\":false,\"properties\":{\"factor\":{\"type\":\"string\",\"minLength\":1},\"large\":{\"type\":\"string\"},\"nullable\":{\"type\":[\"string\",\"null\"]}}}";
    var result=new ByteArrayOutputStream();int changed=0;
    try(var in=new ZipInputStream(new ByteArrayInputStream(original));var out=new ZipOutputStream(result)){
      for(var entry=in.getNextEntry();entry!=null;entry=in.getNextEntry()){
        byte[] content=in.readAllBytes();
        if(entry.getName().equals("manifest.json")){String manifest=new String(content,StandardCharsets.UTF_8);assertTrue(manifest.contains("config.validate"));
          content=manifest.replace("\"mode\":\"iframe\"","\"mode\":\"iframe\",\"previewContextProfile\":\"PACKAGE_PREVIEW_V1\"").getBytes(StandardCharsets.UTF_8);changed++;}
        if(entry.getName().equals("frontend/index.html")){content=page.getBytes(StandardCharsets.UTF_8);changed++;}
        if(entry.getName().equals("schemas/config.schema.json")){content=schema.getBytes(StandardCharsets.UTF_8);changed++;}
        out.putNextEntry(new ZipEntry(entry.getName()));out.write(content);out.closeEntry();
      }
    }assertEquals(3,changed);return result.toByteArray();
  }
}
