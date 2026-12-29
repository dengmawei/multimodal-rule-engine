package io.gewu.platform.verification;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 独立验收目标。默认按效果去重，也能真实追加效果且拒绝查询以验证失效边界。 */
public final class ReceiptTargetProcess {
  private static final int MAX_BODY_BYTES=256*1024;
  private final String targetId;
  private final String bearer;
  private final Path store;
  private final boolean unqueryable;
  // 未配置时沿用旧入口的第一次 502。显式 0 关闭故障，正数只计算首次落地。
  private final Integer loseOnDelivery;
  private final boolean recordEvidence;
  private long deliveries;

  private ReceiptTargetProcess(String targetId, String bearer, Path store, boolean unqueryable,
      Integer loseOnDelivery, boolean recordEvidence) throws IOException {
    this.targetId=targetId;
    this.bearer=bearer;
    this.store=store;
    this.unqueryable=unqueryable;
    this.loseOnDelivery = loseOnDelivery;
    this.recordEvidence = recordEvidence;
    if (recordEvidence && !targetId.matches("[A-Za-z0-9._-]{1,128}"))
      throw new IllegalArgumentException("目标标识不可写入取证文件");
    if (loseOnDelivery != null) {
      if (loseOnDelivery < 0 || unqueryable) throw new IllegalArgumentException("无效故障配置");
      var journal = store.resolve("applied.log");
      if (Files.exists(journal)) deliveries = Files.readAllLines(journal).size();
    }
  }

  public static void main(String[] args) throws IOException {
    var connection=new Properties();
    try (var input=Files.newBufferedReader(Path.of(args[0]))) { connection.load(input); }
    var process=new ReceiptTargetProcess(connection.getProperty("target-id"),
        "Bearer "+connection.getProperty("token"),Path.of(connection.getProperty("store")),
        Boolean.parseBoolean(connection.getProperty("unqueryable")),
        connection.containsKey("lose-on-delivery") ? Integer.valueOf(connection.getProperty("lose-on-delivery")) : null,
        Boolean.parseBoolean(connection.getProperty("record-effect-evidence", "false")));
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",Integer.parseInt(connection.getProperty("port"))),0);
    server.createContext("/health",exchange -> {
      try (exchange) { reply(exchange,200,"{}"); }
    });
    server.createContext("/effects/",process::handle);
    server.start();
  }

  private void handle(HttpExchange exchange) throws IOException {
    long received = recordEvidence ? System.currentTimeMillis() : 0;
    try (exchange) {
      if (!bearer.equals(exchange.getRequestHeaders().getFirst("Authorization"))
          || !targetId.equals(exchange.getRequestHeaders().getFirst("X-Gewu-Target-Id"))) {
        reply(exchange,403,"{}");
        return;
      }
      String effect=exchange.getRequestURI().getPath().substring("/effects/".length());
      if (exchange.getRequestURI().getRawQuery()!=null || !effect.matches("effect-[a-f0-9]{64}")) {
        reply(exchange,400,"{}");
        return;
      }
      var target=store.resolve(effect+".effect");
      switch (exchange.getRequestMethod()) {
        case "GET" -> {
          Files.writeString(store.resolve("lookup-requests.log"), effect + System.lineSeparator(),
              StandardOpenOption.CREATE, StandardOpenOption.APPEND);
          if (loseOnDelivery != null && Files.exists(store.resolve("lost-receipt"))
              && !Files.exists(store.resolve("lookup-resumed"))) {
            Files.writeString(store.resolve("blocked.log"), effect + System.lineSeparator(),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            observe(exchange, effect, received, "BLOCKED", null, null);
            reply(exchange, 503, "{\"code\":\"LOOKUP_TEMPORARILY_BLOCKED\"}");
            return;
          }
          if (unqueryable) {
            Files.writeString(store.resolve("query-requests.log"),effect+System.lineSeparator(),
                StandardOpenOption.CREATE,StandardOpenOption.APPEND);
            observe(exchange, effect, received, "UNSUPPORTED", null, null);
            reply(exchange,405,"{\"code\":\"LOOKUP_NOT_SUPPORTED\"}");
            return;
          }
          if (!Files.exists(target)) {
            observe(exchange, effect, received, "ABSENT", null, null);
            reply(exchange,404,proof(effect)+",\"status\":\"ABSENT\"}");
          } else {
            var payload = Files.readAllBytes(target);
            observe(exchange, effect, received, "FOUND", null, null);
            acknowledge(exchange,effect,payload);
          }
        }
        case "PUT" -> apply(exchange,effect,target,received);
        default -> reply(exchange,405,"{}");
      }
    }
  }

  /** 只取已鉴权的请求元数据。旧 GET 可缺尝试和摘要，不能按现有文件推断来访身份。 */
  private void observe(HttpExchange exchange, String effect, long received, String outcome,
      Long before, Long after) throws IOException {
    if (!recordEvidence) return;
    long decided = System.currentTimeMillis();
    var attempt = exchange.getRequestHeaders().getFirst("X-Gewu-Attempt-Id");
    var digest = exchange.getRequestHeaders().getFirst("X-Gewu-Effect-Digest");
    String line = String.join("\t", exchange.getRequestMethod(), outcome, targetId, effect,
        attempt != null && attempt.matches("[a-z0-9-]{1,128}") ? attempt : "-",
        digest != null && digest.matches("sha256:[0-9a-f]{64}") ? digest : "-",
        Long.toString(received), before == null ? "-" : before.toString(),
        after == null ? "-" : after.toString(), Long.toString(decided));
    Files.writeString(store.resolve("receipt-events.tsv"), line + "\n",
        StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.SYNC);
  }

  private synchronized void apply(HttpExchange exchange,String effect,Path target,long received) throws IOException {
    byte[] payload=exchange.getRequestBody().readNBytes(MAX_BODY_BYTES+1);
    String digest=exchange.getRequestHeaders().getFirst("X-Gewu-Effect-Digest");
    String attempt=exchange.getRequestHeaders().getFirst("X-Gewu-Attempt-Id");
    if (payload.length>MAX_BODY_BYTES || !hash(payload).equals(digest)
        || attempt==null || !attempt.matches("[a-z0-9-]+")) {
      reply(exchange,400,"{}");
      return;
    }
    Files.writeString(store.resolve("put-requests.log"),effect+" "+attempt+System.lineSeparator(),
        StandardOpenOption.CREATE,StandardOpenOption.APPEND);
    if (Files.exists(target)) {
      if (!unqueryable) {
        if (!hash(Files.readAllBytes(target)).equals(digest)) {
          if (loseOnDelivery != null) {
            Files.writeString(store.resolve("conflicts.log"), effect + " " + attempt + " " + digest + System.lineSeparator(),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
          }
          observe(exchange, effect, received, "CONFLICT", null, null);
          reply(exchange,409,"{}");
        } else {
          observe(exchange, effect, received, "REPEAT", null, null);
          acknowledge(exchange,effect,payload);
        }
        return;
      }
      // 负能力夹具会对每个 PUT 都追加效果。验证不得依赖目标替平台去重。
      target=store.resolve(effect+"-"+UUID.randomUUID()+".effect");
    }
    var prepared=Files.createTempFile(store,"accepted-",".part");
    try {
      try (var channel=FileChannel.open(prepared,StandardOpenOption.WRITE)) {
        var bytes=ByteBuffer.wrap(payload);
        while (bytes.hasRemaining()) channel.write(bytes);
        channel.force(true);
      }
      // 强刷完成后只围住原子移动。移动失败不记效果，成功区间必须在注入丢回执前写出。
      long before = recordEvidence ? System.currentTimeMillis() : 0;
      Files.move(prepared,target,StandardCopyOption.ATOMIC_MOVE);
      if (recordEvidence) {
        long after = System.currentTimeMillis();
        observe(exchange, effect, received, "MOVE", before, after);
      }
    } finally { Files.deleteIfExists(prepared); }
    if (loseOnDelivery != null) {
      // 串行写入顺序是目标对账依据。重复 PUT 不进入此处，重启后仍按原目录识别故障。
      Files.writeString(store.resolve("applied.log"), effect + System.lineSeparator(),
          StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      if (++deliveries == loseOnDelivery) {
        Files.writeString(store.resolve("lost-receipt"), effect, StandardOpenOption.CREATE_NEW);
        return; // 关闭交换，不发任何响应。恢复查询不会重置故障计数。
      }
      acknowledge(exchange, effect, payload);
      return;
    }

    // 第一次实际写入已经完成。用 502 模拟丢确认，而不是先返回成功再伪造目标数据。
    var lost=store.resolve("first-receipt-lost");
    if (!Files.exists(lost)) {
      Files.createFile(lost);
      awaitFirstReceiptRelease();
      reply(exchange,502,"{}");
      return;
    }
    acknowledge(exchange,effect,payload);
  }

  private void awaitFirstReceiptRelease() throws IOException {
    var hold = store.resolve("hold-first-receipt");
    if (!Files.exists(hold)) return;
    var held = Files.createFile(store.resolve("first-receipt-held"));
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(80);
    try {
      while (Files.exists(hold) && System.nanoTime() < deadline) Thread.sleep(30);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new IOException("Receipt hold interrupted", stopped);
    } finally {
      Files.deleteIfExists(held);
    }
  }

  private void acknowledge(HttpExchange exchange,String effect,byte[] payload) throws IOException {
    String digest=hash(payload);
    String reference=hash((targetId+"\n"+effect+"\n"+digest).getBytes(StandardCharsets.UTF_8)).substring(7);
    reply(exchange,200,proof(effect)+",\"payloadDigest\":\""+digest+"\",\"receiptId\":\"receipt-"+reference+"\"}");
  }

  private String proof(String effect) {
    return "{\"targetId\":\""+targetId+"\",\"effectId\":\""+effect+"\"";
  }

  private static String hash(byte[] payload) {
    try { return "sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload)); }
    catch (java.security.NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
  }

  private static void reply(HttpExchange exchange,int status,String json) throws IOException {
    byte[] body=json.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type","application/json");
    exchange.sendResponseHeaders(status,body.length);
    exchange.getResponseBody().write(body);
  }
}
