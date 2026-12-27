package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.SamplingGraphFixture.id;
import static io.gewu.platform.worker.host.SamplingReservation.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.Authority;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.plan.OperatorPlanAdmission;
import io.gewu.platform.plan.PartitionPlanner;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.api.PreparationController;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.client.RuntimeControlClient;
import io.gewu.platform.worker.config.PreparationConfiguration.Local;
import io.gewu.platform.worker.host.RuntimeSamplingSession.Limits;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RuntimeSessionIT {
  private final String token = UUID.randomUUID().toString();
  private MockMvc http;

  private byte[] postTo(String op, Object request, int status) throws Exception {
    var reply = http.perform(post("/internal/worker/runtime/" + op)
        .contentType("application/json").header("X-Gewu-Worker-Control-Authorization", "Bearer " + token)
        .content(WorkerPreparationCodec.write(request).getBytes(UTF_8))).andReturn().getResponse();
    assertEquals(status, reply.getStatus(), reply.getContentAsString());
    return reply.getContentAsByteArray();
  }

  @Test void parentOwnershipBudgetAndRecovery(@TempDir Path root) throws Exception {
    try (var graph = new SamplingGraphFixture(root, id("plant-source"), "pressure", false, false, true)) {
      var request = graph.request();
      var host = request.host();
      var key = new Key(host, request.command());
      try (var ledger = new PreparationLedger(host, 1)) {
        var remote = new RuntimeControlClient(host, () -> fail("被动操作不得调用控制写权接口"), token, Duration.ofSeconds(1));
        var session = graph.prepare(ledger, remote, new Limits(7, 114688, 7, 100000));
        var local = new Local(root, host.sdkDigest(), token);
        var controller = new PreparationController(ledger, null, local, new MockEnvironment(),
            Optional.empty(), Optional.of(session), Optional.empty());
        http = MockMvcBuilders.standaloneSetup(controller).build();
        assertEquals(0, ledger.availableSlots());
        var foreign = new Key(new IdentityProof(host.workerId(), "other", host.sdkDigest()), key.command());
        assertEquals(403, http.perform(post("/internal/worker/runtime/format").contentType("application/json"))
            .andReturn().getResponse().getStatus());
        postTo("format", foreign, 409);
        postTo("origins", key, 409);
        var format = WorkerPreparationCodec.read(postTo("format", key, 200), CodecRef.class);
        assertEquals(request.format(), format);
        assertEquals(SamplingFrameCodec.class.getName(), format.declaration().implementationClass());
        assertEquals(PackageDigest.ofBytes(Files.readAllBytes(Path.of("src/main/resources/sampling-frame-v2.schema.json"))),
            format.valueSchemaDigest());
        var wrong = new CodecRef(format.packageDigest(), format.declaration(), request.partitionDigest());
        postTo("reserve", new Reserve(host, key.command(), request.version(), wrong, request.fingerprint(),
            request.partitionDigest(), request.partitionPayload(), request.proofs(), request.ref(),
            request.snapshot(), request.target()), 400);
        postTo("reserve", new Reserve(host, key.command(), request.version(), format, request.fingerprint(),
            request.partitionDigest(), request.partitionPayload(), Map.of(), request.ref(),
            request.snapshot(), request.target()), 400);
        graph.corrupt = true;
        postTo("reserve", request, 503);
        postTo("origins", key, 409);
        graph.corrupt = false;

        for (var limit : List.of(new Limits(6, 114688, 7, 100000), new Limits(7, 114687, 7, 100000),
            new Limits(7, 114688, 6, 100000), new Limits(7, 114688, 7, 1))) {
          var small = new RuntimeSamplingSession(ledger, root, graph.materials(), limit, SamplingGraphFixture.CAPS, remote);
          assertEquals("WORKER_RUNTIME_CAPACITY", assertThrows(IllegalStateException.class,
              () -> small.reserve(request)).getMessage());
        }

        var result = WorkerPreparationCodec.read(postTo("reserve", request, 200), Prepared.class);
        result.receipt().require(key.command());
        assertEquals(7, result.reservation().slots());
        assertEquals(114688, result.reservation().stateBytes());
        assertEquals(7, result.reservation().timers());
        assertEquals(7, result.reservation().packages().size());
        assertEquals(7, result.origins().size());
        assertTrue(result.restoreBytes() > 0);
        assertEquals(result.reservation().recoveryBytes(), result.restoreBytes());
        assertEquals(0, ledger.availableSlots());
        graph.corrupt = true;
        assertEquals(result, WorkerPreparationCodec.read(postTo("reserve", request, 200), Prepared.class));
        assertEquals(result, WorkerPreparationCodec.read(postTo("origins", key, 200), Prepared.class));
        postTo("release", foreign, 409);
        assertThrows(IllegalArgumentException.class, () -> session.activate(result.receipt(), List.of()));
        var changed = new Reserve(host, key.command(), id("changed"), format, request.fingerprint(),
            request.partitionDigest(), request.partitionPayload(), request.proofs(), request.ref(),
            request.snapshot(), request.target());
        postTo("reserve", changed, 409);
        var first = result.origins().get(0);
        assertEquals(0, first.head().commitSeq());
        assertEquals(Map.of("input", 0L), first.positions());
        assertEquals(1, first.cells().size());
        var owner = new Authority(first.head(), 1, id("not-authorized"), Map.of(id("input"), 0L), format, null);
        assertEquals("GRAPH_NOT_ACTIVE", assertThrows(SecurityException.class,
            () -> session.control().register(result.receipt(), owner, null)).getMessage());

        try (var paths = Files.walk(root)) {
          var files = paths.filter(p -> p.toString().endsWith(".origin")).toList();
          assertEquals(7, files.size());
          Files.write(files.get(0), new byte[]{0});
          postTo("origins", key, 409);
          postTo("reserve", request, 409);
          Files.delete(files.get(0));
          postTo("origins", key, 503);
        }
        assertEquals(result.receipt(), WorkerPreparationCodec.read(postTo("release", key, 200), Receipt.class));
        postTo("release", key, 200);
        postTo("reserve", request, 409);
        postTo("origins", key, 409);
        assertThrows(IllegalStateException.class, () -> session.control().check(result.receipt(), owner));
        assertEquals(result.receipt(), ledger.find(key.command().commandId(), host.sessionId()));
      }
      try (var paths = Files.list(root)) { assertEquals(0, paths.count()); }
    }
  }

  @Test void emptyPartitionsRemainReservedUntilParentClose(@TempDir Path root) throws Exception {
    try (var graph = new SamplingGraphFixture(root, id("plant-source"), "pressure", false, false)) {
      var proof = graph.request();
      var plan = proof.command().plan();
      var stages = graph.compiled.partitions().request().stages().stream()
          .map(s -> new PartitionPlanner.Stage(s.stageId(), s.partition(), s.orderingProfile(),
              s.requiredCapabilities(), Collections.nCopies(2, s.budgets().get(0)), null, s.members())).toList();
      var partitions = PartitionPlanner.Request.forSampling(plan, null, 2, 2, stages);
      var assets = new OperatorPlanAdmission.Assets(
          new AssetResourceRef.ReadScope(proof.ref().spaceId(), Set.of()), Map.of(), Map.of());
      var compiled = OperatorPlanAdmission.compile(plan, graph.proofs, proof.target(), assets,
          partitions, PartitionPlanner.Strategy.STABLE);
      var request = new Reserve(proof.host(), proof.command(), proof.version(), proof.format(), compiled.fingerprint(),
          compiled.partitions().digest(), compiled.partitions().payload(), proof.proofs(), proof.ref(),
          proof.snapshot(), proof.target());

      try (var ledger = new PreparationLedger(proof.host(), 1)) {
        var remote = new RuntimeControlClient(proof.host(), () -> fail(), token, Duration.ofSeconds(1));
        var session = graph.prepare(ledger, remote, new Limits(12, 114688, 7, 100000));
        var result = session.reserve(request);
        assertEquals(12, result.reservation().slots());
        assertEquals(12, result.origins().stream().map(o -> o.head().partition()).distinct().count());
        assertEquals(6, result.origins().stream().filter(o -> o.cells().isEmpty()).count());
        var cmd = proof.command();
        assertEquals(Receipt.CLOSED, ledger.close(cmd.commandId(), cmd.sessionId(), cmd.runId(), cmd.digest()).state());
        assertThrows(IllegalStateException.class, () -> session.origins(new Key(proof.host(), cmd)));
      }
      try (var paths = Files.list(root)) { assertEquals(0, paths.count()); }
    }
  }
}
