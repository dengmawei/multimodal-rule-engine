package io.gewu.platform.verification;

import static io.gewu.platform.verification.GroupTemperatureReplay.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** 单个本机目标的查证客户端。只从私有文件读取连接参数，不向报告复制令牌。 */
final class ReceiptProbe {
  private final HttpClient client;
  private final String target;
  private final String origin;
  private final String token;
  final Path store;

  ReceiptProbe(HttpClient client, Path directory, String target) throws IOException {
    this.client = client;
    this.target = target;
    var props = new Properties();
    try (var input = Files.newBufferedReader(directory.resolve("effect-target-private.properties"))) {
      props.load(input);
    }
    store = directory.resolve("effect-target-store");
    if (!target.equals(props.getProperty("target-id"))
        || !Files.isSameFile(store, Path.of(props.getProperty("store")))) {
      throw new IOException("目标身份或持久化目录不匹配 " + target);
    }
    origin = "http://127.0.0.1:" + Integer.parseInt(props.getProperty("port"));
    token = props.getProperty("token");
  }

  private HttpRequest.Builder request(String id) {
    if (!id.matches("effect-[a-f0-9]{64}")) throw new IllegalArgumentException("无效业务身份");
    return HttpRequest.newBuilder(URI.create(origin + "/effects/" + id)).timeout(Duration.ofSeconds(3))
        .header("Authorization", "Bearer " + token).header("X-Gewu-Target-Id", target);
  }

  HttpResponse<String> put(Effect effect) throws IOException, InterruptedException {
    if (!target.equals(effect.target())) throw new IllegalArgumentException("目标不匹配");
    var request = request(effect.id()).header("X-Gewu-Effect-Digest", "sha256:" + hash(effect.payload()))
        .header("X-Gewu-Attempt-Id", UUID.randomUUID().toString())
        .PUT(HttpRequest.BodyPublishers.ofString(effect.payload(), UTF_8)).build();
    var response = client.send(request, HttpResponse.BodyHandlers.ofString());
    if (validReceipt(response, effect.id(), effect.payload())) {
      // 仅客户端收到且通过核验的回执才可保留。目标落盘本身不能证明发送方收到确认。
      Files.writeString(store.getParent().resolve(effect.id() + ".receipt.json"), response.body());
    }
    return response;
  }

  boolean validReceipt(HttpResponse<String> response, String id, String payload) {
    if (response.statusCode() != 200) return false;
    return validReceipt(response.body(), id, payload);
  }

  boolean previouslyConfirmed(String id, String payload) throws IOException {
    var receipt = store.getParent().resolve(id + ".receipt.json");
    return Files.exists(receipt) && validReceipt(Files.readString(receipt), id, payload);
  }

  private boolean validReceipt(String json, String id, String payload) {
    var body = JSON.readTree(json);
    String digest = "sha256:" + hash(payload);
    return target.equals(body.path("targetId").asText()) && id.equals(body.path("effectId").asText())
        && digest.equals(body.path("payloadDigest").asText())
        && ("receipt-" + hash(target + "\n" + id + "\n" + digest)).equals(body.path("receiptId").asText());
  }

  String lookup(String id, String payload) throws InterruptedException {
    try {
      var response = client.send(request(id).GET().build(), HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() == 503) return "BLOCKED";
      if (response.statusCode() == 404) {
        var body = JSON.readTree(response.body());
        if (target.equals(body.path("targetId").asText()) && id.equals(body.path("effectId").asText())
            && "ABSENT".equals(body.path("status").asText())) return "ABSENT";
      }
      if (payload != null && validReceipt(response, id, payload)) return "CONFIRMED";
      return "INVALID_PROOF";
    } catch (IOException unavailable) {
      return "UNREACHABLE";
    }
  }

  void resume() throws IOException {
    if (!Files.exists(store.resolve("lost-receipt"))) throw new IOException("故障尚未命中");
    Files.createFile(store.resolve("lookup-resumed"));
  }
}
