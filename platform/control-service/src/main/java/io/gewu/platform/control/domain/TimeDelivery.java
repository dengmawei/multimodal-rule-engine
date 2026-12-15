package io.gewu.platform.control.domain;

/** 时间结果按帧和原 effectId 登记外部责任，保留目标观察与重查确认两个层次。 */
public final class TimeDelivery {
  private TimeDelivery() {}

  public enum State { PENDING, UNKNOWN, TARGET_OBSERVED, ACKNOWLEDGED }

  public record Binding(String operationId, String runScope, String runSpecFingerprint, String targetId,
      String targetDigest) {
    public SampleDelivery.Target target() { return new SampleDelivery.Target(targetId, targetDigest); }
  }

  public record Effect(String operationId, String effectId, String stageId, String unitId, long stateSeq,
      String frameDigest, String payloadDigest, State state, String attemptId, int attemptCount,
      long leaseUntilMillis, String receiptId) {
    public Progress progress() {
      return new Progress(effectId, stageId, unitId, stateSeq, frameDigest, payloadDigest, state,
          attemptId, attemptCount, receiptId);
    }
  }

  public record Progress(String effectId, String stageId, String unitId, long stateSeq, String frameDigest,
      String payloadDigest, State state, String attemptId, int attemptCount, String receiptId) {}

  public record Summary(String targetId, int pending, int unknown, int observed, long acknowledged,
      String firstPendingEffectId) {}

  public record Counts(State state, int total) {}

  public record Work(Binding binding, Effect effect, String payload) {
    public void require(SampleDelivery.Receipt receipt) {
      if (!binding.targetId().equals(receipt.targetId()) || !effect.effectId().equals(receipt.effectId())
          || !effect.payloadDigest().equals(receipt.payloadDigest())) {
        throw new RunStartException("TIME_DELIVERY_RECEIPT_MISMATCH", 409);
      }
    }
  }

  public record Reservation(Work work, boolean putAllowed) {}
}
