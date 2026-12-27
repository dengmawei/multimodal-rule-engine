package io.gewu.platform.workbench.preview.trial;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.WorkbenchMessages.GraphRef;
import io.gewu.platform.workbench.graph.api.*;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 在独立归档内复用窗口联验的来源、目录、行存储和真实两阶段规划。回环网关只转换本次随机凭据。 */
class CanvasTrialIT {
  @ParameterizedTest
  @ValueSource(strings={"strict","missing","timely"})
  void canvas(String name) throws Exception {
    var root = Files.createDirectory(Path.of(System.getenv("CANVAS_RUN"), name));
    var attached = !name.equals("missing");
    var strict = name.equals("strict");
    var panels = Boolean.parseBoolean(System.getenv("TRIAL_PANELS"));
    try (var packages = new WindowTrialPackages(root)) {
      var rows = new WindowTrialRows();
      var host = new WindowFormTrialIT.Host();
      var authority = new GraphSaveCoordinator(rows.saves, packages, Clock.systemUTC());
      // 目录只提供与归档同窗输出类型一致的标量映射。没有地址、写授权或发送器。
      var rotated = new AtomicBoolean();
      var points = panels ? new GraphPointBindings(host, () -> "", () -> write(List.of(Map.of(
          "id", "window-mean", "spaceId", ACTOR.spaceId(), "objectId", "U01", "kind", "HTTP",
          "memberIds", List.of("P101", "P102"), "bindingRevision", rotated.get() ? "4" : "3",
          "fields", Map.of("mean", Map.of("type", "DECIMAL:42:18", "unit", "℃")))))) : new GraphPointBindings(host);
      // 仅完整策略演练使用场景联验的可信标记授权，精确绑定同一快照。无来源分支不提供来源适配器。
      var service = new GraphWorkbenchService(rows.drafts, rows.saves, authority, packages.client,
          new GraphSemanticAnalyzer(), new StagePlanner(), null, Duration.ofSeconds(75),
          points, null, () -> strict ? host.grants().replace("\"NONE\"", "\"VERIFIED_MARKER\"")
              : host.grants(), attached ? Optional.of(host) : Optional.empty());
      var preparation = new GraphRunPreparation(rows.drafts, rows.saves, packages, null);
      var reports = new TrialReplayIT();
      var revoked = new AtomicBoolean();
      var permissions = mock(HttpPackageGraphClient.class);
      when(permissions.authorizeDebug(AUTH, ACTOR.spaceId(), true)).thenAnswer(call -> {
        if (revoked.get()) throw new GraphException("ACCESS_DENIED", 403);
        return ACTOR;
      });
      var trials = new IsolatedTrials(permissions, new TrialCatalog(root, preparation, rows.drafts,
          Optional.of(service)), reports.store, Clock.systemUTC());
      var mvc = MockMvcBuilders.standaloneSetup(new GraphWorkbenchController(service, null, null, Optional.empty()),
          new IsolatedTrialController(trials)).build();

      host.bind(packages, "0");
      Files.writeString(root.resolve("sample.json"), write(host.data.request()));
      var token = UUID.randomUUID().toString();
      var gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      // 应用目标后会并发重读目录和预检。只读目录独立处理，图与报告的内存行仍串行访问。
      var handlers = Executors.newFixedThreadPool(2);
      gateway.setExecutor(handlers);
      gateway.createContext("/api/workbench/", exchange -> {
        try (exchange) {
          if (!("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            exchange.sendResponseHeaders(401, -1);
            return;
          }
          try {
            var request = MockMvcRequestBuilders.request(HttpMethod.valueOf(exchange.getRequestMethod()), exchange.getRequestURI())
                .header("Authorization", AUTH).contentType("application/json").content(exchange.getRequestBody().readAllBytes());
            var directory = exchange.getRequestMethod().equals("GET")
                && exchange.getRequestURI().getPath().equals(BASE + "/output-targets");
            org.springframework.mock.web.MockHttpServletResponse result;
            synchronized (directory ? points : rows) {
              result = mvc.perform(request).andReturn().getResponse();
            }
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
        var builder = new ProcessBuilder("node", "tests/acceptance/isolated-trial/canvas.mjs", name,
            root.toString(), Integer.toString(gateway.getAddress().getPort()));
        builder.directory(Path.of(System.getenv("TRIAL_UI")).toFile()).redirectError(root.resolve("browser.log").toFile());
        builder.environment().put("TRIAL_BEARER", token);
        var browser = builder.start();
        try (var commands = browser.inputReader(UTF_8); var ack = browser.outputWriter(UTF_8)) {
          // 只经进程管道接收已提交图号。浏览器没有写试算目录、授权或版本的管理接口。
          var graph = commands.readLine();
          assertNotNull(graph, () -> log(root));
          var revision = new Revision("1");
          var intent = rows.saves.committedForRevision(ACTOR, graph, revision);
          assertEquals("PARTIAL", intent.analysisState());
          assertEquals(intent.prepared(), rows.drafts.snapshot(ACTOR, graph, revision));
          var held = Map.copyOf(packages.held);
          var assets = write(host.data.directory());
          reports.revision = revision.value();
          if (attached) {
            var ref = new GraphRef(ACTOR.spaceId(), graph, revision.value());
            var sample = script(true, strict, true, true);
            var material = WindowFormTrialIT.bundle(intent.prepared(), revision, host, Map.copyOf(packages.proofs), sample);
            Files.writeString(root.resolve(TrialCatalog.file(ACTOR, ref)), write(material));
            var plan = trials.plan(AUTH, ACTOR.spaceId(), ref).plan();
            Files.writeString(root.resolve("script.json"), write(Map.of("plan", plan, "scriptJson", write(sample))));
            assertEquals("GRAPH_PLAN_NOT_VALID", assertThrows(GraphException.class, () ->
                preparation.forRun(ACTOR, graph, revision, new PackageDigest(plan.planFingerprint()))).code());
            if (panels) revoked.set(true);
          }
          ack.write("ok\n");
          ack.flush();
          if (attached) {
            if (panels) {
              assertEquals("grant", commands.readLine(), () -> log(root));
              assertTrue(reports.reports.isEmpty());
              revoked.set(false);
              ack.write("ok\n");
              ack.flush();
              if (strict) {
                assertEquals("rotate", commands.readLine(), () -> log(root));
                rotated.set(true);
                ack.write("ok\n");
                ack.flush();
              }
            }
            assertEquals("revoke", commands.readLine(), () -> log(root));
            revoked.set(true);
            ack.write("ok\n");
            ack.flush();
          }
          assertEquals(0, browser.waitFor(), () -> log(root));
          assertEquals(attached ? 2 : 0, reports.reports.size());
          assertEquals(held, packages.held);
          assertEquals(assets, write(host.data.directory()));
          assertEquals(intent, rows.saves.committedForRevision(ACTOR, graph, revision));
          assertEquals(intent.prepared(), rows.drafts.get(ACTOR, graph).snapshot());
          Files.writeString(root.resolve("isolation.json"), write(Map.of("graph", graph, "reports", reports.reports.size(),
              "snapshotUnchanged", true, "saveUnchanged", true, "heldUnchanged", true, "directoryUnchanged", true,
              "heldCount", held.size(), "formalCheck", attached ? "GRAPH_PLAN_NOT_VALID" : "not requested")));
        } finally {
          if (browser.isAlive()) browser.destroy();
        }
      } finally {
        gateway.stop(0);
        handlers.shutdownNow();
      }
    }
  }

  private static String log(Path root) {
    try { return Files.readString(root.resolve("browser.log")); }
    catch (Exception error) { return error.toString(); }
  }
}
