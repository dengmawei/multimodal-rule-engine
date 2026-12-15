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

  private ReceiptTargetProcess(String targetId,String bearer,Path store,boolean unqueryable) {
    this.targetId=targetId;
    this.bearer=bearer;
    this.store=store;
    this.unqueryable=unqueryable;
  }

  public static void main(String[] args) throws IOException {
    var connection=new Properties();
    try (var input=Files.newBufferedReader(Path.of(args[0]))) { connection.load(input); }
    var process=new ReceiptTargetProcess(connection.getProperty("target-id"),
        "Bearer "+connection.getProperty("token"),Path.of(connection.getProperty("store")),
        Boolean.parseBoolean(connection.getProperty("unqueryable")));
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",Integer.parseInt(connection.getProperty("port"))),0);
    server.createContext("/health",exchange -> {
      try (exchange) { reply(exchange,200,"{}"); }
    });
    server.createContext("/effects/",process::handle);
    server.start();
  }

  private void handle(HttpExchange exchange) throws IOException {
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
          if (unqueryable) {
            Files.writeString(store.resolve("query-requests.log"),effect+System.lineSeparator(),
                StandardOpenOption.CREATE,StandardOpenOption.APPEND);
            reply(exchange,405,"{\"code\":\"LOOKUP_NOT_SUPPORTED\"}");
            return;
          }
          if (!Files.exists(target)) reply(exchange,404,proof(effect)+",\"status\":\"ABSENT\"}");
          else acknowledge(exchange,effect,Files.readAllBytes(target));
        }
        case "PUT" -> apply(exchange,effect,target);
        default -> reply(exchange,405,"{}");
      }
    }
  }

  private synchronized void apply(HttpExchange exchange,String effect,Path target) throws IOException {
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
        if (!hash(Files.readAllBytes(target)).equals(digest)) reply(exchange,409,"{}");
        else acknowledge(exchange,effect,payload);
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
      Files.move(prepared,target,StandardCopyOption.ATOMIC_MOVE);
    } finally { Files.deleteIfExists(prepared); }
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
