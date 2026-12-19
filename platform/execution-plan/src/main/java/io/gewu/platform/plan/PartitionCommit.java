package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.ResultDelivery.Progress;
import io.gewu.platform.plan.ResultDelivery.Trigger;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Worker 提交的单分区候选帧。位置、状态增量和全部交付责任由同一可靠提交决定。 */
public record PartitionCommit(
    String format, Permit writer, Boundary predecessor, long commitSeq, Input input,
    PackageDigest deltaDigest, List<ResultDelivery> outbox) {
  public static final String FORMAT = "partition-commit-v1";

  public PartitionCommit {
    if (!FORMAT.equals(format)) throw new IllegalArgumentException("PARTITION_FORMAT_UNSUPPORTED");
    List.of(writer, predecessor, input, deltaDigest);
    var partition = writer.partition();
    if (!partition.equals(predecessor.partition()) || predecessor.commitSeq() == Long.MAX_VALUE
        || commitSeq != predecessor.commitSeq() + 1 || input.position() != predecessor.nextPosition()) {
      throw new IllegalArgumentException("PARTITION_PREDECESSOR_MISMATCH");
    }

    outbox = List.copyOf(outbox);
    var effects = new HashSet<Identity>();
    for (var delivery : outbox) {
      var result = delivery.result();
      if (!partition.spaceId().equals(result.spaceId()) || !partition.runScope().equals(result.runScope())
          || !input.trigger().equals(result.trigger()) || !effects.add(delivery.effectId())) {
        throw new IllegalArgumentException("PARTITION_OUTBOX_MISMATCH");
      }
    }
  }

  /** 各阶段只推进自己的输入流。版本固定计划、绑定快照和状态编码。 */
  public record Partition(
      Identity spaceId, Identity runScope, Identity version, Identity stageId, Identity partitionId) {
    public Partition {
      List.of(spaceId, runScope, version, stageId, partitionId);
    }
  }

  public record Permit(Partition partition, long ownerEpoch, Identity permitId) {
    public Permit {
      List.of(partition, permitId);
      if (ownerEpoch < 1) throw new IllegalArgumentException("PARTITION_EPOCH_INVALID");
    }
  }

  /** 序号零是受控的初始切点。摘要串联完整前驱，不能只比较序号。 */
  public record Boundary(Partition partition, long commitSeq, long nextPosition, PackageDigest frameDigest) {
    public Boundary {
      List.of(partition, frameDigest);
      if (commitSeq < 0 || nextPosition < 0) throw new IllegalArgumentException("PARTITION_BOUNDARY_INVALID");
    }
  }

  /** 本阶段的读区间与原采样位置相互独立。重做必须取得原字节并重算摘要。 */
  public record Input(long position, long nextPosition, Trigger trigger, PackageDigest inputDigest) {
    public Input {
      List.of(trigger, inputDigest);
      if (position < 0 || nextPosition <= position) throw new IllegalArgumentException("PARTITION_INPUT_INVALID");
    }
  }

  public Boundary reference() {
    var bytes = WorkerPreparationCodec.write(this).getBytes(StandardCharsets.UTF_8);
    return new Boundary(writer.partition(), commitSeq, input.nextPosition(), PackageDigest.ofBytes(bytes));
  }

  /** 控制服务在写入事务内读取的权威头和有效许可。撤权或到期时 current 为空。 */
  public record Authority(Boundary head, Permit current) {
    public Authority {
      Objects.requireNonNull(head);
      if (current != null && !head.partition().equals(current.partition())) {
        throw new IllegalArgumentException("PARTITION_AUTHORITY_MISMATCH");
      }
    }

    private void requireCurrent(Permit holder) {
      if (current == null || !current.equals(holder)) {
        throw new IllegalStateException("PARTITION_FENCED");
      }
    }
  }

  /** 控制服务在原子追加时复核授权和前驱，重试与迟到提交也必须经过此检查。 */
  public void requireAppend(Authority authority) {
    authority.requireCurrent(writer);
    if (!predecessor.equals(authority.head())) throw new IllegalStateException("PARTITION_HEAD_CHANGED");
  }

  public enum Outcome { UNKNOWN, NOT_COMMITTED, COMMITTED }

  /** 控制服务对指定帧的终局判定或未决答复。空查询结果不能推断 NOT_COMMITTED。 */
  public record Lookup(Boundary requested, Outcome outcome) {
    public Lookup {
      List.of(requested, outcome);
    }
  }

  public enum Action { PAUSE_AND_QUERY, RESTORE_COMMITTED, REDO_ORIGINAL }

  /** Worker 先查原帧。查到已提交只走恢复，旧持有者没有继续写入的权利。 */
  public Action resolve(Lookup lookup, Authority authority, Boundary applied, Input available) {
    if (!reference().equals(lookup.requested())) throw new IllegalArgumentException("PARTITION_LOOKUP_MISMATCH");

    return switch (lookup.outcome()) {
      case UNKNOWN -> Action.PAUSE_AND_QUERY;
      case COMMITTED -> Action.RESTORE_COMMITTED;
      case NOT_COMMITTED -> {
        requireAppend(authority);
        if (!predecessor.equals(applied) || !input.equals(available)) {
          throw new IllegalStateException("PARTITION_REDO_MATERIAL_MISMATCH");
        }
        yield Action.REDO_ORIGINAL;
      }
    };
  }

  /** 控制服务查证原帧属于当前有效历史且已可恢复。头变更后重新核对前缀归属。 */
  public record Confirmation(Boundary frame, Boundary head) {
    public Confirmation {
      if (!frame.partition().equals(head.partition()) || frame.commitSeq() > head.commitSeq()
          || (frame.commitSeq() == head.commitSeq() && !frame.equals(head))
          || (frame.commitSeq() < head.commitSeq() && frame.nextPosition() >= head.nextPosition())) {
        throw new IllegalArgumentException("PARTITION_CONFIRMATION_MISMATCH");
      }
    }
  }

  /** 检查点或已核实的 Redis 镜像。装载失败时不能把缺失状态当作空状态。 */
  public record Checkpoint(Boundary at, PackageDigest snapshotDigest) {
    public Checkpoint {
      List.of(at, snapshotDigest);
    }

    public Projection load(Confirmation proof, byte[] snapshot) {
      if (!at.equals(proof.frame()) || snapshot == null || !snapshotDigest.equals(PackageDigest.ofBytes(snapshot))) {
        throw new IllegalArgumentException("PARTITION_CHECKPOINT_MISMATCH");
      }
      return new Projection(at, proof.head());
    }
  }

  /** Redis 投影只按确认顺序补增量。返回的候选游标须与状态变更原子生效，失败保留原游标。 */
  public record Projection(Boundary applied, Boundary head) {
    public Projection {
      new Confirmation(applied, head);
    }

    public long appliedSeq() {
      return applied.commitSeq();
    }

    public boolean caughtUp() {
      return applied.equals(head);
    }

    public Projection next(Confirmation proof, PartitionCommit frame, byte[] delta) {
      if (!head.equals(proof.head()) || !applied.equals(frame.predecessor())
          || !frame.reference().equals(proof.frame())) {
        throw new IllegalArgumentException("PARTITION_REPLAY_GAP");
      }
      if (delta == null || !frame.deltaDigest().equals(PackageDigest.ofBytes(delta))) {
        throw new IllegalArgumentException("PARTITION_DELTA_MISMATCH");
      }

      return new Projection(proof.frame(), head);
    }
  }

  /** 当前持有者可接续旧帧的原交付责任。控制服务必须提供该帧在可恢复前缀内的确认证据。 */
  public Progress reserveDelivery(
      Authority authority, Permit sender, Confirmation proof, Progress progress, byte[] payload) {
    authority.requireCurrent(sender);
    if (!sender.partition().equals(writer.partition()) || !authority.head().equals(proof.head())
        || !reference().equals(proof.frame()) || !outbox.contains(progress.delivery())) {
      throw new IllegalArgumentException("DELIVERY_FRAME_UNCONFIRMED");
    }

    return progress.reserve(payload);
  }
}
