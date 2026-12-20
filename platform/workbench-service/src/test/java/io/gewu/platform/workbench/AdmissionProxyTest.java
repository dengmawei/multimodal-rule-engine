package io.gewu.platform.workbench;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.workbench.admission.AdmissionProxy;
import java.net.*;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.*;

class AdmissionProxyTest {
  @TempDir Path temp;

  @Test void catalogDisableRoutesAreOptInAndPreserveIdentityAndUnknownResults() throws Exception {
    var calls=new AtomicInteger();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/api/t08",exchange->{
      calls.incrementAndGet();assertEquals("Bearer user-token",exchange.getRequestHeaders().getFirst("Authorization"));
      assertEquals("Bearer service-test-token-32-characters-long",exchange.getRequestHeaders().getFirst("X-Gewu-Service-Authorization"));
      var bytes=exchange.getRequestBody().readAllBytes();if(exchange.getRequestMethod().equals("POST"))assertEquals("{\"requestId\":\"original\"}",new String(bytes,java.nio.charset.StandardCharsets.UTF_8));
      byte[] response="{\"code\":\"CATALOG_ACTION_RESULT_UNKNOWN\"}".getBytes();exchange.sendResponseHeaders(503,response.length);exchange.getResponseBody().write(response);exchange.close();
    });server.start();
    try {
      Path config=temp.resolve("catalog-proxy.properties");Files.writeString(config,"package-service-url=http://127.0.0.1:"+server.getAddress().getPort()+"\nservice-bearer=service-test-token-32-characters-long\n");
      var env=new MockEnvironment().withProperty("gewu.t02.proxy-file",config.toString()).withProperty("gewu.t05.proxy-enabled","true");env.setActiveProfiles("t02-isolated-test");
      String route="/api/t08/spaces/space/catalog/sha256:"+"a".repeat(64)+"/disable";
      var request=new MockHttpServletRequest("POST",route);request.addHeader("Authorization","Bearer user-token");request.setContent("{\"requestId\":\"original\"}".getBytes());
      var disabled=new MockHttpServletResponse();new AdmissionProxy(env).forward(request,disabled);assertEquals(400,disabled.getStatus());assertEquals(0,calls.get());
      env.setProperty("gewu.t08.proxy-enabled","true");var proxy=new AdmissionProxy(env);var response=new MockHttpServletResponse();proxy.forward(request,response);
      assertEquals(503,response.getStatus());assertEquals(1,calls.get());
      var query=new MockHttpServletRequest("GET","/api/t08/spaces/space/action-requests/original");query.addHeader("Authorization","Bearer user-token");
      proxy.forward(query,new MockHttpServletResponse());assertEquals(2,calls.get());
      var forbidden=new MockHttpServletRequest("POST",route.replace("disable","publish"));forbidden.addHeader("Authorization","Bearer user-token");
      var rejected=new MockHttpServletResponse();proxy.forward(forbidden,rejected);assertEquals(400,rejected.getStatus());assertEquals(2,calls.get());
      for(String removalPath:java.util.List.of(route.replace("disable","remove"),"/api/t08/spaces/space/removal-requests/original","/api/t08/spaces/space/removals/operation")){
        var next=new MockHttpServletRequest(removalPath.endsWith("remove")?"POST":"GET",removalPath);next.addHeader("Authorization","Bearer user-token");next.setContent("{\"requestId\":\"original\"}".getBytes());
        var unknown=new MockHttpServletResponse();proxy.forward(next,unknown);assertEquals(503,unknown.getStatus());
      }
      assertEquals(5,calls.get());
      for (String action : java.util.List.of("LIST","RECOMMEND","RESTRICT","UNKNOWN")) {
        var version = new MockHttpServletRequest("POST", route.replace("disable", "versions/" + action));
        version.addHeader("Authorization","Bearer user-token");
        version.setContent("{\"requestId\":\"original\"}".getBytes());
        var receipt = new MockHttpServletResponse();
        proxy.forward(version, receipt);
        assertEquals(action.equals("UNKNOWN") ? 400 : 503, receipt.getStatus());
      }
      assertEquals(8,calls.get());
    } finally{server.stop(0);}
  }

  @Test
  void directoryPagesDescriptorsAndHistoricalReportsForwardOnlyControlledQueries()
      throws Exception {
    var calls = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/t05",
        e -> {
          calls.incrementAndGet();
          if (e.getRequestURI().getPath().endsWith("/catalog"))
            assertEquals("limit=2&after=after-1", e.getRequestURI().getRawQuery());
          e.sendResponseHeaders(200, 2);
          e.getResponseBody().write("{}".getBytes());
          e.close();
        });
    server.start();
    try {
      Path config = temp.resolve("directory-proxy.properties");
      Files.writeString(
          config,
          "package-service-url=http://127.0.0.1:"
              + server.getAddress().getPort()
              + "\nservice-bearer=service-test-token-32-characters-long\n");
      var env =
          new MockEnvironment()
              .withProperty("gewu.t02.proxy-file", config.toString())
              .withProperty("gewu.t05.proxy-enabled", "true");
      env.setActiveProfiles("t02-isolated-test");
      var proxy = new AdmissionProxy(env);
      String base = "/api/t05/spaces/space";
      String digest = "sha256:" + "a".repeat(64);
      for (String path :
          java.util.List.of(
              "/catalog",
              "/catalog/" + digest + "/descriptor",
              "/installations/op/attempts",
              "/installations/op/attempts/old/report")) {
        var request = new MockHttpServletRequest("GET", base + path);
        request.addHeader("Authorization", "Bearer user-token");
        if (path.equals("/catalog")) {
          request.setQueryString("limit=2&after=after-1");
          request.setParameter("limit", "2");
          request.setParameter("after", "after-1");
        }
        var response = new MockHttpServletResponse();
        proxy.forward(request, response);
        assertEquals(200, response.getStatus(), path);
      }
      for (String parameter : java.util.List.of("includePrivate", "limit", "after")) {
        var request = new MockHttpServletRequest("GET", base + "/catalog");
        request.addHeader("Authorization", "Bearer user-token");
        request.setQueryString(parameter + "=invalid");
        request.setParameter(parameter, "../bad");
        var response = new MockHttpServletResponse();
        proxy.forward(request, response);
        assertEquals(400, response.getStatus());
      }
      assertEquals(4, calls.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void installationRoutesAreExplicitAndCannotForwardInternalStateMutations() throws Exception {
    var calls = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/t05",
        e -> {
          calls.incrementAndGet();
          assertEquals(
              "Bearer service-test-token-32-characters-long",
              e.getRequestHeaders().getFirst("X-Gewu-Service-Authorization"));
          e.getRequestBody().readAllBytes();
          byte[] bytes = "{\"accepted\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
          e.sendResponseHeaders(202, bytes.length);
          e.getResponseBody().write(bytes);
          e.close();
        });
    server.start();
    try {
      Path p = temp.resolve("proxy.properties");
      Files.writeString(
          p,
          "package-service-url=http://127.0.0.1:"
              + server.getAddress().getPort()
              + "\nservice-bearer=service-test-token-32-characters-long\n");
      var env =
          new MockEnvironment()
              .withProperty("gewu.t02.proxy-file", p.toString())
              .withProperty("gewu.t05.proxy-enabled", "true");
      env.setActiveProfiles("t02-isolated-test");
      var proxy = new AdmissionProxy(env);
      for (String path :
          java.util.List.of(
              "/api/t05/spaces/space/installations",
              "/api/t05/spaces/space/installations/op/cancel",
              "/api/t05/spaces/space/installations/op/revalidate")) {
        var request = new MockHttpServletRequest("POST", path);
        request.addHeader("Authorization", "Bearer user-token");
        request.setContent("{}".getBytes());
        var response = new MockHttpServletResponse();
        proxy.forward(request, response);
        assertEquals(202, response.getStatus(), path);
      }
      for (String suffix : java.util.List.of("publish", "reject", "claim", "finishCleanup")) {
        var response = new MockHttpServletResponse();
        proxy.forward(
            new MockHttpServletRequest("POST", "/api/t05/spaces/space/installations/op/" + suffix),
            response);
        assertEquals(400, response.getStatus());
      }
      assertEquals(3, calls.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void fixedProxyPreservesUserAndAddsServiceCredentialWithoutFollowingRedirect() throws Exception {
    var calls = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/t02/uploads",
        e -> {
          calls.incrementAndGet();
          assertEquals("Bearer user-token", e.getRequestHeaders().getFirst("Authorization"));
          assertEquals(
              "Bearer service-test-token-32-characters-long",
              e.getRequestHeaders().getFirst("X-Gewu-Service-Authorization"));
          e.getRequestBody().readAllBytes();
          e.getResponseHeaders().set("Location", "http://127.0.0.1:1/steal");
          e.sendResponseHeaders(302, -1);
          e.close();
        });
    server.start();
    try {
      Path p = temp.resolve("proxy.properties");
      Files.writeString(
          p,
          "package-service-url=http://127.0.0.1:"
              + server.getAddress().getPort()
              + "\nservice-bearer=service-test-token-32-characters-long\n");
      var env = new MockEnvironment().withProperty("gewu.t02.proxy-file", p.toString());
      env.setActiveProfiles("t02-isolated-test");
      var proxy = new AdmissionProxy(env);
      var r = new MockHttpServletRequest("POST", "/api/t02/uploads");
      r.addHeader("Authorization", "Bearer user-token");
      r.addHeader("X-Gewu-Service-Authorization", "Bearer attacker");
      r.setContent("{}".getBytes());
      var out = new MockHttpServletResponse();
      proxy.forward(r, out);
      assertEquals(502, out.getStatus());
      assertEquals(1, calls.get());
      var invalid = new MockHttpServletRequest("POST", "/api/t02/spaces/a/operations/b/arbitrary");
      var denied = new MockHttpServletResponse();
      proxy.forward(invalid, denied);
      assertEquals(400, denied.getStatus());
      assertEquals(1, calls.get());
    } finally {
      server.stop(0);
    }
  }
}
