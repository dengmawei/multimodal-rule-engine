package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.SampleRound;

/** 有界样本的独立交付责任。业务帧、外部尝试和目标确认各自持久化。 */
public final class SampleDelivery {
  public static final String CONNECTOR_PROFILE="sample-receipt-out";
  private SampleDelivery() {}

  public enum State { PENDING, UNKNOWN, ACKNOWLEDGED }
  public enum Mode { ACTIVE, STOPPED_RECONCILIATION }

  public record Target(String targetId,String targetDigest) {
    public Target {
      new Identity(targetId);
      new PackageDigest(targetDigest);
    }
  }

  public record Binding(String runScope,String runSpecFingerprint,String targetId,String targetDigest) {
    public Target target() { return new Target(targetId,targetDigest); }
  }

  public record Effect(String runScope,String effectId,String originOperationId,int sourcePosition,int outputPosition,
      String payloadDigest,State state,String attemptId,int attemptCount,String receiptId) {
    public Progress progress() {
      return new Progress(effectId,sourcePosition,outputPosition,payloadDigest,state,attemptId,attemptCount,receiptId);
    }
  }

  public record Progress(String effectId,int sourcePosition,int outputPosition,String payloadDigest,State state,
      String attemptId,int attemptCount,String receiptId) {}
  public record Summary(String targetId,int pendingDeliveries,String firstPendingEffectId) {}
  public record Work(Binding binding,Effect effect,String payload) {}

  public record Receipt(String targetId,String effectId,String payloadDigest,String receiptId) {
    public Receipt {
      new Identity(targetId);
      new Identity(effectId);
      new PackageDigest(payloadDigest);
      new Identity(receiptId);
    }
    public void require(Work work) {
      if (!targetId.equals(work.binding().targetId()) || !effectId.equals(work.effect().effectId())
          || !payloadDigest.equals(work.effect().payloadDigest()))
        throw new RunStartException("SAMPLE_DELIVERY_RECEIPT_MISMATCH",409);
    }
  }

  public static String hash(String payload) { return SampleRound.hash(payload); }
}
