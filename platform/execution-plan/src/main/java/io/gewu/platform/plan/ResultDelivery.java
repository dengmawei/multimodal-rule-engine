package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Revision;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** 一条已冻结的外部交付责任。目标绑定和发送字节随计算帧固定，重查和重试不重新路由。 */
public record ResultDelivery(Result result, Target target, PackageDigest payloadDigest) {
  public ResultDelivery {
    List.of(result, target, payloadDigest);
  }

  /** 原始采样和派生组共同标识触发。重读使用原位置，不能按温度或采样时间去重。 */
  public record Trigger(
      Identity sourceInstance, int sourcePartition, long offset, Identity itemId, Identity groupId) {
    public Trigger {
      List.of(sourceInstance, itemId, groupId);
      if (sourcePartition < 0 || offset < 0) {
        throw new IllegalArgumentException("TRIGGER_POSITION_INVALID");
      }
    }

    public Identity triggerId() {
      return id("trigger", "sampling-trigger-v1", sourceInstance, sourcePartition, offset, itemId, groupId);
    }
  }

  /** 同一触发在同一端口可产生多个业务结果，序号从零开始，先确定结果再展开目标。 */
  public record Result(
      Identity spaceId, Identity runScope, Identity nodeId, Trigger trigger,
      Identity portId, int outputOrdinal) {
    public Result {
      List.of(spaceId, runScope, nodeId, trigger, portId);
      if (outputOrdinal < 0) throw new IllegalArgumentException("OUTPUT_ORDINAL_INVALID");
    }

    public Identity outputId() {
      return id("output", "business-output-v1", spaceId, runScope, nodeId, trigger.triggerId(), portId, outputOrdinal);
    }
  }

  public record Target(Identity targetId, Revision bindingVersion) {
    public Target {
      List.of(targetId, bindingVersion);
    }
  }

  /** 同一结果发往不同绑定分别确认。内容不参与身份计算，使同身份异内容能被查出。 */
  public Identity effectId() {
    return id("effect", "delivery-effect-v1", result.outputId(), target.targetId(), target.bindingVersion());
  }

  private static Identity id(String prefix, String domain, Object... fields) {
    // 与 PlanningFingerprint v1 同字节。域为本类常量，令牌和版本仅含无需转义的 ASCII。
    // 长整型位置与尝试号是十进制字符串，分区和输出序号仍为 JSON 数值。
    var wire = new StringBuilder(256).append("[\"").append(domain).append("\",[");
    for (int i = 0; i < fields.length; i++) {
      if (i > 0) wire.append(',');
      var field = fields[i];
      if (field instanceof Integer number) wire.append(number.intValue());
      else if (field instanceof Long number) wire.append('"').append(number.longValue()).append('"');
      else if (field instanceof Identity identity) wire.append('"').append(identity.value()).append('"');
      else if (field instanceof Revision revision) wire.append('"').append(revision.value()).append('"');
      else throw new IllegalArgumentException("DELIVERY_ID_FIELD_INVALID");
    }
    var digest = PackageDigest.ofBytes(wire.append("]]").toString().getBytes(StandardCharsets.UTF_8));
    return new Identity(prefix + "-" + digest.value().substring("sha256:".length()));
  }

  public record Attempt(Target target, Identity effectId, PackageDigest payloadDigest, long attemptNo) {
    public Attempt {
      List.of(target, effectId, payloadDigest);
      if (attemptNo < 1) throw new IllegalArgumentException("DELIVERY_ATTEMPT_INVALID");
    }

    public Identity attemptId() {
      return id("attempt", "delivery-attempt-v1", effectId, attemptNo);
    }
  }

  /** 目标原子登记的生效证明。按原效果查询即可取回，不依赖某个网络请求仍存活。 */
  public record Receipt(Target target, Identity effectId, PackageDigest payloadDigest, Identity receiptId) {
    public Receipt {
      List.of(target, effectId, payloadDigest, receiptId);
    }
  }

  public enum State { PENDING, UNKNOWN, ACKNOWLEDGED }

  public enum Finding { UNKNOWN, NOT_APPLIED, APPLIED }

  /** 输出适配器按原尝试查证。NOT_APPLIED 仅用于已排除在途写入的确定结论。 */
  public record Inquiry(Attempt attempt, Finding finding, Receipt receipt) {
    public Inquiry {
      List.of(attempt, finding);
      if ((finding == Finding.APPLIED) != (receipt != null)) {
        throw new IllegalArgumentException("DELIVERY_EVIDENCE_INVALID");
      }
    }
  }

  public Progress pending() {
    return new Progress(this, 0, State.PENDING, null);
  }

  /** 控制服务保存的交付进度。发送前先持久化 UNKNOWN，崩溃或查证超时均保留原尝试。 */
  public record Progress(ResultDelivery delivery, long attemptNo, State state, Identity receiptId) {
    public Progress {
      List.of(delivery, state);
      if (attemptNo < 0 || (attemptNo == 0 && state != State.PENDING)
          || (state == State.ACKNOWLEDGED) != (receiptId != null)) {
        throw new IllegalArgumentException("DELIVERY_PROGRESS_INVALID");
      }
    }

    Progress reserve(byte[] payload) {
      if (state != State.PENDING) throw new IllegalStateException("DELIVERY_NOT_PENDING");
      if (!delivery.payloadDigest.equals(PackageDigest.ofBytes(payload))) {
        throw new IllegalArgumentException("DELIVERY_CONTENT_CONFLICT");
      }

      return new Progress(delivery, Math.incrementExact(attemptNo), State.UNKNOWN, null);
    }

    public Attempt attempt() {
      if (state != State.UNKNOWN) throw new IllegalStateException("DELIVERY_NO_OPEN_ATTEMPT");
      return new Attempt(delivery.target, delivery.effectId(), delivery.payloadDigest, attemptNo);
    }

    /** 未决时只查证。旧尝试的否定证明不得放开新尝试。 */
    public Progress reconcile(Inquiry reply) {
      if (!attempt().equals(reply.attempt())) throw new IllegalArgumentException("DELIVERY_ATTEMPT_MISMATCH");

      return switch (reply.finding()) {
        case UNKNOWN -> this;
        case NOT_APPLIED -> new Progress(delivery, attemptNo, State.PENDING, null);
        case APPLIED -> acknowledge(reply.receipt());
      };
    }

    /** 直达回执和查询命中走同一核对。异常时保留原责任，禁止改写内容或回退计算进度。 */
    public Progress acknowledge(Receipt receipt) {
      if (!delivery.target.equals(receipt.target()) || !delivery.effectId().equals(receipt.effectId())) {
        throw new IllegalArgumentException("DELIVERY_RECEIPT_MISMATCH");
      }
      if (!delivery.payloadDigest.equals(receipt.payloadDigest())) {
        throw new IllegalArgumentException("DELIVERY_CONTENT_CONFLICT");
      }
      if (state == State.ACKNOWLEDGED) {
        if (!receiptId.equals(receipt.receiptId())) throw new IllegalArgumentException("DELIVERY_RECEIPT_CONFLICT");
        return this;
      }
      if (state != State.UNKNOWN) throw new IllegalStateException("DELIVERY_NO_OPEN_ATTEMPT");

      return new Progress(delivery, attemptNo, State.ACKNOWLEDGED, receipt.receiptId());
    }
  }
}
