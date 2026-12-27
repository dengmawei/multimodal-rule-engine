package io.gewu.platform.worker.delivery;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.worker.commit.DeliveryJournal.Responsibility;
import java.util.*;

/** 每个实例只负责冻结的一个目标修订。查证请求不能携带原文，未命中也不是重发许可。 */
public interface DeliveryEndpoint {
  enum Finding { CONFIRMED, UNKNOWN, CONFLICT, REJECTED, UNSUPPORTED, NOT_APPLIED }

  record Evidence(Finding finding, Identity receipt) {
    public Evidence {
      Objects.requireNonNull(finding);
      if ((finding == Finding.CONFIRMED) != (receipt != null))
        throw new IllegalArgumentException("DELIVERY_EVIDENCE_INVALID");
    }
  }

  ResultDelivery.Target target();

  /** 对端调用前执行最后一次授权检查，尤其不能在等待连接或元数据前提前消费授权。 */
  Evidence write(Responsibility item, RuntimeDelivery attempt, byte[] payload, Runnable authorize);
  Evidence lookup(Responsibility item, RuntimeDelivery attempt, Runnable authorize);

  /** 复用逐笔及批量 HTTP 回执契约。绑定版本进入效果身份，GET 同时携带原尝试和摘要。 */
  record Http(HttpTarget client) implements DeliveryEndpoint {
    public Http { Objects.requireNonNull(client); }

    @Override public ResultDelivery.Target target() { return client.binding().target(); }

    @Override public Evidence write(Responsibility item, RuntimeDelivery attempt, byte[] payload,
                                    Runnable authorize) {
      return publish(Map.of(attempt, payload), authorize).get(attempt);
    }

    @Override public Evidence lookup(Responsibility item, RuntimeDelivery attempt, Runnable authorize) {
      if (client.binding().capability() == HttpTarget.Capability.WRITE_ONLY)
        return new Evidence(Finding.UNSUPPORTED, null);
      var request = request(attempt);
      authorize.run();
      return evidence(client.exchange(request, null));
    }

    /** 一次只发一个物理请求，逐项匹配效果。缺项保留 UNKNOWN，不依赖回执顺序。 */
    Map<RuntimeDelivery, Evidence> publish(Map<RuntimeDelivery, byte[]> payloads, Runnable authorize) {
      var writes = new LinkedHashMap<ResultDelivery.Attempt, byte[]>();
      payloads.forEach((attempt, payload) -> writes.put(request(attempt), payload));
      authorize.run();
      var replies = client.publish(writes);

      var result = new LinkedHashMap<RuntimeDelivery, Evidence>();
      for (var attempt : payloads.keySet()) result.put(attempt, evidence(replies.get(request(attempt))));
      return result;
    }

    private ResultDelivery.Attempt request(RuntimeDelivery original) {
      var request = new ResultDelivery.Attempt(target(), original.effectId(),
          original.target().payloadDigest(), original.attemptNo());
      if (!request.attemptId().equals(original.attemptId())
          || !target().targetId().equals(original.target().targetId())
          || !target().bindingVersion().equals(original.target().bindingVersion()))
        throw new IllegalArgumentException("DELIVERY_REQUEST_MISMATCH");

      return request;
    }

    private Evidence evidence(HttpTarget.Reply reply) {
      var finding = switch (reply.finding()) {
        case APPLIED -> Finding.CONFIRMED;
        case CONFLICT -> Finding.CONFLICT;
        case REJECTED -> Finding.REJECTED;
        case NOT_APPLIED -> Finding.NOT_APPLIED;
        case UNKNOWN -> Finding.UNKNOWN;
      };
      return new Evidence(finding, reply.receiptId());
    }
  }
}
