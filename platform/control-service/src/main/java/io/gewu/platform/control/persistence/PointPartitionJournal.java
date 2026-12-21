package io.gewu.platform.control.persistence;

import static java.nio.charset.StandardCharsets.UTF_8;
import io.gewu.platform.control.application.PartitionCoordinator.*;
import io.gewu.platform.control.domain.PointRule.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.util.function.Consumer;
import org.springframework.transaction.support.TransactionTemplate;

/** 单机部署的分区日志。规则行锁先于追加，恢复只接受连续前缀，旧控制修订的候选不能跨暂停提交。 */
public final class PointPartitionJournal implements Journal {
  private final PointRuleMapper db;
  private final TransactionTemplate tx;
  private final State state;
  private final String journal;
  private long number;

  public PointPartitionJournal(PointRuleMapper db, TransactionTemplate tx, State state) {
    this(db, tx, state, state.run().owner());
  }

  public PointPartitionJournal(PointRuleMapper db, TransactionTemplate tx, State state, String journal) {
    this.journal = journal;
    this.db = db;
    this.tx = tx;
    this.state = state;
  }

  @Override public void recover(Consumer<Entry> reader) {
    while (true) {
      var page = db.entries(journal, number);
      for (String body : page) {
        reader.accept(WorkerPreparationCodec.read(body.getBytes(UTF_8), Entry.class));
        number++;
      }
      if (page.size() < 128) break;
    }
  }

  @Override public void append(Entry entry, Runnable beforeCommit) {
    String body = WorkerPreparationCodec.write(entry);
    tx.executeWithoutResult(transaction -> {
      // 新许可只在启动或恢复的外层控制事务内写入，此时新控制修订尚未替换旧值。
      long revision = db.lock(state.scope().space(), state.graph());
      long expected = entry.grant() == null ? state.revision() : state.revision() - 1;
      if (revision != expected || state.status() != Status.RUNNING) {
        throw new IllegalStateException("PARTITION_FENCED");
      }
      // 封存日志仅允许按原帧结算交付，任何计算和新许可都必须落在当前版本。
      if (!journal.equals(state.run().owner()) && entry.delivery() == null) {
        throw new IllegalStateException("SEGMENT_SEALED");
      }
      db.append(journal, number + 1, body);
      beforeCommit.run();
    });
    number++;
  }

  @Override public void close() {}
}
