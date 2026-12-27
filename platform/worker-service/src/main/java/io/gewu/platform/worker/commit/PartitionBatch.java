package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.PartitionCommit.Boundary;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** 有序计算批。分区版本固定执行计划，状态编码另随批保存。二进制材料统一为规范 Base64。 */
public record PartitionBatch(
    Permit writer, Boundary predecessor, Identity attemptId, Identity stateVersion, List<Step> steps) {

  public PartitionBatch {
    List.of(writer, predecessor, attemptId, stateVersion);
    steps = List.copyOf(steps);
    var partition = writer.partition();
    if (steps.isEmpty() || !partition.equals(predecessor.partition())
        || predecessor.commitSeq() == Long.MAX_VALUE) {
      throw new IllegalArgumentException("BATCH_BOUNDARY_INVALID");
    }

    long position = predecessor.nextPosition();
    var triggers = new HashSet<ResultDelivery.Trigger>();
    var effects = new HashSet<Identity>();
    var routes = new HashSet<List<Identity>>();
    for (var step : steps) {
      if (step.position() != position || !triggers.add(step.trigger())) {
        throw new IllegalArgumentException("BATCH_INPUT_GAP_OR_DUPLICATE");
      }
      position = step.nextPosition();

      for (var message : step.downstream()) {
        if (!routes.add(List.of(message.stage(), message.partition(), message.messageId()))) {
          throw new IllegalArgumentException("BATCH_DUPLICATE_HANDOFF");
        }
      }
      for (var output : step.deliveries()) {
        var delivery = output.delivery();
        var result = delivery.result();
        if (!partition.spaceId().equals(result.spaceId()) || !partition.runScope().equals(result.runScope())
            || !step.trigger().equals(result.trigger()) || !effects.add(delivery.effectId())) {
          throw new IllegalArgumentException("BATCH_DELIVERY_MISMATCH");
        }
      }
    }
  }

  /** 定时动作以冻结的计划身份和原文重放。仅阶段输入推进位置，二者都占用批内顺序。 */
  public record Step(
      long position, Kind kind, ResultDelivery.Trigger trigger, String source,
      List<Change> changes, List<PointUpdate> points, List<StageInput> downstream,
      List<PartitionUpdate.Output> deliveries) {
    public Step {
      List.of(kind, trigger);
      PartitionUpdate.decode(source);
      changes = List.copyOf(changes);
      points = List.copyOf(points);
      downstream = List.copyOf(downstream);
      deliveries = List.copyOf(deliveries);
    }

    public long nextPosition() {
      return kind == Kind.TIMER ? position : Math.incrementExact(position);
    }
  }

  public enum Kind { INPUT, TIMER }

  public enum Store { STATE, TIMER }

  /** 同一节点下按业务键与槽位替换，空引用明确删除，空字节串仍为有效值。 */
  public record Change(Store store, Identity node, Identity key, Identity slot, String replacement) {
    public Change {
      List.of(store, node, key, slot);
      if (replacement != null) PartitionUpdate.decode(replacement);
    }
  }

  public record PointUpdate(Identity point, Identity binding, String payload) {
    public PointUpdate {
      List.of(point, binding);
      PartitionUpdate.decode(payload);
    }
  }

  /** 上游只登记交接责任。目标分区自行消费、提交下一进度。 */
  public record StageInput(Identity stage, Identity partition, Identity messageId, String payload) {
    public StageInput {
      List.of(stage, partition, messageId);
      PartitionUpdate.decode(payload);
    }
  }

  /** 完整引用包含原代次、前驱、尝试号及全批摘要，重分批、换权均不能冒认原提交。 */
  public record Attempt(Permit writer, Boundary predecessor, Identity attemptId, Boundary result) {
    public Attempt {
      Objects.requireNonNull(attemptId);
      if (!writer.partition().equals(predecessor.partition()) || !writer.partition().equals(result.partition())
          || result.commitSeq() != Math.incrementExact(predecessor.commitSeq())
          || result.nextPosition() < predecessor.nextPosition()) {
        throw new IllegalArgumentException("BATCH_REFERENCE_INVALID");
      }
    }
  }

  public Attempt reference() {
    return encode().reference();
  }

  /** 只在当前提交准备期间持有规范原文，不向历史索引或恢复快照附加缓存。 */
  record Encoded(String json, Attempt reference) {}

  Encoded encode() {
    var json = WorkerPreparationCodec.write(this);
    var digest = PackageDigest.ofBytes(json.getBytes(UTF_8));
    var result = new Boundary(writer.partition(), predecessor.commitSeq() + 1,
        steps.get(steps.size() - 1).nextPosition(), digest);
    return new Encoded(json, new Attempt(writer, predecessor, attemptId, result));
  }
}
