package io.gewu.platform.control.client;

import static io.gewu.platform.control.client.ControlJson.*;

import io.gewu.platform.control.application.SampleReceiptSink;
import io.gewu.platform.control.application.TimeReceiptSink;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleDelivery;
import io.gewu.platform.control.domain.SampleDelivery.*;
import io.gewu.platform.control.domain.TimeDelivery;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.*;
import tools.jackson.core.JacksonException;

/** 一个由部署方准入、能按 effectId 读回原子接收结果的 HTTP 目标。 */
public final class HttpSampleReceiptSink implements SampleReceiptSink, TimeReceiptSink {
  private final URI origin;
  private final Target target;
  private final String bearer;
  private final Duration timeout;
  private final HttpClient client;

  public HttpSampleReceiptSink(String origin,String targetId,String token,Duration timeout) {
    this.origin=URI.create(origin);
    if (!Set.of("http","https").contains(this.origin.getScheme()) || this.origin.getHost()==null
        || this.origin.getRawUserInfo()!=null || this.origin.getRawQuery()!=null || this.origin.getRawFragment()!=null
        || !Set.of("","/").contains(this.origin.getRawPath())) throw new IllegalArgumentException("SAMPLE_DELIVERY_ORIGIN_REQUIRED");
    if (token==null || !token.matches("[A-Za-z0-9_-]{32,256}"))
      throw new IllegalArgumentException("SAMPLE_DELIVERY_CREDENTIAL_REQUIRED");
    if (timeout.toMillis()<100 || timeout.toMillis()>60_000) throw new IllegalArgumentException("SAMPLE_DELIVERY_TIMEOUT_RANGE");
    // 固定地址及目标身份。旋转凭据时不改变已经持久化的目标绑定。
    this.target=new Target(targetId,SampleDelivery.hash("sample-http-receipt-v1\n"+this.origin.resolve("/")+"\n"+targetId));
    this.bearer="Bearer "+token;
    this.timeout=timeout;
    this.client=HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
  }

  @Override public Target target() { return target; }
  @Override public Receipt query(Work work) { return exchange(work,false); }
  @Override public Receipt put(Work work) { return exchange(work,true); }
  @Override public Receipt query(TimeDelivery.Work work) { return timeExchange(work, false); }
  @Override public Receipt put(TimeDelivery.Work work) { return timeExchange(work, true); }

  private Receipt exchange(Work work,boolean send) {
    var effect = work.effect();
    var receipt = exchange(work.binding().target(), effect.effectId(), effect.payloadDigest(), effect.attemptId(), work.payload(), send);
    if (receipt != null) receipt.require(work);
    return receipt;
  }

  private Receipt timeExchange(TimeDelivery.Work work, boolean put) {
    var effect = work.effect();
    try {
      var receipt = exchange(work.binding().target(), effect.effectId(), effect.payloadDigest(), effect.attemptId(), work.payload(), put);
      if (receipt != null) work.require(receipt);
      return receipt;
    } catch (SampleReceiptSink.Unavailable unavailable) {
      throw new TimeReceiptSink.Unavailable();
    }
  }

  private Receipt exchange(Target bound, String effectId, String digest, String attempt, String payload, boolean send) {
    if (!bound.equals(target) || !effectId.matches("effect-[a-f0-9]{64}"))
      throw new RunStartException("SAMPLE_DELIVERY_TARGET_CHANGED",409);
    var request=HttpRequest.newBuilder(origin.resolve("/effects/"+effectId)).timeout(timeout)
        .header("Authorization",bearer).header("Accept","application/json").header("X-Gewu-Target-Id",target.targetId());
    if (send) {
      request.header("Content-Type","application/json").header("X-Gewu-Effect-Digest", digest)
          .header("X-Gewu-Attempt-Id", attempt).PUT(HttpRequest.BodyPublishers.ofString(payload));
    } else request.GET();
    var response=send(request.build());
    if (!response.headers().firstValue("Content-Type").map(value -> value.split(";",2)[0].strip()
        .equalsIgnoreCase("application/json")).orElse(false)) throw new SampleReceiptSink.Unavailable();
    try {
      if (!send && response.statusCode()==404) {
        var fields=fields(response.body(),"targetId","effectId","status");
        if (target.targetId().equals(text(fields,"targetId")) && effectId.equals(text(fields,"effectId"))
            && "ABSENT".equals(text(fields,"status"))) return null;
        throw new SampleReceiptSink.Unavailable();
      }
      if (response.statusCode()==409) throw new RunStartException("SAMPLE_DELIVERY_TARGET_CONFLICT",409);
      if (response.statusCode()!=200 && !(send && response.statusCode()==201)) throw new SampleReceiptSink.Unavailable();
      var fields=fields(response.body(),"targetId","effectId","payloadDigest","receiptId");
      return new Receipt(text(fields,"targetId"),text(fields,"effectId"),text(fields,"payloadDigest"),text(fields,"receiptId"));
    } catch (IllegalArgumentException | JacksonException invalid) {
      throw new SampleReceiptSink.Unavailable();
    }
  }

  private HttpResponse<byte[]> send(HttpRequest request) {
    var pending=client.sendAsync(request,ignored -> new BoundedBody(8192));
    try {
      return pending.get(timeout.toMillis(),TimeUnit.MILLISECONDS);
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
