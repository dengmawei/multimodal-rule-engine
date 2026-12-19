package io.gewu.platform.verification;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 故障夹具暂扣或丢弃实际应用的回执，原调用仍经过固定地址和身份协议。 */
final class PeriodWorkerReplyFixture implements AutoCloseable {
  private final HttpServer server;
  private final URI upstream;
  private final String context;
  private final List<String> requestHeaders;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
  private final AtomicReference<String> rejectPath = new AtomicReference<>();
  private final AtomicReference<String> dropPath = new AtomicReference<>();
  private final AtomicReference<JsonNode> dropped = new AtomicReference<>();
  private final AtomicReference<HeldReply> heldReply = new AtomicReference<>();
  private final AtomicInteger dataBatchReplies = new AtomicInteger();
  private final AtomicInteger dataBatchFrames = new AtomicInteger();
  private final AtomicInteger singleDataReplies = new AtomicInteger();
  private final AtomicLong batchNanos = new AtomicLong();

  PeriodWorkerReplyFixture(String worker) throws IOException {
    this(worker, "/internal/worker/", "X-Gewu-Worker-Control-Authorization");
  }

  PeriodWorkerReplyFixture(String upstream, String context, String authHeader) throws IOException {
    this.upstream = URI.create(upstream);
    this.context = context;
    requestHeaders = List.of(authHeader, "Accept", "Content-Type");
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(context, this::relay);
    server.start();
  }

  String origin() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

  void dropNext(String operation) {
    dropped.set(null);
    dropPath.set(context + operation);
  }

  void rejectNext(String operation) {
    dropped.set(null);
    rejectPath.set(context + operation);
  }

  JsonNode dropped() { return dropped.get(); }
  int dataBatchReplies() { return dataBatchReplies.get(); }
  int dataBatchFrames() { return dataBatchFrames.get(); }
  int singleDataReplies() { return singleDataReplies.get(); }
  long batchMicros() { return TimeUnit.NANOSECONDS.toMicros(batchNanos.get()); }

  HeldReply holdNextSuccess(String operation) {
    var hold = new HeldReply(context + operation);
    if (!heldReply.compareAndSet(null, hold)) throw new IllegalStateException("Worker reply hold already armed");
    return hold;
  }

  private void relay(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
    try (exchange) {
      var path = exchange.getRequestURI();
      var body = exchange.getRequestBody().readAllBytes();
      String rejected = rejectPath.get();
      if (path.getPath().equals(rejected) && rejectPath.compareAndSet(rejected, null)) {
        write(exchange, 502, "{\"code\":\"FIXTURE_REQUEST_LOST\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return;
      }
      var request = HttpRequest.newBuilder(upstream.resolve(path))
          .timeout(Duration.ofSeconds(60)).method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.ofByteArray(body));
      for (String header : requestHeaders) {
        var value = exchange.getRequestHeaders().getFirst(header);
        if (value != null) request.header(header, value);
      }
      long started = System.nanoTime();
      var response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
      if (response.statusCode() == 200 && path.getPath().equals(context + "event-time-data-batch")) {
        // 只计代理收到成功批量响应的往返耗时。候选仍须由控制服务提交、确认。
        batchNanos.addAndGet(System.nanoTime() - started);
        var frames = JsonMapper.builder().build().readTree(response.body()).required("frames");
        dataBatchReplies.incrementAndGet();
        dataBatchFrames.addAndGet(frames.size());
      } else if (response.statusCode() == 200 && Boolean.getBoolean("wp17.kafka-data-batch")
          && path.getPath().equals(context + "event-time-round")) {
        var frame = JsonMapper.builder().build().readTree(response.body());
        if ("DATA".equals(frame.at("/round/input/kind").asText())) singleDataReplies.incrementAndGet();
      }
      var hold = heldReply.get();
      if (response.statusCode() == 200 && hold != null && hold.path.equals(path.getPath())
          && heldReply.compareAndSet(hold, null)) {
        hold.reached.countDown();
        hold.release.await(40, TimeUnit.SECONDS);
        write(exchange, 502, "{\"code\":\"FIXTURE_ACK_LOST\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return;
      }
      String target = dropPath.get();
      if (response.statusCode() == 200 && path.getPath().equals(target) && dropPath.compareAndSet(target, null)) {
        dropped.set(JsonMapper.builder().build().readTree(response.body()));
        write(exchange, 502, "{\"code\":\"FIXTURE_ACK_LOST\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
      } else {
        write(exchange, response.statusCode(), response.body());
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  static final class HeldReply implements AutoCloseable {
    private final String path;
    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    private HeldReply(String path) { this.path = path; }

    boolean await(Duration timeout) throws InterruptedException {
      return reached.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override public void close() { release.countDown(); }
  }

  private static void write(com.sun.net.httpserver.HttpExchange exchange, int status, byte[] bytes) throws IOException {
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
  }

  @Override
  public void close() { server.stop(0); }
}
