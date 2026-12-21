package io.gewu.platform.worker.ingress;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.control.client.HttpResultSink;
import io.gewu.platform.control.application.PartitionDelivery.Finding;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionHistory;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** 仅用于独占回环联验。投影本轮协调器的单个分区，不注册到服务目录，也不接受控制命令。 */
final class PointObservation implements AutoCloseable {
  record Origin(Permit permit, Boundary head) {}
  private record Sample(Boundary head, PartitionHistory.Pause pause, Progress progress) {}

  private final Path root;
  private final Origin origin;
  private final String base;
  private final Map<String, String> scope;
  private final AtomicLong sequence = new AtomicLong();
  private final HttpServer server;
  private volatile Sample current;
  private HttpResultSink sink;
  private Attempt attempt;

  PointObservation(Path root) throws IOException {
    this.root = root;
    origin = WorkerPreparationCodec.read(Files.readAllBytes(root.resolve("boundary.json")), Origin.class);
    var key = origin.permit().partition();
    base = "/api/control/spaces/" + key.spaceId().value() + "/runs";
    scope = Map.of("operationId", key.runScope().value(), "runScope", key.runScope().value(),
        "version", key.version().value(), "groupId", key.partitionId().value(),
        "ownerEpoch", Long.toString(origin.permit().ownerEpoch()));
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(System.getenv("OBSERVATION_PORT"))), 0);
    server.createContext(base, this::read);
  }

  void pause(PartitionHistory.Pause gap, Boundary checkpoint) throws Exception {
    if (!gap.partition().equals(origin.head().partition()) || !gap.partition().equals(checkpoint.partition())) {
      throw new IllegalStateException("恢复分区不一致");
    }
    current = new Sample(checkpoint, gap, null);
    server.start();
    await("replay");
  }

  void lost(Permit permit, Boundary head, Progress progress, HttpResultSink sink) throws Exception {
    if (!permit.equals(origin.permit())) throw new IllegalStateException("持有者已变化");
    this.sink = sink;
    attempt = progress.attempt();
    current = new Sample(head, null, progress);
    await("persist");
  }

  void acknowledged(Progress progress) throws Exception {
    if (!progress.delivery().equals(current.progress().delivery()) || progress.attemptNo() != attempt.attemptNo()) {
      throw new IllegalStateException("责任或尝试发生变化");
    }
    current = new Sample(current.head(), null, progress);
    await("observed");
  }

  private void await(String file) throws Exception {
    // 浏览器断言通过后由本机测试进程推进故障场景，HTTP 请求不能改变该进度。
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(100);
    while (!Files.exists(root.resolve(file))) {
      if (System.nanoTime() >= until) throw new IllegalStateException("未完成浏览器核对 " + file);
      Thread.sleep(100);
    }
  }

  private Map<String, String> delivery(Progress progress) {
    var d = progress.delivery();
    return Map.of("outputId", d.result().outputId().value(), "effectId", d.effectId().value(),
        "targetId", d.target().targetId().value(), "bindingVersion", d.target().bindingVersion().value(),
        "attemptId", attempt.attemptId().value(), "payloadDigest", d.payloadDigest().value());
  }

  private Object snapshot(Sample sample) {
    var at = Instant.now().toString();
    var head = sample.head();
    var key = head.partition();
    var gap = sample.pause();
    var progress = sample.progress();
    boolean lost = progress != null && progress.state() == State.UNKNOWN;
    var row = new HashMap<String, Object>(scope);
    for (var name : List.of("nodes","edges","members","queues","sources","frames","actions","changes","history","deliveries")) {
      row.put(name, List.of());
    }
    row.put("graphId", System.getenv("OBSERVATION_GRAPH"));
    row.put("title", "G1 循环泵驱动端均温 · 恢复联验");
    row.put("controlRevision", scope.get("ownerEpoch"));
    row.put("observedAt", at);
    row.put("instance", gap == null ? "RUNNING" : "PAUSED");
    row.put("calculation", gap == null ? "NORMAL" : "WAITING");
    row.put("commit", "COMMITTED");
    row.put("cause", gap != null ? "GAP" : lost ? "UNKNOWN" : "NONE");
    row.put("reason", gap != null ? gap.reason() : lost ? "目标 A 的原回执尚未确认" : "");
    row.put("delivery", progress == null ? "UNAVAILABLE" : progress.state().name());
    row.put("recovery", List.of(Map.of("stageId", key.stageId().value(), "partitionId", key.partitionId().value(),
        "recoverableSeq", Long.toString(head.commitSeq()),
        "requiredSeq", Long.toString(gap == null ? head.commitSeq() : origin.head().commitSeq()),
        "state", gap == null ? "RECOVERED" : "GAP",
        "gap", gap == null ? "" : gap.fromSeq() + "–" + gap.toSeq() + " 增量缺失")));
    if (progress != null) {
      var item = new HashMap<>(delivery(progress));
      item.put("state", progress.state().name());
      if (progress.receiptId() != null) item.put("receiptId", progress.receiptId().value());
      row.put("deliveries", List.of(item));
    }
    return Map.of("spaceId", key.spaceId().value(), "fresh", true, "sequence", Long.toString(sequence.incrementAndGet()),
        "observedAt", at, "items", List.of(row));
  }

  private Object inspect(Sample sample, String query) {
    if (query == null || sample.progress() == null || sample.progress().state() != State.UNKNOWN) return null;
    var expected = new HashMap<>(scope);
    expected.put("spaceId", sample.head().partition().spaceId().value());
    expected.putAll(delivery(sample.progress()));
    var actual = new HashMap<String,String>();
    for (String pair : query.split("&")) {
      var parts = pair.split("=", 2);
      if (parts.length != 2 || actual.put(parts[0], URLDecoder.decode(parts[1], UTF_8)) != null) return null;
    }
    if (!actual.equals(expected)) return null;

    // 查询只用日志中的原尝试，不接受来自前端的地址、负载或替换身份。
    var result = sink.query(attempt);
    if (result.finding() == Finding.APPLIED) {
      expected.put("state", "ACKNOWLEDGED");
      expected.put("receiptId", result.receipt().receiptId().value());
    } else {
      expected.put("state", result.finding().name());
    }
    return expected;
  }

  private void read(HttpExchange exchange) throws IOException {
    try (exchange) {
      if (!"GET".equals(exchange.getRequestMethod()) ||
          !("Bearer " + System.getenv("OBSERVATION_REVIEWER")).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
        exchange.sendResponseHeaders(403, -1);
        return;
      }
      var path = exchange.getRequestURI();
      var sample = current;
      Object result = null;
      if (base.equals(path.getPath()) && path.getRawQuery() == null) result = snapshot(sample);
      if ((base + "/" + scope.get("operationId") + "/deliveries").equals(path.getPath())) {
        result = inspect(sample, path.getRawQuery());
      }
      if (result == null) {
        exchange.sendResponseHeaders(404, -1);
        return;
      }
      var body = WorkerPreparationCodec.write(result).getBytes(UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.getResponseHeaders().set("Cache-Control", "no-store");
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
    }
  }

  @Override public void close() { server.stop(0); }
}
