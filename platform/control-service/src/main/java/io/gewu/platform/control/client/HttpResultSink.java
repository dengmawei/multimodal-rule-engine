package io.gewu.platform.control.client;

import static io.gewu.platform.control.client.ControlJson.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.control.application.PartitionDelivery.*;
import io.gewu.platform.control.application.SampleReceiptSink;
import io.gewu.platform.plan.ResultDelivery.Attempt;
import io.gewu.platform.plan.ResultDelivery.Receipt;
import io.gewu.platform.plan.ResultDelivery.Target;
import java.time.Duration;
import java.util.Objects;
import tools.jackson.core.JacksonException;

/** 分区结果按原绑定发送冻结字节。目标不返回版本，只能在匹配的端点上按原尝试补全。 */
public final class HttpResultSink implements Sink {
  private static final Reply UNKNOWN = new Reply(Finding.UNKNOWN, null);
  private static final Reply CONFLICT = new Reply(Finding.CONFLICT, null);
  private final Target target;
  private final HttpReceiptEndpoint http;

  public HttpResultSink(Target target, String origin, String token, Duration timeout) {
    this.target = target;
    this.http = new HttpReceiptEndpoint(origin, target.targetId().value(), token, timeout);
  }

  @Override public Target target() { return target; }
  @Override public PackageDigest endpoint() { return new PackageDigest(http.target().targetDigest()); }

  @Override public Reply put(Attempt attempt, byte[] payload) {
    if (!attempt.payloadDigest().equals(PackageDigest.ofBytes(Objects.requireNonNull(payload)))) {
      throw new IllegalArgumentException("DELIVERY_CONTENT_CONFLICT");
    }
    return exchange(attempt, payload);
  }

  @Override public Reply query(Attempt attempt) {
    return exchange(attempt, null);
  }

  private Reply exchange(Attempt attempt, byte[] payload) {
    if (!target.equals(attempt.target())) throw new IllegalArgumentException("DELIVERY_BINDING_CHANGED");
    try {
      var response = http.exchange(attempt.effectId().value(), attempt.payloadDigest().value(),
          attempt.attemptId().value(), payload);
      int code = response.statusCode();
      if (code == 409) return CONFLICT;
      // 协议中 PUT 的参数或鉴权拒绝发生在写入前。GET 被拒不能否定原 PUT。
      if (payload != null && (code == 400 || code == 401 || code == 403 || code == 422)) {
        return new Reply(Finding.REJECTED, null);
      }
      if (code != 200 && !(payload != null && code == 201)) return UNKNOWN;
      if (!response.headers().firstValue("Content-Type").map(value -> value.split(";", 2)[0].strip()
          .equalsIgnoreCase("application/json")).orElse(false)) return UNKNOWN;

      var fields = fields(response.body(), "targetId", "effectId", "payloadDigest", "receiptId");
      if (!target.targetId().value().equals(text(fields, "targetId"))
          || !attempt.effectId().value().equals(text(fields, "effectId"))
          || !attempt.payloadDigest().value().equals(text(fields, "payloadDigest"))) return CONFLICT;

      var receipt = new Receipt(target, attempt.effectId(), attempt.payloadDigest(),
          new Identity(text(fields, "receiptId")));
      return new Reply(Finding.APPLIED, receipt);
    } catch (SampleReceiptSink.Unavailable | JacksonException | IllegalArgumentException invalid) {
      return UNKNOWN;
    }
  }
}
