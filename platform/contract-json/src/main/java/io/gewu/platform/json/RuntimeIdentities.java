package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import java.util.List;

/** 采样组、触发、效果与请求沿用既有域。带业务键和修订的结果另用新域。 */
public final class RuntimeIdentities {
  private RuntimeIdentities() {}

  public static Calculation sampling(SamplingEvent event, Identity keyDomain, List<Result> results) {
    var first = event.reports().get(0).offset();
    var group = SamplingEventJsonCodec.sampleGroupId(event);
    var key = new BusinessKey(keyDomain, event.rule().subjectId());
    var trigger = event.triggersCalculation()
        ? id("trigger", "sampling-trigger-v1", first.source().sourceInstanceId(),
            first.partition(), first.position(), group, key.value())
        : null;
    return new Calculation(key, group, trigger, results);
  }

  public static Identity actionId(Partition partition, Action action) {
    return id("action", "runtime-action-v2", partition.spaceId(), partition.runScope(), partition.stageId(),
        action.nodeId(), action.key().domain(), action.key().value(), action.slot(), action.domain(),
        action.dueMillis(), action.generation());
  }

  /** resultKey 在同一节点、端口和业务键内唯一。迟到重排、交接与重算不得重编号。 */
  public static Identity outputId(Partition partition, BusinessKey key, Result result) {
    return id("output", "revision-output-v2", partition.spaceId(), partition.runScope(), result.nodeId(),
        result.portId(), key.domain(), key.value(), result.resultKey(), result.revision());
  }

  public static Identity effectId(Identity outputId, Target target) {
    return id("effect", "delivery-effect-v1", outputId, target.targetId(), target.bindingVersion());
  }

  public static Identity attemptId(Identity effectId, long attemptNo) {
    if (attemptNo < 1) throw new IllegalArgumentException("INVALID_ATTEMPT_NUMBER");
    return id("attempt", "delivery-attempt-v1", effectId, attemptNo);
  }

  static void requireAttempt(RuntimeDelivery delivery) {
    var effect = effectId(delivery.outputId(), delivery.target());
    if (!effect.equals(delivery.effectId()) || !attemptId(effect, delivery.attemptNo()).equals(delivery.attemptId()))
      throw new WireException("/attemptId", "ATTEMPT_MISMATCH", "Inconsistent delivery identity");
  }

  private static Identity id(String prefix, String domain, Object... fields) {
    var digest = PlanningFingerprint.of(domain, List.of(fields));
    return new Identity(prefix + "-" + digest.value().substring("sha256:".length()));
  }
}
