package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.delivery.DeliveryEndpoint.Finding.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.Operation.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.DeliveryJournal.Binding;
import io.gewu.platform.worker.delivery.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

class TargetHttpTest extends TargetFixture {
  TargetHttpTest() throws IOException {}

  private class Server implements AutoCloseable {
    final HttpServer server;
    final Binding binding;
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final List<String> calls = new CopyOnWriteArrayList<>();
    final Map<String, String> applied = new ConcurrentHashMap<>();
    volatile boolean lose;
    volatile boolean conflict;

    Server(Binding binding, boolean slow) throws IOException {
      this.binding = binding;
      lose = slow;
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/effects/", this::exchange);
      server.createContext("/effect-batches", this::batch);
      server.start();
    }

    private void batch(HttpExchange exchange) throws IOException {
      try (exchange) {
        var rows = WorkerPreparationCodec.read(exchange.getRequestBody().readAllBytes(), List.class);
        calls.add(exchange.getRequestMethod() + " rows=" + rows.size());
        var proofs = new LinkedHashMap<String, Object>();
        for (var row : rows) {
          var fields = (Map<?, ?>) row;
          var effect = (String) fields.get("effectId");
          assertArrayEquals(payload, Base64.getDecoder().decode((String) fields.get("payload")));
          assertNull(applied.putIfAbsent(effect, (String) fields.get("attemptId")));
          if (applied.size() == 1) continue;
          proofs.put(effect, Map.of("targetId", binding.targetId().value(), "effectId", effect,
              "payloadDigest", fields.get("payloadDigest"), "receiptId", "batch-receipt"));
        }
        var reply = WorkerPreparationCodec.write(proofs).getBytes(UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, reply.length);
        exchange.getResponseBody().write(reply);
      }
    }

    Route route(Limits backlog) {
      var client = new HttpTarget(target(binding), "http://127.0.0.1:" + server.getAddress().getPort(),
          UUID.randomUUID().toString(), Duration.ofSeconds(10), HttpTarget.Capability.LOOKUP, 1);
      return new Route(new DeliveryEndpoint.Http(client), one, backlog);
    }

    private void exchange(HttpExchange exchange) throws IOException {
      try (exchange) {
        var effect = exchange.getRequestURI().getPath().substring("/effects/".length());
        var headers = exchange.getRequestHeaders();
        var attempt = headers.getFirst("X-Gewu-Attempt-Id");
        var method = exchange.getRequestMethod();
        var body = exchange.getRequestBody().readAllBytes();
        calls.add(method + " " + effect + " " + attempt + " bytes=" + body.length);
        assertEquals(binding.targetId().value(), headers.getFirst("X-Gewu-Target-Id"));
        assertEquals(b.target().payloadDigest().value(), headers.getFirst("X-Gewu-Effect-Digest"));

        if (method.equals("PUT")) {
          assertArrayEquals(payload, body);
          assertNull(applied.putIfAbsent(effect, attempt));
          if (lose) {
            entered.countDown();
            try {
              assertTrue(release.await(8, SECONDS));
            } catch (InterruptedException failure) {
              throw new IOException(failure);
            }
            // 效果已生效，丢失回执正文。
            exchange.sendResponseHeaders(204, -1);
            return;
          }
        } else {
          assertEquals("GET", method);
          assertEquals(0, body.length);
          assertEquals(applied.get(effect), attempt);
        }

        var receipt = """
            {"targetId":"%s","effectId":"%s","payloadDigest":"%s","receiptId":"verified"}
            """.formatted(binding.targetId().value(), conflict ? "wrong" : effect,
                b.target().payloadDigest().value()).getBytes(UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, receipt.length);
        exchange.getResponseBody().write(receipt);
      }
    }

    @Override public void close() {
      release.countDown();
      server.stop(0);
    }
  }

  @Test void partialBatchOnlyQueriesTheMissingKeyAndPreservesItsFollower() throws Exception {
    try (var log = journal(1); var receiver = new Server(right, false)) {
      var client = new HttpTarget(target(right), "http://127.0.0.1:" + receiver.server.getAddress().getPort(),
          UUID.randomUUID().toString(), Duration.ofSeconds(10), HttpTarget.Capability.LOOKUP, 1, true);
      var delivery = new TargetDelivery(log, this, many,
          Map.of(right, new Route(new DeliveryEndpoint.Http(client), many, many)));
      var batch = add(start, calculation("U01", "alarm", b.target()),
          calculation("U01", "recovery", b.target()), calculation("U02", "meter", b.target()));
      delivery.scan(reserve(delivery, batch));

      var replies = delivery.pollBatch(right, 50);
      assertEquals(List.of(UNKNOWN, CONFIRMED), replies.stream().map(r -> r.evidence().finding()).toList());
      assertEquals(List.of("POST rows=2"), receiver.calls);
      assertEquals(1, delivery.status(right).unknown());
      assertTrue(delivery.pollBatch(right, 50).isEmpty());
      assertEquals(replies.get(0).attempt(), delivery.poll(right, LOOKUP).orElseThrow().attempt());
      assertEquals(CONFIRMED, delivery.pollBatch(right, 50).get(0).evidence().finding());
      assertEquals(3, receiver.applied.size());
      assertEquals(3, receiver.calls.size());
      assertEquals(batch, log.releaseThrough());
      assertEquals(3, delivery.status(right).confirmed());
      Files.write(Path.of("target/target-batch.txt"), receiver.calls);
    }
  }

  @Test void slowTargetOnlyBlocksAtDurableLimitAndLostReceiptUsesOriginalGet() throws Exception {
    var trace = new ArrayList<String>();
    var second = add(original, calculation("U01", "alarm", a.target(), b.target()));
    var third = add(second, calculation("U02", "meter", a.target(), b.target()));
    var fourth = add(third, calculation("U03", "meter-2", a.target(), b.target()));
    try (var healthy = new Server(left, false); var slow = new Server(right, true)) {
      var routes = Map.of(left, healthy.route(many), right, slow.route(new Limits(3, 10L * bytes)));
      try (var log = journal(1)) {
        var delivery = new TargetDelivery(log, this, many, routes);
        delivery.scan(reserve(delivery, original));
        var waiting = CompletableFuture.supplyAsync(() -> delivery.poll(right, SEND).orElseThrow());
        try {
          assertTrue(slow.entered.await(5, SECONDS));
          delivery.poll(left, SEND).orElseThrow();
          for (var next : List.of(second, third)) {
            delivery.scan(reserve(delivery, next));
            assertTrue(delivery.poll(right, SEND).isEmpty());
            assertEquals(CONFIRMED, delivery.poll(left, SEND).orElseThrow().evidence().finding());
          }
          assertFalse(waiting.isDone());
          assertEquals(3, delivery.status(left).confirmed());
          assertEquals(3, delivery.status(right).backlog().items());
          assertEquals(right, assertThrows(Full.class, () -> reserve(delivery, fourth)).binding());
          assertEquals(third, log.scanned());
          trace.add("B blocked, A=" + delivery.status(left) + " B=" + delivery.status(right));
          trace.add("paused before " + fourth.commitSeq() + " at " + log.scanned().commitSeq());
        } finally {
          slow.release.countDown();
        }
        assertEquals(UNKNOWN, waiting.get(5, SECONDS).evidence().finding());
        assertEquals(1, delivery.status(right).unknown());
      }

      try (var log = journal(2)) {
        var delivery = new TargetDelivery(log, this, many, routes);
        assertTrue(delivery.poll(right, SEND).isEmpty());
        slow.conflict = true;
        assertEquals(CONFLICT, delivery.poll(right, LOOKUP).orElseThrow().evidence().finding());
        assertEquals(start, log.releaseThrough());
        assertEquals(3, delivery.status(right).backlog().items());
        slow.conflict = false;
        slow.lose = false;
        var verified = delivery.poll(right, LOOKUP).orElseThrow();
        assertEquals(b, verified.attempt());
        assertEquals(CONFIRMED, verified.evidence().finding());
        assertEquals(1, slow.applied.size());
        assertEquals(1, log.item(b.effectId()).attempts().size());
        assertEquals(original, log.releaseThrough());
        trace.add("after GET B=" + delivery.status(right));

        delivery.scan(reserve(delivery, fourth));
        delivery.poll(left, SEND).orElseThrow();
        for (int i = 0; i < 3; i++) delivery.poll(right, SEND).orElseThrow();
        assertEquals(4, healthy.applied.size());
        assertEquals(4, slow.applied.size());
        assertEquals(4, healthy.calls.size());
        assertEquals(6, slow.calls.size());
        assertEquals(new Usage(0, 0), delivery.backlog());
        assertEquals(fourth, log.releaseThrough());
        trace.add("drained through " + fourth.commitSeq() + " A=" + delivery.status(left)
            + " B=" + delivery.status(right));
        trace.addAll(healthy.calls);
        trace.addAll(slow.calls);
      }
    }
    Files.write(Path.of("target/target-http.txt"), trace);
  }
}
