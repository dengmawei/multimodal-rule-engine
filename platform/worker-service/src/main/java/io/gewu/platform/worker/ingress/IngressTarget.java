package io.gewu.platform.worker.ingress;

import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.worker.commit.PartitionJournal;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.host.PartitionScheduler;
import io.gewu.platform.worker.host.PartitionScheduler.Admission;
import java.util.Optional;

/** 目标分区独立拉取。只有与入口责任逐笔匹配的已提交前缀才能释放待交接项，入队不算确认。 */
public final class IngressTarget {
  public interface Source {
    void requireAccess();
    void requireTarget(Partition target);
    void requireAccepted(PartitionBatch batch);
    Optional<PartitionScheduler.Event> input(Partition target, long position);
  }

  private final Source run;
  private final Permit owner;
  private final PartitionJournal journal;
  private Boundary confirmed;
  private long offered;

  /** 每个目标独占一个从零开始的输入流。接管后丢弃旧内存队尾，按真实提交头查证。 */
  public IngressTarget(IngressRun run, Permit owner, PartitionJournal journal) {
    this((Source) run, owner, journal);
  }

  public IngressTarget(Source run, Permit owner, PartitionJournal journal) {
    this.run = run;
    this.owner = owner;
    this.journal = journal;
    run.requireTarget(owner.partition());
    confirmed = journal.start();
    if (confirmed.nextPosition() != 0 || !confirmed.partition().equals(owner.partition()))
      throw new IllegalArgumentException("INGRESS_TARGET_MISMATCH");
    offered = reconcile().nextPosition();
  }

  /** 仅在该目标的交接线程调用，不能在调度锁内等待提交。定时批也核对前驱，但不消耗来源。 */
  public synchronized Boundary reconcile() {
    run.requireAccess();
    var end = journal.recoveryHead(owner);
    while (confirmed.commitSeq() < end.commitSeq()) {
      var batch = journal.committed(confirmed.commitSeq() + 1);
      if (!confirmed.equals(batch.predecessor())) throw new IllegalStateException("INGRESS_TARGET_GAP");
      run.requireAccepted(batch);
      confirmed = batch.reference().result();
    }
    if (!confirmed.equals(end)) throw new IllegalStateException("INGRESS_TARGET_HEAD_CONFLICT");
    return confirmed;
  }

  /** 按目标单独背压。满载和拒绝均保留队首，宿主对 UNKNOWN 必须先隔离并查证，禁止在旧会话重投。 */
  public synchronized Optional<Admission> offer(PartitionScheduler<?> scheduler) {
    var event = run.input(owner.partition(), offered);
    if (event.isEmpty()) return Optional.empty();

    var result = scheduler.offer(owner, event.get());
    if (result == Admission.ACCEPTED) offered++;
    return Optional.of(result);
  }
}
