package io.gewu.platform.control.client;

import static io.gewu.platform.control.client.ControlJson.*;

import io.gewu.platform.control.application.SampleReceiptSink;
import io.gewu.platform.control.application.TimeReceiptSink;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleDelivery.*;
import io.gewu.platform.control.domain.TimeDelivery;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import tools.jackson.core.JacksonException;

/** 一个由部署方准入、能按 effectId 读回原子接收结果的 HTTP 目标。 */
public final class HttpSampleReceiptSink implements SampleReceiptSink, TimeReceiptSink {
  private final HttpReceiptEndpoint endpoint;
  private final Target target;

  public HttpSampleReceiptSink(String origin, String targetId, String token, Duration timeout) {
    this.endpoint = new HttpReceiptEndpoint(origin, targetId, token, timeout);
    this.target = endpoint.target();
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
    var response = endpoint.exchange(effectId, digest, attempt, send ? payload.getBytes(StandardCharsets.UTF_8) : null);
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
}
