package io.gewu.platform.servicehttp;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class FeignJsonTransportTest {
  @Test
  void keepsRawResponseStatusHeadersAndUtf8Body() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var observed = new AtomicReference<String>();
    server.createContext("/internal/package", call -> {
      try (call) {
        observed.set(call.getRequestMethod() + " " + call.getRequestURI() + " "
            + call.getRequestHeaders().getFirst("X-Gewu-Service-Authorization") + " "
            + new String(call.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        byte[] reply = "{\"accepted\":true}".getBytes(StandardCharsets.UTF_8);
        call.getResponseHeaders().set("Content-Type", "application/json");
        call.sendResponseHeaders(201, reply.length);
        call.getResponseBody().write(reply);
      }
    });
    server.start();
    try {
      var duration = Duration.ofSeconds(2);
      var transport = new FeignJsonTransport(duration);
      var response = transport.send("POST", url(server, "/internal/package?id=42"),
          Map.of("X-Gewu-Service-Authorization", "test-service-token", "Content-Type", "application/json"),
          "{\"label\":\"样本\"}", duration, 128);
      assertEquals("POST /internal/package?id=42 test-service-token {\"label\":\"样本\"}", observed.get());
      assertEquals(201, response.statusCode());
      assertEquals("application/json", response.headers().firstValue("Content-Type").orElseThrow());
      assertEquals("{\"accepted\":true}", new String(response.body(), StandardCharsets.UTF_8));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void doesNotFollowRedirectsOrRetryAnOversizedResponse() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var oversize = new AtomicInteger();
    var redirected = new AtomicInteger();
    server.createContext("/redirect", call -> {
      try (call) {
        call.getResponseHeaders().set("Location", "/redirected");
        call.sendResponseHeaders(307, -1);
      }
    });
    server.createContext("/redirected", call -> {
      try (call) {
        redirected.incrementAndGet();
        call.sendResponseHeaders(200, -1);
      }
    });
    server.createContext("/large", call -> {
      try (call) {
        oversize.incrementAndGet();
        call.sendResponseHeaders(200, 64);
        call.getResponseBody().write(new byte[64]);
      }
    });
    server.start();
    try {
      var duration = Duration.ofSeconds(2);
      var transport = new FeignJsonTransport(duration);
      assertEquals(307, transport.send("GET", url(server, "/redirect"), Map.of(), "", duration, 32).statusCode());
      assertThrows(IOException.class, () ->
          transport.send("GET", url(server, "/large"), Map.of(), "", duration, 32));
      assertEquals(0, redirected.get());
      assertEquals(1, oversize.get());
    } finally {
      server.stop(0);
    }
  }

  private static URI url(HttpServer server, String path) {
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
  }
}
