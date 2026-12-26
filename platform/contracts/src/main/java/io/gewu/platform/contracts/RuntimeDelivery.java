package io.gewu.platform.contracts;

import io.gewu.platform.contracts.RuntimeCommit.Boundary;
import io.gewu.platform.contracts.RuntimeCommit.Target;
import java.util.List;

/**
 * 已提交责任的一次外部尝试。UNKNOWN 保存原请求，不代表计算未提交。
 * 只有核验同一目标、原绑定、效果和原文的证据才能补确认。
 */
public record RuntimeDelivery(
    int formatVersion, Boundary committed, Identity outputId, Target target, Identity effectId,
    long attemptNo, Identity attemptId, Confirmation confirmation) implements RuntimeMessage {

  public enum Status { UNKNOWN, ACKNOWLEDGED }

  public record Confirmation(Identity receiptId, long confirmedAtMillis) {
    public Confirmation { Checks.required(receiptId, "receiptId"); }
  }

  public RuntimeDelivery {
    RuntimeMessage.requireVersion(formatVersion);
    List.of(committed, outputId, target, effectId, attemptId);
    if (committed.commitSeq() == 0 || attemptNo < 1)
      throw new IllegalArgumentException("INVALID_DELIVERY_ATTEMPT");
  }

  public Status status() { return confirmation == null ? Status.UNKNOWN : Status.ACKNOWLEDGED; }

  /** 仅接受同一原尝试的查证答复。重复确认幂等，矛盾证据不得覆盖已确认事实。 */
  public RuntimeDelivery reconcile(RuntimeDelivery evidence) {
    if (!committed.equals(evidence.committed) || !outputId.equals(evidence.outputId)
        || !target.equals(evidence.target) || !effectId.equals(evidence.effectId)
        || attemptNo != evidence.attemptNo || !attemptId.equals(evidence.attemptId))
      throw new IllegalArgumentException("ATTEMPT_MISMATCH");

    if (evidence.confirmation == null) return this;
    if (confirmation != null && !confirmation.equals(evidence.confirmation))
      throw new IllegalArgumentException("RECEIPT_CONFLICT");
    return evidence;
  }
}
