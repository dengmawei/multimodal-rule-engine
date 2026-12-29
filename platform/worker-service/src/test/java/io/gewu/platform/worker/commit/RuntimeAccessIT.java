package io.gewu.platform.worker.commit;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.client.RuntimeControlClient;
import io.gewu.platform.worker.client.RuntimeControlClient.*;
import io.gewu.platform.worker.commit.RuntimeAccess.Attempt;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** HTTP 受控权威端在登记后丢响应，真实生产者隔离并读完空前缀后才可报告未提交。 */
class RuntimeAccessIT {
  private final String token = UUID.randomUUID().toString();
  private final PackageDigest digest = PackageDigest.ofBytes(new byte[]{1, 2});
  private final IdentityProof host = new IdentityProof("worker", "session", digest.value());
  private final Receipt receipt = new Receipt("prepare", "worker", "session", "run", digest.value(),
      Receipt.OPERATORS_PREPARED);
  private final List<String> events = new CopyOnWriteArrayList<>();
  private volatile Attempt registered;
  private volatile boolean revoked, mismatch, corrupt;
  private RuntimeCommit candidate;

  private void answer(HttpExchange exchange) throws IOException {
    try (exchange) {
      var bytes = exchange.getRequestBody().readAllBytes();
      var q = WorkerPreparationCodec.read(bytes, Call.class);
      var op = exchange.getRequestURI().getPath().substring("/internal/control/runtime/".length());
      events.add(op);
      if (!("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("X-Gewu-Worker-Control-Authorization"))
          || !host.equals(q.host()) || !receipt.equals(q.receipt()) || revoked
          || !q.owner().nextPositions().equals(Map.of("input", 0L))
          || !q.owner().head().equals(candidate.predecessor())
          || !q.owner().stateFormat().equals(candidate.stateFormat())
          || !q.owner().permitId().equals(candidate.permitId()) || q.owner().ownerEpoch() != candidate.ownerEpoch()
          || op.equals("delivery") && (!digest.equals(q.bindings()) || !Long.valueOf(7).equals(q.epoch()))) {
        exchange.sendResponseHeaders(403, -1);
        return;
      }

      Attempt answer = null;
      switch (op) {
        case "check", "delivery" -> {}
        case "register" -> {
          if (!candidate.equals(q.frame())) throw new IOException("WRONG_FRAME");
          registered = new Attempt(q.owner().head(), new RuntimeJsonCodec().reference(candidate),
              q.owner().nextPositions(), Map.of("input", 1L), Outcome.UNKNOWN);
          exchange.sendResponseHeaders(503, -1);
          return;
        }
        case "latest", "original" -> {
          if (op.equals("original") && !registered.candidate().equals(q.candidate())) throw new IOException("WRONG_REF");
          answer = registered;
          if (mismatch) answer = new Attempt(answer.before(), answer.candidate(), answer.beforePositions(),
              Map.of("input", 2L), answer.outcome());
        }
        case "settle" -> {
          if (!q.proof().requested().equals(registered.candidate())) throw new IOException("WRONG_PROOF");
          registered = new Attempt(registered.before(), registered.candidate(), registered.beforePositions(),
              registered.afterPositions(), q.proof().outcome());
        }
        default -> throw new IOException("WRONG_RPC");
      }
      var reply = new Reply(corrupt ? digest : PackageDigest.ofBytes(bytes), answer);
      var body = WorkerPreparationCodec.write(reply).getBytes(java.nio.charset.StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
    }
  }

  @Test void unresolvedRegistrationRequiresOriginalAndFencedRead(@TempDir Path root) throws Exception {
    var sample = new DeliverySamples(DeliverySamples.VECTORS).frame;
    var start = new Boundary(sample.predecessor().partition(), 0, 0, digest);
    var input = new Identity("input");
    var grant = new Authority(start, 2, new Identity("current"), Map.of(input, 0L), sample.stateFormat(), null);
    var state = new byte[]{4};
    candidate = new RuntimeCommit(2, start, 2, grant.permitId(), 1, List.of(new Input(input, 0, 1, digest)),
        grant.stateFormat(), PackageDigest.ofBytes(state), List.of(), List.of(), List.of());

    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/internal/control/runtime/", this::answer);
    server.start();
    try (var kafka = new SchedulerKafka()) {
      var service = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
      var remote = new RuntimeControlClient(host, () -> service, token, Duration.ofSeconds(5));
      var stoppedLocally = new java.util.concurrent.atomic.AtomicBoolean();
      var access = new RuntimeAccess(receipt, grant, remote, () -> {
        if (stoppedLocally.get()) throw new SecurityException("LOCAL_SESSION_CLOSED");
      });
      assertThrows(SecurityException.class, () -> remote.check(new Receipt("prepare", "worker", "wrong", "run",
          digest.value(), Receipt.OPERATORS_PREPARED), grant));
      assertTrue(events.isEmpty());
      corrupt = true;
      assertEquals("RUNTIME_CONTROL_REPLY_MISMATCH", assertThrows(IllegalStateException.class,
          () -> access.check(grant)).getMessage());
      corrupt = false;

      kafka.start();
      var log = kafka.newLog();
      var archive = new RuntimeArchive(root, WorkerPreparationCodec.MAX_BYTES);
      try (var journal = access.open(kafka.settings(), log, archive, start)) {
        var delivery = access.delivery(journal, digest);
        int before = events.size();
        delivery.requireWriter(7);
        assertEquals(List.of("delivery"), events.subList(before, events.size()));
        stoppedLocally.set(true);
        assertThrows(SecurityException.class, () -> delivery.requireWriter(7));
        assertEquals(before + 1, events.size());
        stoppedLocally.set(false);
        assertThrows(SecurityException.class, () -> delivery.requireWriter(6));
        assertEquals(before + 2, events.size());
        revoked = true;
        assertThrows(SecurityException.class, journal::current);
        assertThrows(SecurityException.class, () -> delivery.requireWriter(7));
        revoked = false;
        assertEquals("RUNTIME_CONTROL_RESULT_UNKNOWN", assertThrows(IllegalStateException.class,
            () -> journal.append(candidate, state, ignored -> fail())).getMessage());
        assertThrows(IllegalStateException.class, journal::current);
        int stopped = events.size();
        assertThrows(IllegalStateException.class, () -> delivery.requireWriter(7));
        assertEquals(stopped, events.size());
      }
      assertEquals(Outcome.UNKNOWN, registered.outcome());
      mismatch = true;
      assertEquals("ATTEMPT_MISMATCH", assertThrows(IllegalStateException.class,
          () -> access.open(kafka.settings(), log, archive, start)).getMessage());
      assertEquals(Outcome.UNKNOWN, registered.outcome());
      mismatch = false;

      var ref = registered.candidate();
      try (var recovered = access.open(kafka.settings(), log, archive, start)) {
        assertEquals(grant, recovered.current());
        assertEquals(Outcome.NOT_COMMITTED, registered.outcome());
        assertEquals(Outcome.UNKNOWN, recovered.lookup(ref).outcome());
        assertEquals(Outcome.NOT_COMMITTED, access.delivery(recovered, digest).lookup(ref).outcome());
      }
      assertEquals(1, Collections.frequency(events, "register"));
      assertEquals(1, Collections.frequency(events, "settle"));
      assertEquals(3, Collections.frequency(events, "original"));
      Files.writeString(Path.of("target/runtime-session-attempt.txt"),
          "events=" + events + "\nverified=" + WorkerPreparationCodec.write(registered) + "\n");
    } finally { server.stop(0); }
  }
}
