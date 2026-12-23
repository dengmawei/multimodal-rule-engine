package io.gewu.platform.worker.commit;

import io.gewu.platform.plan.PartitionCommit.*;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 每份许可独占一个投影。宿主先完成原尝试查证，恢复后再注册调度。
 * 宿主提供独立有界 I/O 池，禁止调用方执行。单分区只排一个任务，积压批次留在日志。
 */
public final class PartitionProjection {
  public interface Mirror {
    /** 按实读旧值和实时许可修复完整镜像，包括缺键和写响应丢失。 */
    void reconcile(Permit owner, PartitionSnapshot snapshot, Runnable recheck);
    /** 只在镜像仍处于原许可和准确前驱时原子推进。 */
    void append(Permit owner, PartitionBatch batch);
  }

  /** 仅连接中断可有限降级。权限、数据、并发冲突及调度异常均须停下查证。 */
  public static final class Unavailable extends IllegalStateException {
    public Unavailable(Throwable cause) { super("STATE_MIRROR_UNAVAILABLE", cause); }
  }

  public record Status(Boundary applied, RuntimeException failure, boolean scheduled) {}

  private final PartitionJournal journal;
  private final Permit owner;
  private final Mirror mirror;
  private final Executor executor;
  private final long maxLag;
  private final PartitionSnapshot restored;
  private final Object ioLock = new Object();
  private PartitionSnapshot local;
  private volatile Boundary applied;
  private volatile RuntimeException failure;
  private boolean scheduled;
  private Runnable requested;

  public PartitionProjection(PartitionJournal journal, Permit owner, Checkpoint checkpoint, byte[] bytes,
                             Mirror mirror, Executor executor, long maxLag) {
    if (maxLag < 1) throw new IllegalArgumentException("STATE_LAG_LIMIT_INVALID");
    this.journal = journal;
    this.owner = owner;
    this.mirror = Objects.requireNonNull(mirror);
    this.executor = Objects.requireNonNull(executor);
    this.maxLag = maxLag;

    restored = PartitionSnapshot.restore(journal, owner, checkpoint, bytes);
    local = restored;
    refresh();
  }

  public PartitionJournal journal() { return journal; }
  public Permit owner() { return owner; }
  public PartitionSnapshot restored() { return restored; }

  public synchronized Status status() { return new Status(applied, failure, scheduled); }

  /** 只读本机进度，调度锁内不访问存储。冷接管无法读取 Redis 时按零计，重启不续发额度。 */
  public boolean canAdvance(Boundary head) {
    var error = failure;
    var confirmed = applied;
    long lag = head.commitSeq() - (confirmed == null ? 0 : confirmed.commitSeq());
    return owner.partition().equals(head.partition()) && (error == null || error instanceof Unavailable)
        && lag >= 0 && lag < maxLag;
  }

  /** 仅在日志已经确认后通知。排队失败不改变 Kafka 的提交结论。 */
  public synchronized void committed(Runnable wake) {
    requested = Objects.requireNonNull(wake);
    if (scheduled) return;
    scheduled = true;
    try {
      executor.execute(this::drain);
    } catch (RejectedExecutionException rejected) {
      scheduled = false;
      requested = null;
      failure = rejected;
    }
  }

  private void drain() {
    while (true) {
      Runnable wake;
      synchronized (this) {
        wake = requested;
        if (wake == null) {
          scheduled = false;
          return;
        }
        requested = null;
      }
      synchronize(false);
      // 回调只唤醒当前许可的暂停队列，不占投影锁，不涉及已提交批的重新投递。
      try {
        wake.run();
      } catch (RuntimeException problem) {
        failure = problem;
      }
    }
  }

  /** 宿主在独立 I/O 线程定期及恢复连接后调用。即使没有新提交也核实完整内容。 */
  public void refresh() { synchronize(true); }

  /** 与刷新串行，绝不占用通知锁等待网络。快照只取自已确认历史，Redis 故障不丢失基点。 */
  private void synchronize(boolean verify) {
    synchronized (ioLock) {
      try {
        var head = journal.recoveryHead(owner);
        if (verify || failure != null || applied == null) {
          local = local.advance(journal, head);
          mirror.reconcile(owner, local, () -> journal.recoveryHead(owner));
        } else {
          // 正常路径只搬运已确认的增量，避免每次通知都复制整个分区。
          while (applied.commitSeq() < head.commitSeq()) {
            var batch = PartitionSnapshot.next(journal, applied);
            journal.recoveryHead(owner);
            mirror.append(owner, batch);
            applied = batch.reference().result();
          }
          if (!head.equals(applied)) throw new IllegalStateException("PARTITION_HEAD_MISMATCH");
        }

        journal.recoveryHead(owner);
        applied = head;
        failure = null;
      } catch (RuntimeException problem) {
        failure = problem;
      }
    }
  }

  /** 在独立线程冻结已提交前缀，宿主将清单和正文持久化后才可切换基点。 */
  public PartitionSnapshot checkpoint() {
    synchronized (ioLock) {
      var snapshot = local.advance(journal, journal.recoveryHead(owner));
      journal.recoveryHead(owner);
      local = snapshot;
      return snapshot;
    }
  }
}
