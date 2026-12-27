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
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.host.PassiveOperatorLoader;
import io.gewu.platform.worker.host.PackageMaterialClient;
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

  /** 用相同冻结计划复核正式装配。包材料应答由回环夹具提供，ZIP、类加载、会话与许可检查均走正式实现。 */
  @Test void samplingWorkerActivation() throws Exception {
    var frozen = ExecutionPlanCodec.freeze(base);
    var sdk = PackageDigest.ofBytes("local-sdk".getBytes(UTF_8)).value();
    var host = new WorkerPreparation.IdentityProof("worker", "session", sdk);
    var spec = WorkerPreparation.fingerprint("pressure", "7", frozen.digest().value());
    var bindings = new TreeMap<String, WorkerPreparation.Binding>();
    for (var node : base.nodes()) {
      String digest = node.resolved().packageDigest().value();
      bindings.putIfAbsent(digest, new WorkerPreparation.Binding("ref-" + bindings.size(), digest,
          node.catalogGeneration().value(), node.validationAttempt().value()));
    }
    var command = new WorkerPreparation.Command("prepare", "worker", "session", "plant", "run", "run",
        "pressure", "7", spec, frozen.digest().value(), frozen.payload(), List.copyOf(bindings.values()));
    for (var binding : command.bindings()) {
      server.createContext("/internal/package-runs/spaces/plant/references/" + binding.referenceId() + "/material",
          exchange -> {
            try (exchange) {
              var headers = exchange.getResponseHeaders();
              headers.set("Content-Type", "application/octet-stream");
              headers.set("X-Gewu-Run-Id", "run");
              headers.set("X-Gewu-RunSpec-Fingerprint", spec);
              headers.set("X-Gewu-Package-Digest", binding.packageDigest());
              headers.set("X-Gewu-Catalog-Generation", binding.catalogGeneration());
              headers.set("X-Gewu-Validation-Attempt", binding.validationAttemptId());
              headers.set("X-Gewu-Validated-Sdk", sdk);
              var bytes = Files.readAllBytes(packages.resolve(binding.packageDigest().substring(7) + ".zip"));
              exchange.sendResponseHeaders(200, bytes.length);
              exchange.getResponseBody().write(bytes);
            }
          });
    }

    var material = new PackageMaterialClient("http://127.0.0.1:" + server.getAddress().getPort(), token, Duration.ofSeconds(10));
    var loader = new PassiveOperatorLoader(packages, material, null, sdk);
    try (var ledger = new PreparationLedger(host, 2)) {
      ledger.prepare("prepare", "session", "run", command.digest(), () -> loader.open(command));
      var ready = ledger.prepareUnits(command);
      assertThrows(IllegalStateException.class, () -> ledger.activation("prepare"));
      var permits = InitialUnitPreparation.Layout.from(command).units().stream().map(unit ->
          new Permit(new Partition(new Identity("plant"), new Identity("run"), new Identity("V7"),
              new Identity(unit.stageId()), new Identity(unit.unitId())), 1, new Identity(UUID.randomUUID().toString()))).toList();
      long until = System.currentTimeMillis() + 60000;
      var stage = SamplingPlan.compile(command.plan()).nodes().stream()
          .filter(node -> node.nodeId().equals("point")).findFirst().orElseThrow().stageId();
      var asset = new Identity("P101");
      var spaceId = new Identity("plant");
      var writes = List.of(new SamplingActivation.Output(new Identity(stage), new Identity("point"),
          new Identity("point"), new Revision("7"), new MultiRoleSnapshot.BusinessPointKey(spaceId, asset,
              new Identity("P101.dp")), "value", List.of(
              new MultiRoleSnapshot.BusinessPointKey(spaceId, asset, new Identity("P101.inlet")),
              new MultiRoleSnapshot.BusinessPointKey(spaceId, asset, new Identity("P101.outlet")))));
      var incomplete = new SamplingActivation(host, ready, permits.subList(1, permits.size()), until, writes);
      assertThrows(IllegalArgumentException.class, () -> ledger.activate(incomplete));
      assertThrows(IllegalArgumentException.class, () -> ledger.activate(new SamplingActivation(host, ready, permits, 1, writes)));
      assertThrows(IllegalStateException.class, () -> ledger.activation("prepare"));
      var full = new SamplingActivation(host, ready, permits, until, writes);
      assertEquals(full.ack(), ledger.activate(full));
      assertEquals(full.ack(), ledger.activate(full));
      assertEquals(full, ledger.activation("prepare"));
      for (var permit : permits) {
        var bindingsForStage = ledger.pointBindings("prepare", permit, 15000);
        if (permit.partition().stageId().value().equals(stage)) {
          assertEquals(1, bindingsForStage.size());
          assertEquals("P101.dp", bindingsForStage.get(0).point().businessPointId().value());
          assertEquals(2, bindingsForStage.get(0).upstream().size());
        } else assertTrue(bindingsForStage.isEmpty());
      }
      var owner = permits.stream().filter(p -> p.partition().stageId().value().equals(stage)).findFirst().orElseThrow();
      var start = new Boundary(owner.partition(), 0, 0, PackageDigest.ofBytes(new byte[0]));
      var input = new SamplingTrial.Row("source", "P101", 1000, Map.of("inlet", 0.5, "outlet", 1.2));
      var data = PartitionUpdate.encode(WorkerPreparationCodec.write(input).getBytes(UTF_8));
      var trigger = new ResultDelivery.Trigger(new Identity("source"), 0, 1, new Identity("inlet"), asset);
      var step = new Step(0, Kind.INPUT, trigger, data, List.of(), List.of(), List.of(), List.of());
      var codec = new Identity("pressure");
      var batch = new PartitionBatch(owner, start, new Identity("seed"), codec, List.of(step));
      var query = new RunDiagnostics.Query(full.ack(), "G1", "point", "event");
      try (var broker = new SchedulerKafka()) {
        broker.start();
        try (var journal = broker.open(broker.newLog(), start, codec, owner)) {
          journal.submit(batch);
          var head = journal.recoveryHead(owner);
          var frame = new RunDiagnostics.Frame(owner, head, "G1", "event", "point", System.currentTimeMillis(), until,
              List.of(new RunDiagnostics.Member("P101", RunDiagnostics.State.VALID, null, null)), null, List.of(), true);
          var count = new AtomicInteger();
          ledger.observe("prepare", frame, journal, confirmed -> {
            count.incrementAndGet();
            return WorkerPreparationCodec.read(PartitionUpdate.decode(confirmed.steps().get(0).source()), SamplingTrial.Row.class);
          });
          var overview = ledger.diagnostics(new RunDiagnostics.Query(full.ack(), null, null, null));
          assertNull(overview.sample());
          assertEquals(List.of(frame), overview.frames());
          assertEquals(0, count.get());
          var local = new io.gewu.platform.worker.config.PreparationConfiguration.Local(packages, sdk, token);
          var controller = new io.gewu.platform.worker.api.PreparationController(
              ledger, loader, local, new MockEnvironment(), Optional.empty());
          var read = new MockHttpServletRequest();
          read.addHeader("X-Gewu-Worker-Control-Authorization", "Bearer " + token);
          read.setContent(WorkerPreparationCodec.write(query).getBytes(UTF_8));
          var report = controller.diagnostics(read).getBody();
          assertNotNull(report);
          assertEquals(input, report.sample());
          assertEquals(report, WorkerPreparationCodec.read(WorkerPreparationCodec.write(report).getBytes(UTF_8),
              RunDiagnostics.Report.class));
          assertThrows(IllegalStateException.class, () ->
              ledger.diagnostics(new RunDiagnostics.Query(full.ack(), "G1", "point", "other")));
          assertEquals(1, count.get());
          var fixture = new SamplingTrial.Fixture(0, 1000, List.of(report.sample()), 64);
          var result = new SamplingTrialHost(packages).run(new SamplingTrial.Command("plant", "isolated",
              frozen, "calc", fixture));
          assertEquals(1, result.processed());
          assertTrue(result.observations().stream().anyMatch(o -> o.nodeId().equals("calc") && o.fields().contains("0.7")));
          assertEquals(head, journal.recoveryHead(owner));
          assertEquals(0, external.get());
        }
      }
      assertThrows(IllegalStateException.class, () ->
          ledger.diagnostics(new RunDiagnostics.Query(full.ack(), null, null, null)));

      // 使用实际激活的输出阶段和资产修订初始化独立消费者。撤销原会话后不能再从该点领取。
      var source = owner;
      var consumer = new Permit(new Partition(spaceId, new Identity("downstream"), new Identity("V1"),
          new Identity("subscribe"), new Identity("p0")), 1, new Identity("read"));
      var version = new Identity("point-state");
      try (var u = new InMemoryJournal().open(new Boundary(source.partition(), 0, 0, frozen.digest()), version, source);
           var d = new InMemoryJournal().open(new Boundary(consumer.partition(), 0, 0, frozen.digest()), version, consumer)) {
        var scope = ledger.pointBindings("prepare", source, 15000);
        var stream = u.trackPoints(source, scope, new PointStream.Access() {
          @Override public void requireWrite(Permit owner, PointStream.Binding binding) {
            fail("订阅初始化不得写点");
          }
          @Override public void requireRead(Permit owner, PointStream.Binding binding, Identity reader) {
            assertEquals(consumer.partition().runScope(), reader);
            assertTrue(ledger.pointBindings("prepare", owner, 15000).contains(binding));
          }
        });
        var route = new PointSubscription.Route(source.partition(), writes.get(0).point(), writes.get(0).binding(),
            new Identity("group"), new Identity("p0"));
        var reader = new PointSubscription(d, consumer, route, new ArrayList<PartitionBatch>()::add);
        assertEquals(PointStream.State.MISSING, reader.start(stream, java.time.Instant.EPOCH).initial().state());
        var head = d.head();
        ledger.close("prepare", "session", "run", command.digest());
        assertThrows(IllegalStateException.class, () -> reader.poll(stream, 1));
        assertEquals(head, d.head());
      }
      assertThrows(IllegalStateException.class, () -> ledger.diagnostics(query));
      assertThrows(IllegalStateException.class, () -> ledger.activate(full));
      assertThrows(IllegalStateException.class, () -> ledger.activation("prepare"));
    }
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
