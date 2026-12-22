package io.gewu.platform.plan;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.SamplingEvent;
import io.gewu.platform.contracts.SamplingReceipt;
import io.gewu.platform.json.SamplingEventJsonCodec;
import io.gewu.platform.plan.PartitionCommit.Authority;
import io.gewu.platform.plan.PartitionCommit.Confirmation;
import io.gewu.platform.plan.PartitionCommit.Input;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import java.nio.charset.StandardCharsets;

/** 将采样组接入已有分区协议。沿用原帧、许可和交付身份算法，不改变单点帧格式。 */
public record SamplingCommit(SamplingEvent event, PartitionCommit frame) {
  private static final SamplingEventJsonCodec CODEC = new SamplingEventJsonCodec();

  public SamplingCommit {
    var partition = frame.writer().partition();
    var actual = frame.input();
    if (!partition.spaceId().equals(event.rule().device().source().spaceId())
        || !actual.equals(input(event, actual.position(), actual.nextPosition())))
      throw new IllegalArgumentException("SAMPLING_INPUT_MISMATCH");
    if (!event.triggersCalculation() && !frame.outbox().isEmpty())
      throw new IllegalArgumentException("INCOMPLETE_GROUP_OUTPUT");
  }

  /** v1 帧需要输入引用。未齐时只作状态结算定位，不向算子发出计算触发。 */
  public static Input input(SamplingEvent event, long position, long nextPosition) {
    var first = event.reports().get(0).offset();
    var reference = new Trigger(first.source().sourceInstanceId(), first.partition(), first.position(),
        SamplingEventJsonCodec.sampleGroupId(event), event.rule().subjectId());
    var bytes = CODEC.writeEvent(event).getBytes(StandardCharsets.UTF_8);
    return new Input(position, nextPosition, reference, PackageDigest.ofBytes(bytes));
  }

  /**
   * 控制服务以权威确认和当前分区头核对原帧。接管后保留原写入代次，
   * 同一逻辑结果在多个绑定上的交付只呈现一次。发送仍须另行校验当前许可。
   */
  public SamplingReceipt confirmed(Authority authority, Confirmation proof) {
    var ref = frame.reference();
    if (!ref.equals(proof.frame()) || !authority.head().equals(proof.head()))
      throw new IllegalArgumentException("SAMPLING_FRAME_UNCONFIRMED");

    var partition = ref.partition();
    var trigger = frame.input().trigger();
    var outputs = frame.outbox().stream().map(d -> d.result().outputId()).distinct().toList();
    return new SamplingReceipt(1, partition.spaceId(), partition.runScope(), partition.version(),
        partition.stageId(), partition.partitionId(), frame.writer().ownerEpoch(),
        ref.commitSeq(), ref.nextPosition(), ref.frameDigest(), trigger.itemId(),
        event.triggersCalculation() ? trigger.triggerId() : null, outputs);
  }
}
