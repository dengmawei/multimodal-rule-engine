package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.ResultDelivery.Target;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.delivery.HttpTarget;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** 仅供重启用例的单效果目标。每端各自落盘，GET 必须从效果文件读证，不向 Worker 共享目录。 */
final class DurableReceiptPeer implements AutoCloseable {
  record Request(String method, String targetId, String effectId, String attemptId, String payloadDigest,
                 int bytes, int status) {}
  record Applied(String targetId, String effectId, String attemptId, String payloadDigest,
                 String receiptId, String body) {}

  private final HttpServer server;
  private final Target target;
  private final Path effect;
  private final Path calls;
  private final String token = UUID.randomUUID().toString();
  private final boolean omitReceipt;
  volatile boolean unavailable;
  volatile Runnable beforeProof = () -> {};
  private volatile Exception failure;

  DurableReceiptPeer(Path directory, Target target, boolean omitReceipt) throws IOException {
    this.target = target;
    this.omitReceipt = omitReceipt;
    effect = directory.resolve("applied.json");
    calls = Files.createFile(directory.resolve("calls.jsonl"));
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/effects/", this::handle);
    server.start();
  }

  int port() { return server.getAddress().getPort(); }

  void connect(DataOutputStream pipe) throws IOException {
    pipe.writeInt(port());
    pipe.writeUTF(token);
  }

  HttpTarget client() {
    return new HttpTarget(target, "http://127.0.0.1:" + port(), token, Duration.ofSeconds(5),
        HttpTarget.Capability.LOOKUP, 1);
  }

  synchronized Applied applied() throws IOException {
    return WorkerPreparationCodec.read(Files.readAllBytes(effect), Applied.class);
  }

  synchronized List<Request> requests() throws IOException {
    if (failure != null) throw new IOException("RECEIPT_PEER_FAILED", failure);
    return Files.readAllLines(calls).stream()
        .map(line -> WorkerPreparationCodec.read(line.getBytes(UTF_8), Request.class)).toList();
  }

  private synchronized void handle(HttpExchange exchange) {
    try (exchange) {
      var headers = exchange.getRequestHeaders();
      if (!("Bearer " + token).equals(headers.getFirst("Authorization"))) {
        failure = new IOException("UNAUTHORIZED_REQUEST");
        exchange.sendResponseHeaders(403, -1);
        return;
      }

      var method = exchange.getRequestMethod();
      var id = exchange.getRequestURI().getPath().substring("/effects/".length());
      var binding = headers.getFirst("X-Gewu-Target-Id");
      var attempt = headers.getFirst("X-Gewu-Attempt-Id");
      var digest = headers.getFirst("X-Gewu-Effect-Digest");
      var bytes = exchange.getRequestBody().readAllBytes();
      if (!target.targetId().value().equals(binding) || attempt == null || digest == null)
        throw new IOException("REQUEST_IDENTITY_MISSING");

      int status;
      if ("PUT".equals(method)) {
        if (!PackageDigest.ofBytes(bytes).value().equals(digest)) throw new IOException("WRONG_PAYLOAD");
        // 首次写入才产生效果。先同步持久化，再按测试条件省略回执正文。
        var saved = new Applied(binding, id, attempt, digest, "stored-" + UUID.randomUUID(),
            Base64.getEncoder().encodeToString(bytes));
        Files.writeString(effect, WorkerPreparationCodec.write(saved), CREATE_NEW, WRITE, SYNC);
        status = omitReceipt ? 204 : 200;
      } else if ("GET".equals(method) && bytes.length == 0) {
        status = unavailable ? 503 : 200;
      } else {
        throw new IOException("UNEXPECTED_REQUEST");
      }

      var request = new Request(method, binding, id, attempt, digest, bytes.length, status);
      Files.writeString(calls, WorkerPreparationCodec.write(request) + "\n", APPEND, SYNC);
      if (status != 200) {
        exchange.sendResponseHeaders(status, -1);
        return;
      }

      var saved = applied();
      if (!saved.targetId().equals(binding) || !saved.effectId().equals(id)
          || !saved.attemptId().equals(attempt) || !saved.payloadDigest().equals(digest))
        throw new IOException("NOT_ORIGINAL_ATTEMPT");
      var proof = Map.of("targetId", saved.targetId(), "effectId", saved.effectId(),
          "payloadDigest", saved.payloadDigest(), "receiptId", saved.receiptId());
      var body = WorkerPreparationCodec.write(proof).getBytes(UTF_8);
      if ("GET".equals(method)) beforeProof.run();
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(status, body.length);
      exchange.getResponseBody().write(body);
    } catch (Exception invalid) {
      failure = invalid;
    }
  }

  @Override public void close() { server.stop(0); }
}
