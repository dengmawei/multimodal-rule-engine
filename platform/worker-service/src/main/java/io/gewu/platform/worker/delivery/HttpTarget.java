package io.gewu.platform.worker.delivery;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.core.JacksonException;

/** 外部效果协议。宿主从已验证的冻结绑定装配，凭据只驻留在客户端，回执不授予新能力。 */
public final class HttpTarget {
  public enum Capability { WRITE_ONLY, LOOKUP, FENCED_LOOKUP }
  public enum Finding { UNKNOWN, APPLIED, NOT_APPLIED, REJECTED, CONFLICT }
  public record Reply(Finding finding, Identity receiptId) {}
  public record Binding(Target target, PackageDigest endpoint, Capability capability, int maxAttempts) {
    public Binding {
      List.of(target, endpoint, capability);
      if (maxAttempts < 1 || (capability != Capability.FENCED_LOOKUP && maxAttempts != 1)) {
        throw new IllegalArgumentException("DELIVERY_RETRY_POLICY_INVALID");
      }
    }
  }

  private static final Reply UNKNOWN = new Reply(Finding.UNKNOWN, null);
  private static final Reply CONFLICT = new Reply(Finding.CONFLICT, null);
  private static final Set<String> RECEIPT = Set.of("targetId", "effectId", "payloadDigest", "receiptId");
  private static final Set<String> NEGATIVE = Set.of("targetId", "effectId", "payloadDigest", "attemptId", "finding");
  private final Binding binding;
  private final URI origin;
  private final String bearer;
  private final Duration timeout;
  private final HttpClient client;

  public HttpTarget(Target target, String address, String token, Duration timeout,
                    Capability verified, int maxAttempts) {
    var uri = URI.create(address);
    if (!Set.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null
        || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
        || !Set.of("", "/").contains(uri.getRawPath()) || uri.getPort() > 65535 || uri.getPort() == 0
        || ("http".equals(uri.getScheme()) && !"127.0.0.1".equals(uri.getHost()))) {
      throw new IllegalArgumentException("DELIVERY_ORIGIN_INVALID");
    }
    if (token == null || !token.matches("[A-Za-z0-9_-]{32,256}")
        || timeout.toMillis() < 100 || timeout.toMillis() > 60_000) {
      throw new IllegalArgumentException("DELIVERY_CLIENT_INVALID");
    }

    origin = uri.resolve("/");
    var digest = PackageDigest.ofBytes(("sample-http-receipt-v1\n" + origin + "\n"
        + target.targetId().value()).getBytes(UTF_8));
    binding = new Binding(target, digest, verified, maxAttempts);
    bearer = "Bearer " + token;
    this.timeout = timeout;
    client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout)
        .followRedirects(HttpClient.Redirect.NEVER).build();
  }

  public Binding binding() { return binding; }

  /** 正文为空引用表示按原效果和尝试查证。普通未命中、超时和非规范证明都不能释放责任。 */
  public Reply exchange(Attempt attempt, byte[] payload) {
    if (!binding.target().equals(attempt.target()) || !attempt.effectId().value().matches("effect-[a-f0-9]{64}")
        || (payload == null && binding.capability() == Capability.WRITE_ONLY)
        || (payload != null && !attempt.payloadDigest().equals(PackageDigest.ofBytes(payload)))) {
      throw new IllegalArgumentException("DELIVERY_REQUEST_MISMATCH");
    }

    var request = HttpRequest.newBuilder(origin.resolve("effects/" + attempt.effectId().value()))
        .timeout(timeout).header("Authorization", bearer).header("Accept", "application/json")
        .header("X-Gewu-Target-Id", attempt.target().targetId().value())
        .header("X-Gewu-Effect-Digest", attempt.payloadDigest().value())
        .header("X-Gewu-Attempt-Id", attempt.attemptId().value());
    if (payload != null) {
      // 即使运行环境开启了底层自动重试，也不允许同一预留再次发布正文。
      var used = new AtomicBoolean();
      var once = HttpRequest.BodyPublishers.ofInputStream(() ->
          used.compareAndSet(false, true) ? new ByteArrayInputStream(payload) : null);
      request.header("Content-Type", "application/json").PUT(payload.length == 0 ? once
          : HttpRequest.BodyPublishers.fromPublisher(once, payload.length));
    }

    var pending = client.sendAsync(request.build(), ignored -> new ReceiptBody());
    try {
      var response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
      int status = response.statusCode();
      if (status == 409) return CONFLICT;
      if (payload != null && Set.of(400, 401, 403, 422).contains(status)) {
        return new Reply(Finding.REJECTED, null);
      }
      if (status != 200 && !(payload != null && status == 201)) return UNKNOWN;
      if (!response.headers().firstValue("Content-Type").map(type ->
          type.split(";", 2)[0].strip().equalsIgnoreCase("application/json")).orElse(false)) return UNKNOWN;

      return proof(attempt, payload == null, response.body());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return UNKNOWN;
    } catch (ExecutionException | TimeoutException | JacksonException | IllegalArgumentException invalid) {
      return UNKNOWN;
    } finally {
      pending.cancel(true);
    }
  }

  private Reply proof(Attempt attempt, boolean query, byte[] body) {
    Map<?, ?> fields = WorkerPreparationCodec.read(body, Map.class);
    if (fields == null || fields.values().stream().anyMatch(value -> !(value instanceof String))) return UNKNOWN;
    boolean negative = query && binding.capability() == Capability.FENCED_LOOKUP
        && fields.keySet().equals(NEGATIVE) && "NOT_APPLIED".equals(fields.get("finding"));
    if (!negative && !fields.keySet().equals(RECEIPT)) return UNKNOWN;

    if (!attempt.target().targetId().value().equals(fields.get("targetId"))
        || !attempt.effectId().value().equals(fields.get("effectId"))
        || !attempt.payloadDigest().value().equals(fields.get("payloadDigest"))) return CONFLICT;
    if (negative) {
      return attempt.attemptId().value().equals(fields.get("attemptId"))
          ? new Reply(Finding.NOT_APPLIED, null) : CONFLICT;
    }
    return new Reply(Finding.APPLIED, new Identity((String) fields.get("receiptId")));
  }

  /** 按实际读取字节限流，分块响应也不能绕过上限。 */
  private static final class ReceiptBody implements HttpResponse.BodySubscriber<byte[]> {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private Flow.Subscription subscription;

    @Override public CompletionStage<byte[]> getBody() { return result; }
    @Override public void onSubscribe(Flow.Subscription subscription) {
      this.subscription = subscription;
      subscription.request(1);
    }
    @Override public void onNext(List<ByteBuffer> buffers) {
      for (var buffer : buffers) {
        if (buffer.remaining() > 8192 - bytes.size()) {
          subscription.cancel();
          result.completeExceptionally(new IllegalStateException("DELIVERY_RECEIPT_LIMIT"));
          return;
        }
        var chunk = new byte[buffer.remaining()];
        buffer.get(chunk);
        bytes.writeBytes(chunk);
      }
      subscription.request(1);
    }
    @Override public void onError(Throwable failure) { result.completeExceptionally(failure); }
    @Override public void onComplete() { result.complete(bytes.toByteArray()); }
  }
}
