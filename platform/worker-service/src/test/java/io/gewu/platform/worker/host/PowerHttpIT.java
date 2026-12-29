package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PowerChannel.*;
import io.gewu.platform.worker.commit.SchedulerKafka;
import io.gewu.platform.worker.delivery.HttpTarget;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import org.apache.kafka.clients.admin.Admin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** 接收进程只靠 HTTP 和独立文件账本与本测试交换证据。逐笔核对真实效果、归档事件和结算原件。 */
class PowerHttpIT {
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();

  @Test void persistentEffectsAndLookupOnly(@TempDir Path root) throws Exception {
    var exported = WorkerPreparationCodec.read(Files.readAllBytes(
        Path.of("../workbench-service/target/power-http-publication.json")), PowerPublishedProbe.Export.class);
    var plan = ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(
        new PackageDigest(exported.payloadDigest()), exported.payload()));
    var target = PowerPlan.receipt(plan);
    assertEquals(new Identity("energy"), target.targetId());
    assertEquals(new Revision("7"), target.bindingRevision());
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      try (var admin = Admin.create(kafka.settings())) {
        for (boolean sparse : List.of(false, true)) {
          var dir = Files.createDirectory(root.resolve(sparse ? "sparse" : "complete"));
          try (var peer = new Peer(Files.createDirectory(dir.resolve("receiver")), target, sparse)) {
            new PowerKafkaIT().exercise(dir, kafka, admin, sparse, peer);
            assertFalse(Files.exists(peer.store.resolve("receipt-events.tsv")));
            assertEquals(4, peer.rows("put-requests").size());
            assertEquals(sparse ? 0 : 2, peer.rows("lookup-requests").size());
          }
        }
      }
    }
  }

  static final class Peer implements AutoCloseable {
    final ExecutionPlan.HttpReceipt target;
    final Path store;
    final String origin;
    private final String secret = UUID.randomUUID().toString();
    private final Process process;

    Peer(Path store, ExecutionPlan.HttpReceipt target, boolean sparse) throws Exception {
      this(store, target, sparse, false);
    }

    Peer(Path store, ExecutionPlan.HttpReceipt target, boolean sparse, boolean recordEvidence) throws Exception {
      this.store = store;
      this.target = target;
      var props = new Properties();
      try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
        origin = "http://127.0.0.1:" + socket.getLocalPort();
        props.setProperty("port", Integer.toString(socket.getLocalPort()));
      }
      props.setProperty("target-id", target.targetId().value());
      props.setProperty("store", store.toString());
      props.setProperty("token", secret);
      props.setProperty("lose-on-delivery", sparse ? "0" : "1");
      if (recordEvidence) props.setProperty("record-effect-evidence", "true");
      var config = store.resolve("receiver.properties");
      try (var writer = Files.newBufferedWriter(config)) { props.store(writer, null); }
      var source = Path.of("../build-verification/src/test/java/io/gewu/platform/verification/ReceiptTargetProcess.java");
      process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
          "-Dfile.encoding=UTF-8", source.toString(), config.toString())
          .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
      try {
        org.awaitility.Awaitility.await().atMost(30, SECONDS).until(() -> {
          if (!process.isAlive()) throw new IllegalStateException("RECEIVER_EXITED");
          try (var input = URI.create(origin + "/health").toURL().openStream()) {
            return "{}".equals(new String(input.readAllBytes(), UTF_8));
          } catch (IOException pending) { return false; }
        });
      } catch (Exception | Error failure) {
        close();
        throw failure;
      } finally {
        Files.deleteIfExists(config);
      }
    }

    @Override public void close() throws InterruptedException {
      process.destroy();
      if (!process.waitFor(5, SECONDS)) process.destroyForcibly();
      assertTrue(process.waitFor(5, SECONDS));
    }

    Delivery delivery() {
      return new Delivery("graph", "1", target, PackageDigest.ofBytes(
          ("sample-http-receipt-v1\n" + origin + "/\nenergy").getBytes(UTF_8)));
    }

    /** 只连接本夹具启动的独立回环接收器。凭据不离开客户端装配边界。 */
    HttpTarget lookupClient() {
      var remote = new ResultDelivery.Target(target.targetId(), target.bindingRevision());
      return new HttpTarget(remote, origin, secret, java.time.Duration.ofSeconds(5), HttpTarget.Capability.LOOKUP, 1);
    }

    SamplingPump.Local local(Map<String, Object> settings) {
      return new SamplingPump.Local(settings, "energy/7/" + origin, key -> {
        assertEquals("energy.7", key);
        return secret;
      });
    }

    List<String> rows(String name) throws IOException {
      var path = store.resolve(name + ".log");
      return Files.exists(path) ? Files.readAllLines(path) : List.of();
    }

    void rejectMismatch(RuntimeEventSession session, Start start, Reserve request,
                        Map<String, Object> settings) throws Exception {
      var endpoint = new SamplingPump.Local(settings, "energy/7/http://127.0.0.1:1", key -> secret);
      assertThrows(SecurityException.class, () -> session.power(start, endpoint, true));
      var wrong = new ExecutionPlan.HttpReceipt(new Identity("other"), target.bindingRevision(), target.resourceDigest());
      var changed = new Start(start.host(), start.receipt(), start.requestId(), start.route(), start.writers(),
          start.marks(), start.until(), new Delivery("graph", "1", wrong, delivery().endpointDigest()));
      assertThrows(SecurityException.class, () -> changed.requireSource(request.command(), request.assets()));
      assertTrue(rows("put-requests").isEmpty());
    }

    PowerChannel.Result verify(RuntimeEventSession session, Start start, SamplingPump.Local local,
                               PowerChannel.Result initial, boolean sparse) throws Exception {
      var result = initial;
      if (!sparse) {
        Files.write(Path.of("target/power-http-unknown.json"), EventStateCodec.bytes(initial));
        assertEquals(4, initial.values().size());
        var first = CODEC.read(initial.settlements().get(0).attempt(), RuntimeDelivery.class);
        assertNull(first.confirmation());
        assertEquals(List.of(first.effectId().value()), rows("applied"));
        assertEquals(List.of(first.effectId().value() + " " + first.attemptId().value()), rows("put-requests"));
        assertEquals(initial, session.power(start, local, false));
        assertTrue(rows("lookup-requests").isEmpty());
        assertEquals(initial, session.power(start, local, true));
        assertEquals(List.of(first.effectId().value()), rows("blocked"));
        Files.createFile(store.resolve("lookup-resumed"));
        var reconciled = session.power(start, local, true);
        Files.write(Path.of("target/power-http-pending.json"), EventStateCodec.bytes(reconciled));
        var confirmed = CODEC.read(reconciled.settlements().get(0).attempt(), RuntimeDelivery.class);
        assertNotNull(confirmed.confirmation());
        assertEquals(confirmed, first.reconcile(confirmed));
        assertEquals(1, rows("put-requests").size());
        assertEquals(List.of(first.effectId().value(), first.effectId().value()), rows("lookup-requests"));
        result = session.power(start, local, true);
      }

      assertEquals(4, result.settlements().size());
      var applied = new HashSet<String>();
      var requests = new HashSet<String>();
      for (int i = 0; i < result.settlements().size(); i++) {
        var proof = result.settlements().get(i);
        var attempt = CODEC.read(proof.attempt(), RuntimeDelivery.class);
        assertNotNull(attempt.confirmation());
        assertEquals(1, attempt.attemptNo());
        var effect = attempt.effectId().value();
        assertTrue(applied.add(effect));
        requests.add(effect + " " + attempt.attemptId().value());
        var bytes = Files.readAllBytes(store.resolve(effect + ".effect"));
        assertArrayEquals(result.values().get(i).getBytes(UTF_8), bytes);
        attempt.target().requirePayload(bytes);
        var frame = CODEC.read(proof.frame(), RuntimeCommit.class);
        assertEquals(attempt.committed(), CODEC.reference(frame));
      }
      assertEquals(applied, Set.copyOf(rows("applied")));
      assertEquals(requests, Set.copyOf(rows("put-requests")));
      assertEquals(4, rows("applied").size());
      return result;
    }
  }
}
