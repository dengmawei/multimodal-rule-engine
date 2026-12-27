package io.gewu.platform.workbench.graph.application;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/** 显式选跑。仅在回环地址把浏览器请求送入原控制器，保留 HTTP 状态和正文。 */
class ScenarioPortsBrowserFixture {
  @ParameterizedTest
  @EnumSource(ScenarioForms.Kind.class)
  void browser(ScenarioForms.Kind kind, @TempDir Path root) throws Exception {
    assertTrue(Boolean.getBoolean("scenario.archives"), "需要实际算子包");
    var fixture = new ScenarioPlanningTest();
    fixture.root = root;
    try {
      fixture.start();
      fixture.browser(kind);
    } finally {
      fixture.stop();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"SAMPLES", "HELD"})
  void windowPanel(String metric, @TempDir Path root) throws Exception {
    assertTrue(Boolean.getBoolean("scenario.archives"), "需要实际算子包");
    var fixture = new ScenarioPlanningTest();
    fixture.root = root;
    try {
      fixture.start();
      fixture.windowPanel(metric);
    } finally {
      fixture.stop();
    }
  }

  static void run(Path root, MockMvc mvc, JsonNode request, String caller) throws Exception {
    run(root, mvc, request, caller, "", null);
  }

  static void run(Path root, MockMvc mvc, JsonNode request, String caller, String metric, String reader)
      throws Exception {
    Files.writeString(root.resolve("request.json"), request.toString());
    var gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    gateway.createContext("/api/workbench/", exchange -> {
      try (exchange) {
        var auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (!caller.equals(auth) && (reader == null || !reader.equals(auth))) {
          exchange.sendResponseHeaders(401, -1);
          return;
        }
        var path = exchange.getRequestURI();
        var call = MockMvcRequestBuilders.request(HttpMethod.valueOf(exchange.getRequestMethod()), path)
            .header("Authorization", auth).contentType("application/json")
            .content(exchange.getRequestBody().readAllBytes());
        try {
          var result = mvc.perform(call).andReturn().getResponse();
          var body = result.getContentAsByteArray();
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(result.getStatus(), body.length);
          exchange.getResponseBody().write(body);
        } catch (Exception failure) {
          failure.printStackTrace();
          exchange.sendResponseHeaders(500, -1);
        }
      }
    });
    gateway.start();
    try {
      var browser = new ProcessBuilder("node", "tests/acceptance/scenario-ports-proxy.mjs",
          root.toString(), Integer.toString(gateway.getAddress().getPort()), System.getProperty("scenario.nginx"), metric)
          .directory(Path.of("../workbench-ui").toFile()).redirectErrorStream(true)
          .redirectOutput(root.resolve("browser.log").toFile()).start();
      int result = browser.waitFor();
      var output = Files.readString(root.resolve("browser.log"), UTF_8);
      System.out.println(output);
      assertEquals(0, result, output);
    } finally {
      gateway.stop(0);
    }
  }
}
