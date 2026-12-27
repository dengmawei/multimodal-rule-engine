package io.gewu.platform.worker.commit;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.PartitionCommit.Boundary;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.worker.commit.PartitionJournal.Entry;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** 调度测试专用。沿用真实前驱、写权、查证逻辑，存储与控制授权由测试提供。 */
public final class InMemoryJournal implements PartitionJournal.Log {
  private final List<Entry> entries = new ArrayList<>();
  public Consumer<PartitionBatch> before = batch -> {};
  public Consumer<PartitionBatch> after = batch -> {};

  public PartitionJournal open(Boundary start, Identity version, Permit permit) {
    return open(start, version, permit, new JournalSamples.Access());
  }

  public PartitionJournal open(Boundary start, Identity version, Permit permit, PartitionJournal.Access access) {
    return new PartitionJournal(start, version, permit, access, this);
  }

  @Override public void fenceAndReplay(Consumer<Entry> reader) { entries.forEach(reader); }

  @Override public void append(Entry entry, Runnable check) {
    if (entry.batch() != null) before.accept(entry.batch());
    check.run();
    entries.add(entry);
    if (entry.batch() != null) after.accept(entry.batch());
  }

  @Override public void appendAll(List<Entry> group, Runnable check) {
    check.run();
    entries.addAll(group);
  }

  @Override public void close() {}
}
