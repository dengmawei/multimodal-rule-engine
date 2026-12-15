package io.gewu.platform.workbench.preview;

import static org.junit.jupiter.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.workbench.admission.PackageServiceLocator;
import io.gewu.platform.workbench.preview.application.*;
import io.gewu.platform.workbench.preview.client.HttpPackagePreviewClient;
import io.gewu.platform.workbench.preview.domain.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Real HTTP transport to a protocol fixture; no claim of package-service persistence. */
class HttpPackagePreviewClientTest {
  final String user="Bearer isolated-user-token-32-characters-long";
  final String credential="isolated-service-token-32-characters-long";
  final PreviewIdentity identity=new PreviewIdentity("tenant","org","space","user","workbench",10000,false);
  final PreviewSession session=PreviewSession.proposed(identity,"request",PackageDigest.ofBytes(new byte[]{1}).value(),1,5000);
  HttpPackagePreviewClient client(HttpServer server, Duration timeout) {
    var p=new Properties(); p.setProperty("package-service-url","http://127.0.0.1:"+server.getAddress().getPort());
    return new HttpPackagePreviewClient(new PackageServiceLocator(p,null),"workbench",credential,timeout);
  }
  static void reply(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws java.io.IOException {
    byte[] bytes=body.getBytes(StandardCharsets.UTF_8); exchange.getResponseHeaders().add("Content-Type","application/json");
    exchange.sendResponseHeaders(status,bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
  }
  @Test void configurationTransportBindsResultToExactRequestAndRejectsForeignResult() throws Exception {
    var request=new PreviewConfigCheck("check",session.pageInstanceId(),session.nodeId(),session.digest(),"1","0","{\"factor\":\"0.01\"}");
    var bad=new java.util.concurrent.atomic.AtomicBoolean();
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/api/t07/spaces/space/previews/"+session.grantId()+"/configuration-checks",exchange->{
      assertEquals(user,exchange.getRequestHeaders().getFirst("Authorization"));
      assertEquals("Bearer "+credential,exchange.getRequestHeaders().getFirst("X-Gewu-Service-Authorization"));
      var json=tools.jackson.databind.json.JsonMapper.builder().build();
      var body=json.readTree(exchange.getRequestBody());assertEquals(request.configJson(),body.get("configJson").stringValue());assertFalse(body.has("nodeId"));
      var result=new LinkedHashMap<String,String>(request.packageRequest(session));result.remove("configJson");
      result.put("configDigest",request.configDigest());result.put("profile","wp01-preview-schema-1");result.put("status","VALID");
      result.put("keyword","");result.put("instancePointer","");result.put("schemaPointer","");if(bad.get())result.put("sessionId","foreign");
      reply(exchange,200,json.writeValueAsString(result));
    });server.start();
    try{var client=client(server,Duration.ofSeconds(2));assertEquals("VALID",client.validateConfiguration(user,session,request).get("status"));
      bad.set(true);assertEquals("PACKAGE_PROTOCOL_INVALID",assertThrows(PreviewException.class,()->client.validateConfiguration(user,session,request)).code());}
    finally{server.stop(0);}
  }
  @Test void verifiedProjectionStableGrantAndServiceOnlyCloseUseExactProtocol() throws Exception {
    var calls=new AtomicInteger();
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/api/t06/spaces/space",exchange -> {
      calls.incrementAndGet(); assertEquals("Bearer "+credential,exchange.getRequestHeaders().getFirst("X-Gewu-Service-Authorization"));
      String path=exchange.getRequestURI().getPath();
      if (path.endsWith("/close")) {
        assertNull(exchange.getRequestHeaders().getFirst("Authorization"));
        reply(exchange,202,"{\"grantId\":\""+session.grantId()+"\",\"state\":\"REVOKED\",\"resourceReadsPending\":true}");
      } else if (path.endsWith("preview-authorizations")) {
        assertEquals(user,exchange.getRequestHeaders().getFirst("Authorization"));
        reply(exchange,200,"{\"tenantId\":\"tenant\",\"orgId\":\"org\",\"spaceId\":\"space\",\"actorId\":\"user\",\"serviceActor\":\"workbench\",\"validUntilMillis\":\"10000\",\"readOnly\":false}");
      } else {
        assertEquals(user,exchange.getRequestHeaders().getFirst("Authorization"));
        if (exchange.getRequestMethod().equals("POST")) {
          String body=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
          assertTrue(body.contains("\"requestId\":\""+session.sessionId()+"\""));
          assertFalse(body.contains("actorId"));
        } else assertTrue(path.endsWith("/preview-requests/"+session.sessionId()));
        reply(exchange,200,"{\"grantId\":\""+session.grantId()+"\",\"spaceId\":\"space\",\"sessionId\":\""+session.sessionId()
            +"\",\"pageInstanceId\":\""+session.pageInstanceId()+"\",\"packageDigest\":\""+session.digest()
            +"\",\"expiresAtMillis\":\"4500\",\"readOnly\":false,\"state\":\"ACTIVE\",\"resourceAccess\":\"READY\",\"resourceCredential\":\""+"A".repeat(43)+"\"}");
      }
    }); server.start();
    try {
      var client=client(server,Duration.ofSeconds(2));
      assertEquals(identity,client.authorize(user,"space"));
      assertEquals(session.grantId(),client.open(user,session).grantId());
      assertEquals("READY",client.query(user,session).resourceAccess());
      assertTrue(client.close(session).resourceReadsPending()); assertEquals(4,calls.get());
    } finally { server.stop(0); }
  }
  @Test void redirectsOversizedBodiesAndUnknownFieldsAreNotAcceptedOrRetried() throws Exception {
    for (String mode : List.of("redirect","oversized","unknown")) {
      var calls=new AtomicInteger(); var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
      server.createContext("/",exchange -> {
        calls.incrementAndGet();
        if (mode.equals("redirect")) { exchange.getResponseHeaders().add("Location","/other"); reply(exchange,302,"{}"); }
        else if (mode.equals("oversized")) reply(exchange,200,"x".repeat(70000));
        else reply(exchange,200,"{\"actorId\":\"user\",\"unknown\":true}");
      }); server.start();
      try {
        var error=assertThrows(PreviewException.class,() -> client(server,Duration.ofSeconds(2)).authorize(user,"space"));
        assertTrue(error.status()>=500); assertEquals(1,calls.get());
      } finally { server.stop(0); }
    }
  }
  @Test void bodyTimeoutIsBoundedAndNeverReplaysMutation() throws Exception {
    var calls=new AtomicInteger(); var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/",exchange -> {
      calls.incrementAndGet(); exchange.sendResponseHeaders(200,1000);
      exchange.getResponseBody().write('{'); exchange.getResponseBody().flush();
      try { Thread.sleep(1500); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
      exchange.close();
    }); server.start();
    try {
      long started=System.nanoTime();
      assertThrows(PreviewException.class,() -> client(server,Duration.ofMillis(200)).open(user,session));
      assertTrue(Duration.ofNanos(System.nanoTime()-started).toMillis()<1200); assertEquals(1,calls.get());
    } finally { server.stop(0); }
  }
}
