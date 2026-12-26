package io.gewu.platform.workbench.graph.application;

import static io.gewu.platform.workbench.graph.application.SamplingTrials.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.host.SamplingTrialHost;
import io.gewu.platform.workbench.graph.domain.*;
import tools.jackson.databind.JsonNode;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** 真实浏览器提交同图两版试算。夹具只负责用户、版本读取及回环传输，隔离宿主独立加载全部包。 */
public final class ReleaseTrial {
  public static final List<SamplingTrial.Row> ROWS = List.of(
      new SamplingTrial.Row("source", "P101", 1000, Map.of("inlet", .5, "outlet", 1.25)),
      new SamplingTrial.Row("source", "P102", 1000, Map.of("inlet", 2., "outlet", 5.)),
      new SamplingTrial.Row("source", "P101", 2000, Map.of("inlet", .75, "outlet", 1.5)),
      new SamplingTrial.Row("source", "P102", 2000, Map.of("inlet", 2., "outlet", 6.)),
      new SamplingTrial.Row("source", "P101", 3000, Map.of("inlet", .5, "outlet", 1.5)),
      new SamplingTrial.Row("source", "P102", 3000, Map.of("inlet", 3., "outlet", 7.)));
  private final SamplingTrials trials;
  private final Request request;
  private final Path evidence;

  private final String graph;

  public static SamplingResources save(MultiRoleSnapshot snapshot, Map<String, PackageDigest> archives,
      String directory, JsonNode form, Path evidence, GraphDraftStore store, GraphActor actor,
      String graph, String expected) throws Exception {
    return SamplingCompilationTest.releasePlan(snapshot, archives, directory, form, evidence, store, actor, graph, expected);
  }

  public static ExecutionPlan stored(PreparedGraphSnapshot snapshot) {
    return GraphPlanStorage.plan(snapshot.analysisJson());
  }

  public ReleaseTrial(Path root, Path evidence, String graph, MultiRoleSnapshot snapshot,
                      ExecutionPlan base, ExecutionPlan edit) {
    this.graph = graph;
    this.evidence = evidence;
    var gateway = mock(Gateway.class);
    var host = new SamplingTrialHost(root);
    when(gateway.execute(any())).thenAnswer(i -> host.run(i.getArgument(0)));
    trials = SamplingTrialsTest.serviceForGraph(gateway, snapshot, graph, base, edit);
    var checks = new ArrayList<Expectation>();
    for (var node : List.of("point", "archive", "notify")) {
      var change = node.equals("notify");
      checks.add(new Expectation(node, "P101", "result", "value", change ? 2 : 3,
          change ? List.of(.75, 1.) : List.of(.75, .75, 1.)));
      checks.add(new Expectation(node, "P102", "result", "value", change ? 2 : 3,
          change ? List.of(3., 4.) : List.of(3., 4., 4.)));
    }
    request = new Request(new Version("1", base.planFingerprint().value()),
        new Version("2", edit.planFingerprint().value()), null, 0, 4000, 512, ROWS, List.of(), null, checks);
  }

  public void verify() throws Exception {
    Files.writeString(evidence.resolve("request.json"), GraphDocuments.write(request));
    var api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var captured = new AtomicReference<Result>();
    api.createContext("/trial", exchange -> {
      try (exchange) {
        var input = GraphDocuments.decode(new String(exchange.getRequestBody().readAllBytes(), UTF_8), Request.class);
        assertEquals(request, input);
        var result = trials.run(SamplingTrialsTest.BEARER, "plant", graph, input);
        assertTrue(captured.compareAndSet(null, result));
        var bytes = GraphDocuments.write(result).getBytes(UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      } catch (Throwable failure) {
        failure.printStackTrace();
      }
    });
    api.start();
    try {
      var command = new ProcessBuilder("node", "tests/acceptance/sampling-trial.mjs")
          .directory(Path.of("workbench-ui").toFile()).inheritIO();
      command.environment().put("TRIAL_ENDPOINT", "http://127.0.0.1:" + api.getAddress().getPort() + "/trial");
      command.environment().put("PRESSURE_RELEASE_FOLDER", evidence.toString());
      var child = command.start();
      try {
        assertTrue(child.waitFor(90, TimeUnit.SECONDS));
        assertEquals(0, child.exitValue());
      } finally {
        if (child.isAlive()) child.destroyForcibly();
      }
    } finally {
      api.stop(0);
    }
    var result = captured.get();
    assertEquals("PASSED", result.base().status());
    assertEquals("FAILED", result.candidate().status());
    assertEquals("DIFFERENT", result.comparison());
    assertEquals(List.of("archive", "archive"), result.candidate().assertions().stream()
        .filter(a -> a.status().equals("FAILED")).map(a -> a.expectation().nodeId()).toList());
    Files.writeString(evidence.resolve("trial.json"), GraphDocuments.write(result));
  }
}
