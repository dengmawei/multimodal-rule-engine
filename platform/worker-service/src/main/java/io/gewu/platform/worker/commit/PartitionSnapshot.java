package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionHistory.Pause;
import io.gewu.platform.plan.PartitionHistory.Paused;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.PartitionBatch.Change;
import java.util.*;

/**
 * 分区计算状态的完整基点。只含仍存活的状态和定时器。输入切点由完整提交边界定位，
 * 点、下游和交付责任始终由原 Kafka 批次持有，恢复时不派发或重新计算。
 */
public record PartitionSnapshot(String format, Identity stateVersion, Boundary at, List<Change> cells) {
  private static final String FORMAT = "worker-state-v1";
  private static final Comparator<Change> KEY = Comparator.comparing(Change::store)
      .thenComparing(c -> c.node().value()).thenComparing(c -> c.key().value())
      .thenComparing(c -> c.slot().value());

  public PartitionSnapshot {
    List.of(stateVersion, at);
    cells = List.copyOf(cells);
    if (!FORMAT.equals(format) || (at.commitSeq() == 0 && !cells.isEmpty())) {
      throw new IllegalArgumentException("STATE_SNAPSHOT_INVALID");
    }
    Change previous = null;
    for (var cell : cells) {
      if (cell.replacement() == null || (previous != null && KEY.compare(previous, cell) >= 0)) {
        throw new IllegalArgumentException("STATE_CELL_INVALID");
      }
      previous = cell;
    }
  }

  public byte[] bytes() {
    var bytes = WorkerPreparationCodec.write(this).getBytes(UTF_8);
    if (bytes.length > WorkerPreparationCodec.MAX_BYTES) throw new IllegalArgumentException("STATE_SNAPSHOT_LIMIT");
    return bytes;
  }

  /** 清单由受信宿主独立保管，不能从待恢复的 Redis 值生成。 */
  public Checkpoint checkpoint() {
    return new Checkpoint(at, PackageDigest.ofBytes(bytes()));
  }

  /** 显式从登记的零号切点回放，不能将丢失的非零检查点解释为空状态。 */
  public static PartitionSnapshot initial(PartitionJournal journal) {
    return new PartitionSnapshot(FORMAT, journal.stateVersion(), journal.start(), List.of());
  }

  public static PartitionSnapshot restore(PartitionJournal journal, Permit owner, Checkpoint proof, byte[] bytes) {
    var head = journal.recoveryHead(owner);
    if (proof == null || bytes == null) throw paused(head, 0, "PARTITION_CHECKPOINT_MISSING");

    long seq = proof.at().commitSeq();
    PartitionSnapshot base;
    try {
      base = WorkerPreparationCodec.read(bytes, PartitionSnapshot.class);
      if (seq > head.commitSeq() || !journal.stateVersion().equals(base.stateVersion())
          || !Arrays.equals(bytes, base.bytes()) || !proof.equals(base.checkpoint())
          || !base.at().equals(seq == 0 ? journal.start() : journal.committed(seq).reference().result())) {
        throw new IllegalArgumentException("STATE_BASE_INVALID");
      }
    } catch (RuntimeException invalid) {
      var failure = paused(head, seq, "PARTITION_CHECKPOINT_MISMATCH");
      failure.initCause(invalid);
      throw failure;
    }

    var restored = base.advance(journal, head);
    if (!head.equals(journal.recoveryHead(owner))) throw new IllegalStateException("JOURNAL_HEAD_CHANGED");
    return restored;
  }

  /** 冻结本轮目标。按批内顺序覆盖同一槽，空引用删除，空字节串仍然是值。 */
  PartitionSnapshot advance(PartitionJournal journal, Boundary head) {
    if (at.equals(head)) return this;
    var values = new TreeMap<Change, Change>(KEY);
    cells.forEach(cell -> values.put(cell, cell));
    var cursor = at;
    while (cursor.commitSeq() < head.commitSeq()) {
      var batch = next(journal, cursor);

      for (var step : batch.steps()) {
        for (var change : step.changes()) {
          if (change.replacement() == null) values.remove(change);
          else values.put(change, change);
        }
      }
      cursor = batch.reference().result();
    }
    if (!cursor.equals(head)) throw paused(head, head.commitSeq(), "PARTITION_HEAD_MISMATCH");

    return new PartitionSnapshot(FORMAT, stateVersion, cursor, List.copyOf(values.values()));
  }

  static PartitionBatch next(PartitionJournal journal, Boundary cursor) {
    long seq = Math.incrementExact(cursor.commitSeq());
    var batch = journal.committed(seq);
    if (!cursor.equals(batch.predecessor()) || !journal.stateVersion().equals(batch.stateVersion())) {
      throw paused(cursor, seq, "PARTITION_REPLAY_GAP");
    }
    return batch;
  }

  private static Paused paused(Boundary head, long seq, String reason) {
    return new Paused(new Pause(head.partition(), seq, seq, reason));
  }
}
