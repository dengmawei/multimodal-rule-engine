package io.gewu.platform.control.client;

import io.gewu.platform.control.application.SampleReceiptSink;
import io.gewu.platform.control.domain.SampleDelivery;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.*;

/** 外部回执协议共用的固定端点。禁止跟随重定向，限制响应大小和等待时间。 */
final class HttpReceiptEndpoint {
  private final URI origin;
  private final SampleDelivery.Target target;
  private final String bearer;
  private final Duration timeout;
  private final HttpClient client;

  HttpReceiptEndpoint(String origin, String targetId, String token, Duration timeout) {
    this.origin = URI.create(origin);
    if (!Set.of("http", "https").contains(this.origin.getScheme()) || this.origin.getHost() == null
        || this.origin.getRawUserInfo() != null || this.origin.getRawQuery() != null
        || this.origin.getRawFragment() != null || !Set.of("", "/").contains(this.origin.getRawPath())) {
      throw new IllegalArgumentException("SAMPLE_DELIVERY_ORIGIN_REQUIRED");
    }
    if (token == null || !token.matches("[A-Za-z0-9_-]{32,256}")) {
      throw new IllegalArgumentException("SAMPLE_DELIVERY_CREDENTIAL_REQUIRED");
    }
    if (timeout.toMillis() < 100 || timeout.toMillis() > 60_000) {
      throw new IllegalArgumentException("SAMPLE_DELIVERY_TIMEOUT_RANGE");
    }

    this.target = new SampleDelivery.Target(targetId,
        SampleDelivery.hash("sample-http-receipt-v1\n" + this.origin.resolve("/") + "\n" + targetId));
    this.bearer = "Bearer " + token;
    this.timeout = timeout;
    this.client = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
  }

  SampleDelivery.Target target() { return target; }

  HttpResponse<byte[]> exchange(String effect, String digest, String attempt, byte[] payload) {
    if (!effect.matches("effect-[a-f0-9]{64}")) throw new IllegalArgumentException("DELIVERY_EFFECT_INVALID");
    var request = HttpRequest.newBuilder(origin.resolve("/effects/" + effect)).timeout(timeout)
        .header("Authorization", bearer).header("Accept", "application/json")
        .header("X-Gewu-Target-Id", target.targetId());
    if (payload != null) {
      request.header("Content-Type", "application/json").header("X-Gewu-Effect-Digest", digest)
          .header("X-Gewu-Attempt-Id", attempt).PUT(HttpRequest.BodyPublishers.ofByteArray(payload));
    } else {
      request.GET();
    }

    var pending = client.sendAsync(request.build(), ignored -> new BoundedBody(8192));
    try {
      return pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new SampleReceiptSink.Unavailable();
    } catch (ExecutionException | TimeoutException unavailable) {
      throw new SampleReceiptSink.Unavailable();
    } finally {
      if (!pending.isDone()) pending.cancel(true);
    }
  }
}
