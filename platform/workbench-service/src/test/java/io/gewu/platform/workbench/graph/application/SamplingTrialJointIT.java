package io.gewu.platform.workbench.graph.application;

import static io.gewu.platform.workbench.graph.application.SamplingTrials.*;
import static io.gewu.platform.workbench.graph.application.SamplingTrialsTest.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.workbench.graph.api.GraphWorkbenchController;
import io.gewu.platform.workbench.graph.client.HttpSamplingTrials;
import io.gewu.platform.workbench.graph.domain.GraphException;
import io.gewu.platform.worker.api.SamplingTrialController;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.SamplingTrialHost;
import java.net.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.*;

/** 真实 ZIP、回环 Feign、独占 Kafka。工作台用户和图用途由固定替身提供，不连接共享环境。 */
class SamplingTrialJointIT {
  @TempDir Path packages;
  private final Map<String, PackageDigest> digests = new TreeMap<>();
  private final AtomicInteger external = new AtomicInteger();
  private final AtomicInteger samples = new AtomicInteger();
  private final String token = UUID.randomUUID().toString();
  private HttpServer server;
  private HttpSamplingTrials gateway;
  private ExecutionPlan base;
  private ExecutionPlan candidate;
  private SamplingTrials trials;
  private String graph;

  @BeforeEach void prepare() throws Exception {
    var root = Path.of("../operator-examples");
    for (var item : Map.of("asset.input", "asset-input", "asset.associate", "same-asset",
        "field.arithmetic", "field-arithmetic", "relation.group", "relation-group",
        "collection.statistics", "set-statistics", "gewu.result.publish", "result-output").entrySet()) {
      var name = item.getValue();
      var module = Set.of("relation-group", "set-statistics").contains(name) ? "member-aggregation" : "field-calculation";
      var path = name.equals("result-output") ? root.resolve("result-output/target/result-output.zip")
          : root.resolve(module + "/target/packages/" + name + "-2.0.0.zip");
      var digest = PackageDigest.ofBytes(Files.readAllBytes(path));
      Files.copy(path, packages.resolve(digest.value().substring(7) + ".zip"));
      digests.put(item.getKey(), digest);
    }
    var compiler = new SamplingCompilationTest();
    base = compiler.trialPlan(digests, false, true);
    graph = compiler.trialGraph();
    candidate = new SamplingCompilationTest().trialPlan(digests, true, true);
    var worker = new SamplingTrialController(new MockEnvironment()
        .withProperty("gewu.sampling-trial.package-directory", packages.toString())
        .withProperty("gewu.sampling-trial.service-token", token));
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/internal/worker/sampling-trial", exchange -> {
      try (exchange) {
        if (exchange.getRequestHeaders().containsKey("Authorization")) {
          exchange.sendResponseHeaders(403, -1);
          return;
        }
        var request = new MockHttpServletRequest();
        exchange.getRequestHeaders().forEach((k, v) -> v.forEach(value -> request.addHeader(k, value)));
        request.setContent(exchange.getRequestBody().readAllBytes());
        var reply = worker.run(request);
        var bytes = WorkerPreparationCodec.write(reply.getBody()).getBytes(UTF_8);
        exchange.sendResponseHeaders(reply.getStatusCode().value(), bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    server.createContext("/api/control/spaces/plant/acquisition/preview", exchange -> {
      try (exchange) {
        var headers = exchange.getRequestHeaders();
        if (!BEARER.equals(headers.getFirst("Authorization")) || headers.containsKey("X-Gewu-Service-Authorization")) {
          exchange.sendResponseHeaders(403, -1);
          return;
        }
        samples.incrementAndGet();
        var body = GraphDocuments.read(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
        var sample = GraphDocuments.read("""
            {"partition":0,"position":"7","pointer":null,
             "rawJson":%s}
            """.formatted(GraphDocuments.write("""
                {"deviceId":"device","timestamp":1000,"properties":{"inlet":0.5,"outlet":1.2}}
                """)));
        var bytes = GraphDocuments.write(Map.of("stream", body.get("stream"), "samples", List.of(sample))).getBytes(UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    server.createContext("/", exchange -> {
      external.incrementAndGet();
      exchange.sendResponseHeaders(403, -1);
      exchange.close();
    });
    server.start();
    var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    gateway = new HttpSamplingTrials(() -> uri, () -> uri, token, Duration.ofSeconds(15));
    trials = service(gateway, compiler.trialSnapshot(), base, candidate);
  }

  @AfterEach void close() {
    if (server != null) server.stop(0);
  }

  private Result run(Request data) throws Exception {
    var controller = new GraphWorkbenchController(null, null, null, Optional.of(trials));
    var request = new MockHttpServletRequest();
    request.addHeader("Authorization", BEARER);
    request.setContent(GraphDocuments.write(data).getBytes(UTF_8));
    return controller.samplingTrial("plant", "pressure", request, new MockHttpServletResponse());
  }

  // 页面从同一次编译取得图和计划。每次试算经独立回环入口调用工作台，避免占用 Worker 的处理线程。
  private void browser(Request sample) throws Exception {
    var api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var path = "/" + UUID.randomUUID();
    api.createContext(path, exchange -> {
      try (exchange) {
        var input = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
        var reply = run(GraphDocuments.decode(input, Request.class));
        var bytes = GraphDocuments.write(reply).getBytes(UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    });
    api.start();
    try {
      var command = new ProcessBuilder("node", "tests/acceptance/sampling-trial.mjs")
          .directory(Path.of("../workbench-ui").toFile()).inheritIO();
      command.environment().put("TRIAL_ENDPOINT", "http://127.0.0.1:" + api.getAddress().getPort() + path);
      Files.writeString(Path.of("target/browser-trial.json"), GraphDocuments.write(Map.of(
          "graphJson", graph, "plan", GraphWorkbenchService.project(base), "request", sample)));
      var child = command.start();
      try {
        assertTrue(child.waitFor(120, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0, child.exitValue());
      } finally {
        if (child.isAlive()) child.destroyForcibly();
      }
    } finally {
      api.stop(0);
    }
  }

  @Test void actualCallbacksAndGroupRekey() throws Exception {
    var sample = request(base, candidate, 512);
    var fixed = new SamplingTrial.Fixture(0, 10000, sample.rows().stream().map(row ->
        new SamplingTrial.Row("source", "P101", row.atMillis(), row.values().containsKey("$test")
            ? Map.of("inlet", row.values().get("$test")) : row.values())).toList(), 512);
    var command = new SamplingTrial.Command("plant", "test", ExecutionPlanCodec.freeze(base), null, fixed);
    var evidence = new SamplingTrialHost(packages).run(command);
    assertTrue(evidence.observations().stream().anyMatch(o -> o.nodeId().equals("summary")
        && o.objectId().equals("G1") && o.status().equals("PUBLISHED")));
    assertEquals(List.of("source", "join", "calc"), SamplingTrial.scope(base, "calc").stream()
        .map(n -> n.resolved().nodeId().value()).toList());
  }

  @Test void pressureAndFailuresLeaveOriginalCommitIntact() throws Exception {
    var sample = request(base, candidate, 512);
    var partition = new Partition(new Identity("plant"), new Identity("live"), new Identity("v1"),
        new Identity("publish"), new Identity("p0"));
    var start = new Boundary(partition, 0, 0, PackageDigest.ofBytes(new byte[0]));
    var permit = new Permit(partition, 1, new Identity("writer"));
    var version = new Identity("pressure");
    var trigger = new ResultDelivery.Trigger(new Identity("source"), 0, 100, new Identity("reading"), new Identity("P101"));
    var value = PartitionUpdate.encode("0.70".getBytes(UTF_8));
    var step = new Step(0, Kind.INPUT, trigger, value,
        List.of(new Change(Store.STATE, new Identity("calc"), new Identity("P101"), new Identity("dp"), value)),
        List.of(new PartitionBatch.PointUpdate(new Identity("point"), new Identity("7"), value)), List.of(), List.of());
    var batch = new PartitionBatch(permit, start, new Identity("first"), version, List.of(step));

    try (var broker = new SchedulerKafka()) {
      broker.start();
      var binding = broker.newLog();
      Boundary before;
      try (var journal = broker.open(binding, start, version, permit)) {
        journal.submit(batch);
        before = journal.recoveryHead(permit);
        assertEquals(1, before.commitSeq());
        assertEquals(batch, journal.committed(1));
        var result = run(sample);
        assertEquals("PASSED", result.base().status(), result.base().assertions().toString());
        assertEquals(List.of(5, 4, 2, 5), result.base().assertions().stream().map(Assertion::observedOccurrences).toList());
        assertEquals("FAILED", result.candidate().status());
        assertEquals("DIFFERENT", result.comparison());
        assertNotEquals(result.base().evidence().runScope(), result.candidate().evidence().runScope());
        assertEquals(before, journal.recoveryHead(permit));
        var shortReport = run(request(base, candidate, 12));
        assertTrue(shortReport.base().evidence().truncated());
        assertEquals("INCONCLUSIVE", shortReport.base().status());
        assertEquals("INCONCLUSIVE", shortReport.comparison());

        var node = run(new Request(sample.base(), null, "calc", 0, 10000, 512, sample.rows(),
            sample.simulatedPoints(), null, List.of(new Expectation("calc", "P101", "row", "dp", 5,
                List.of(.65, .80, .75, .75, .85)))));
        assertEquals("PASSED", node.base().status());
        assertEquals(List.of("source", "join", "calc"), node.base().evidence().nodes());
        assertEquals(result.base().evidence().observations(), run(sample).base().evidence().observations());

        var preview = new Preview("source", "P101", "inlet", "pumps", 0, "7", 1);
        var sampled = run(new Request(sample.base(), sample.candidate(), "calc", 0, 10000, 100, List.of(),
            List.of(), preview, List.of(new Expectation("calc", "P101", "row", "dp", 1, List.of(.7)))));
        assertEquals(1, samples.get());
        assertEquals("SAME", sampled.comparison());
        assertEquals("PASSED", sampled.base().status());
        assertFalse(GraphDocuments.write(sampled).contains("rawJson"));
        if (Boolean.getBoolean("sampling.trial.browser")) browser(sample);

        // 仅破坏本测试的临时副本，验证晚期加载失败不会污染正式边界或返回成功。
        Files.writeString(packages.resolve(digests.get("gewu.result.publish").value().substring(7) + ".zip"), "invalid");
        assertEquals(503, assertThrows(GraphException.class, () -> run(sample)).status());
        assertEquals(before, journal.recoveryHead(permit));
        assertEquals(batch, journal.committed(1));
        assertEquals(0, external.get());
        Files.writeString(Path.of("target/trial-request.json"), GraphDocuments.write(sample));
        Files.writeString(Path.of("target/trial-result.json"), GraphDocuments.write(result));
        Files.writeString(Path.of("target/trial-short.json"), GraphDocuments.write(shortReport));
      }
      try (var replay = broker.open(binding, start, version, new Permit(partition, 2, new Identity("next")))) {
        assertEquals(before, replay.head());
        assertEquals(batch, replay.committed(1));
        Files.writeString(Path.of("target/trial-isolation.json"), GraphDocuments.write(Map.of(
            "before", before, "after", replay.head(), "batch", replay.committed(1),
            "otherLoopbackCalls", external.get(), "archives", digests)));
      }
    }
  }
}
