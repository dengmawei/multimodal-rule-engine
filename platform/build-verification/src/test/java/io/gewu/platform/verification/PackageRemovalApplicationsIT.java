package io.gewu.platform.verification;

import static org.junit.jupiter.api.Assertions.*;
import static io.gewu.platform.verification.PreviewApplicationsIT.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;

/** 两个实际服务制品 + MySQL/MinIO；不将直接 HTTP 验证标为浏览器或 Nginx 验证。 */
class PackageRemovalApplicationsIT {
  @Test @Timeout(240) void removalClosesOldPreviewAndTombstoneSurvivesPackageServiceRestart() throws Exception {
    var json=tools.jackson.databind.json.JsonMapper.builder().build();String suffix=UUID.randomUUID().toString();
    Path root=Files.createTempDirectory("gewu-removal-apps-"),evidence=Files.createDirectories(SourcePolicy.root().resolve("evidence/t08/removal-apps-"+suffix));
    int pp=port(),wp;do{wp=port();}while(pp==wp);String pkg="http://127.0.0.1:"+pp,web="http://127.0.0.1:"+wp;
    var business=new B1InstallationScenario(root,evidence,suffix,new PreviewBrowserIT().fixture(web));
    var settings=base(pp);business.configure(settings);settings.setProperty("gewu.t06.enabled","true");settings.setProperty("gewu.t08.enabled","true");settings.setProperty("gewu.package-removal.enabled","true");
    var preview=new Properties();preview.setProperty("management.origin",web);preview.setProperty("plugin.origin",pkg);
    byte[] key=new byte[32];new java.security.SecureRandom().nextBytes(key);Path keyFile=root.resolve("resource.key");Files.write(keyFile,key);
    preview.setProperty("resource.key-file",keyFile.toString());preview.setProperty("resource.temp-directory",Files.createDirectory(root.resolve("resources")).toString());
    settings.setProperty("gewu.t06.runtime-file",save(root.resolve("preview.properties"),preview).toString());
    var proxy=new Properties();proxy.setProperty("service-bearer",business.serviceToken());proxy.setProperty("package-service-url",pkg);
    var workbench=base(wp);workbench.setProperty("gewu.t02.proxy-enabled","true");workbench.setProperty("gewu.t05.proxy-enabled","true");workbench.setProperty("gewu.t08.proxy-enabled","true");
    workbench.setProperty("gewu.t06.workbench-enabled","true");workbench.setProperty("gewu.t02.proxy-file",save(root.resolve("proxy.properties"),proxy).toString());
    var session=new Properties();session.setProperty("connections.file",System.getProperty("t02.connections"));session.setProperty("service.actor",business.serviceActor());
    session.setProperty("management.origin",web);session.setProperty("plugin.origin",pkg);session.setProperty("reconcile.delay-millis","200");
    workbench.setProperty("gewu.t06.workbench-file",save(root.resolve("sessions.properties"),session).toString());
    var facts=new LinkedHashMap<String,Object>();facts.put("scope","real-two-services-not-browser-or-nginx");var processes=new ArrayList<Process>();boolean complete=false;
    var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    try {
      preparePreviewSchema();try(var connection=connection()){
        var runner=new org.apache.ibatis.jdbc.ScriptRunner(connection);runner.setLogWriter(null);runner.setErrorLogWriter(null);runner.setStopOnError(true);
        for(String name:List.of("V012__wp01_t08_catalog_action.sql","V013__package_validation_inventory.sql","V014__package_removal.sql"))
          try(var file=Files.newBufferedReader(SourcePolicy.root().resolve("package-service/src/main/resources/db/migration/"+name))){runner.runScript(file);}
      }
      var packageProcess=start("package-service",root,evidence,settings);processes.add(packageProcess);awaitHttp(client,pkg,packageProcess);
      var pageProcess=start("workbench-service",root,evidence,workbench);processes.add(pageProcess);awaitHttp(client,web,pageProcess);
      business.install(client,web,facts);business.verifyPersistentFacts(facts);
      var directory=business.call(client,web+"/api/t05/spaces/"+business.space()+"/catalog/"+business.digest(),"GET","");assertEquals(200,directory.statusCode());
      String generation=new io.gewu.platform.json.TransportJsonCodec().read(directory.body(),io.gewu.platform.contracts.InstallContracts.OperationSnapshot.class).catalogGeneration().value();
      String base=web+"/api/workbench/spaces/"+business.space();
      var opened=business.call(client,base+"/preview-sessions","POST",json.writeValueAsString(Map.of("requestId",suffix,"packageDigest",business.digest(),"expectedGeneration",generation)));
      assertEquals(200,opened.statusCode());var page=json.readTree(opened.body());assertEquals("ACTIVE",page.path("phase").asText());
      String sessionId=page.path("sessionId").asText(),resource=page.path("resourceBase").asText()+"frontend/index.html";
      assertEquals(200,client.send(HttpRequest.newBuilder(URI.create(resource)).GET().build(),HttpResponse.BodyHandlers.discarding()).statusCode());
      String api=web+"/api/t08/spaces/"+business.space(),request=UUID.randomUUID().toString();
      String body=json.writeValueAsString(Map.of("requestId",request,"expectedGeneration",generation,"reason","本轮双服务精确移除"));
      var accepted=business.call(client,api+"/catalog/"+business.digest()+"/remove","POST",body);assertEquals(202,accepted.statusCode());
      String operation=json.readTree(accepted.body()).path("operationId").asText();facts.put("removalOperation",operation);facts.put("removalRequest",request);
      long deadline=System.nanoTime()+Duration.ofSeconds(40).toNanos();boolean removed=false,closed=false;
      while(System.nanoTime()<deadline){
        var queried=business.call(client,api+"/removal-requests/"+request,"GET","");assertEquals(200,queried.statusCode());removed=json.readTree(queried.body()).path("status").asText().equals("REMOVED");
        var status=business.call(client,base+"/preview-sessions/"+sessionId,"GET","");assertEquals(200,status.statusCode());closed=json.readTree(status.body()).path("phase").asText().equals("CLOSED");
        if(removed&&closed)break;Thread.sleep(150);
      }
      assertTrue(removed);assertTrue(closed);verifyPreviewFacts(sessionId,business.space(),facts);
      assertEquals(409,client.send(HttpRequest.newBuilder(URI.create(resource)).GET().build(),HttpResponse.BodyHandlers.discarding()).statusCode());
      stop(packageProcess);packageProcess=start("package-service",root,evidence,settings);processes.add(packageProcess);awaitHttp(client,pkg,packageProcess);
      var replay=business.call(client,api+"/catalog/"+business.digest()+"/remove","POST",body);assertEquals(202,replay.statusCode());
      var result=json.readTree(replay.body());assertEquals(operation,result.path("operationId").asText());assertEquals("REMOVED",result.path("status").asText());
      facts.put("oldSessionClosed",true);facts.put("tombstoneAfterActualServiceRestart",true);facts.put("complete",true);complete=true;
    } finally {
      for(var process:processes)stop(process);Files.writeString(evidence.resolve("facts.json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(facts));
      if(complete){
        assertEquals(Path.of(System.getProperty("java.io.tmpdir")).toRealPath(),root.toRealPath().getParent());assertTrue(root.getFileName().toString().startsWith("gewu-removal-apps-"));
        try(var files=Files.walk(root)){for(var file:files.sorted(Comparator.reverseOrder()).toList())Files.delete(file);}
      }else Files.writeString(evidence.resolve("retained-private-root.txt"),root.toString());
    }
  }
}
