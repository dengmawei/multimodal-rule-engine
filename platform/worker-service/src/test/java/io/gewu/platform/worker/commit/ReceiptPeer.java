package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ResultDelivery.Target;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.delivery.HttpTarget;
import io.gewu.platform.worker.delivery.HttpTarget.Capability;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** 各目标独占监听端口和账本。请求日志包括失败与重复，效果表只计首次生效。 */
final class ReceiptPeer implements AutoCloseable {
  enum Fault { NONE, SLOW, UNAVAILABLE, ABSENT, REJECT, WRONG_TARGET, DROP_BEFORE, STALE, OVERSIZE, LOST }
  record Request(String method, String effectId, String attemptId, String payloadDigest, String payload, Fault fault) {}
  record Proof(String targetId, String effectId, String payloadDigest, String receiptId) {}
  record Effect(Proof proof, String payload, String attemptId) {}

  private final HttpServer server;
  private final ExecutorService pool = Executors.newFixedThreadPool(2);
  private final String token = UUID.randomUUID().toString();
  private final Set<String> fenced = new HashSet<>();
  final Target target;
  final AtomicInteger posts = new AtomicInteger();
  final AtomicInteger storedCount = new AtomicInteger();
  final List<Request> requests = new CopyOnWriteArrayList<>();
  final Map<String, Effect> effects = Collections.synchronizedMap(new LinkedHashMap<>());
  final CountDownLatch stored = new CountDownLatch(1);
  final CountDownLatch release = new CountDownLatch(1);
  volatile Fault fault = Fault.NONE;
  // 仅回环压测端使用。效果已落账，延迟回执不能持有账本锁或阻塞其他目标。
  volatile int responseDelayMillis;

  ReceiptPeer(String name) throws IOException {
    this(new Target(id(name), new Revision("1")));
  }

  ReceiptPeer(Target target) throws IOException {
    this.target = target;
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
    server.setExecutor(pool);
    server.createContext("/effects/", this::handle);
    server.createContext("/effect-batches", this::batch);
    server.start();
  }

  HttpTarget client(Capability capability, int attempts, int timeoutMillis) {
    return new HttpTarget(target, "http://127.0.0.1:" + server.getAddress().getPort(), token,
        Duration.ofMillis(timeoutMillis), capability, attempts);
  }

  /** 只通过子进程的标准输入交接回环地址和临时凭据，避免进入命令行和落盘样本。 */
  void connectChild(java.io.DataOutputStream pipe) throws IOException {
    pipe.writeInt(server.getAddress().getPort());
    pipe.writeUTF(token);
  }

  HttpDelivery.Route route(int count) {
    return new HttpDelivery.Route(client(Capability.LOOKUP, 1, 3000), count, 1024);
  }

  HttpTarget batchClient() {
    return new HttpTarget(target, "http://127.0.0.1:" + server.getAddress().getPort(), token,
        Duration.ofSeconds(5), Capability.LOOKUP, 1, true);
  }

  private record Row(String effectId, String attemptId, String payloadDigest, String payload) {}

  private void batch(HttpExchange exchange) throws IOException {
    try (exchange) {
      var headers = exchange.getRequestHeaders();
      if (!"POST".equals(exchange.getRequestMethod()) || !("Bearer " + token).equals(headers.getFirst("Authorization"))
          || !target.targetId().value().equals(headers.getFirst("X-Gewu-Target-Id"))) {
        respond(exchange, 403, null);
        return;
      }
      posts.incrementAndGet();
      var rows = WorkerPreparationCodec.read(exchange.getRequestBody().readAllBytes(), Row[].class);
      var reply = new LinkedHashMap<String, Proof>();
      for (var row : rows) {
        var bytes = Base64.getDecoder().decode(row.payload());
        if (!PackageDigest.ofBytes(bytes).value().equals(row.payloadDigest())) {
          respond(exchange, 409, null);
          return;
        }
        var body = new String(bytes, UTF_8);
        var effect = effects.computeIfAbsent(row.effectId(), key -> new Effect(
            new Proof(target.targetId().value(), key, row.payloadDigest(),
                "saved-" + target.targetId().value() + "-" + storedCount.incrementAndGet()), body, row.attemptId()));
        if (!body.equals(effect.payload())) {
          respond(exchange, 409, null);
          return;
        }
        reply.put(row.effectId(), effect.proof());
      }

      if (fault == Fault.SLOW) {
        stored.countDown();
        try {
          if (!release.await(20, TimeUnit.SECONDS)) return;
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
      }
      if (fault == Fault.LOST) return;
      if (fault == Fault.ABSENT) reply.remove(rows[0].effectId());
      if (fault == Fault.WRONG_TARGET)
        reply.put(rows[0].effectId(), new Proof("other", rows[0].effectId(), rows[0].payloadDigest(), "wrong"));
      respond(exchange, 200, reply);
    }
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      var headers = exchange.getRequestHeaders();
      if (!("Bearer " + token).equals(headers.getFirst("Authorization"))
          || !target.targetId().value().equals(headers.getFirst("X-Gewu-Target-Id"))) {
        respond(exchange, 403, null);
        return;
      }
      var request = new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath().substring(9),
          headers.getFirst("X-Gewu-Attempt-Id"), headers.getFirst("X-Gewu-Effect-Digest"),
          new String(exchange.getRequestBody().readAllBytes(), UTF_8), fault);
      requests.add(request);
      if (request.fault() == Fault.UNAVAILABLE) { respond(exchange, 503, null); return; }
      if (request.fault() == Fault.ABSENT) { respond(exchange, 404, null); return; }
      if (request.fault() == Fault.REJECT) { respond(exchange, 422, null); return; }
      if (request.fault() == Fault.DROP_BEFORE) { respond(exchange, 503, null); return; }

      Object reply;
      synchronized (effects) {
        var effect = effects.get(request.effectId());
        if ("PUT".equals(request.method())) {
          if (fenced.contains(request.attemptId())
              || !PackageDigest.ofBytes(request.payload().getBytes(UTF_8)).value().equals(request.payloadDigest())
              || (effect != null && !effect.payload().equals(request.payload()))) {
            respond(exchange, 409, null);
            return;
          }
          if (effect == null) {
            var proof = new Proof(target.targetId().value(), request.effectId(), request.payloadDigest(),
                "saved-" + target.targetId().value() + "-" + (effects.size() + 1));
            effect = new Effect(proof, request.payload(), request.attemptId());
            effects.put(request.effectId(), effect);
          }
        }

        if (effect == null) {
          // 查无效果且同步封存此尝试，迟到的同次 PUT 也只能被拒。
          fenced.add(request.attemptId());
          reply = Map.of("finding", "NOT_APPLIED", "effectId", request.effectId(),
              "attemptId", request.fault() == Fault.STALE ? "old" : request.attemptId(),
              "targetId", target.targetId().value(), "payloadDigest", request.payloadDigest());
        } else {
          reply = effect.proof();
        }
      }

      int delay = responseDelayMillis;
      if (delay > 0) {
        try {
          Thread.sleep(delay);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
      }
      if (request.fault() == Fault.SLOW) {
        stored.countDown();
        try {
          if (!release.await(20, TimeUnit.SECONDS)) return;
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
      }
      if (request.fault() == Fault.LOST) return;
      if (request.fault() == Fault.WRONG_TARGET) {
        reply = new Proof("other", request.effectId(), request.payloadDigest(), "wrong");
      }
      if (request.fault() == Fault.OVERSIZE) reply = "x".repeat(9000);
      respond(exchange, 200, reply);
    }
  }

  private void respond(HttpExchange exchange, int code, Object reply) throws IOException {
    byte[] body = WorkerPreparationCodec.write(reply).getBytes(UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(code, body.length);
    exchange.getResponseBody().write(body);
  }

  @Override public void close() {
    release.countDown();
    server.stop(0);
    pool.shutdownNow();
  }
}
