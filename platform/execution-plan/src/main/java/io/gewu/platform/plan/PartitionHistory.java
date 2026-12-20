package io.gewu.platform.plan;

import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate.Candidate;

/** 控制面为当前持有者固定的已提交前缀。只有完整回放日志后才能提供此视图。 */
public interface PartitionHistory {
  Boundary head();
  Confirmation confirm(Boundary at);
  Candidate committed(long sequence);
  Authority resume(Boundary applied);

  /** 区间两端均包含。缺口以业务提交序号表示，不能用 Kafka offset 推断。 */
  record Pause(Partition partition, long fromSeq, long toSeq, String reason) {}

  final class Paused extends IllegalStateException {
    private final Pause detail;

    public Paused(Pause detail) {
      super(detail.reason() + " " + detail.partition() + " [" + detail.fromSeq() + "," + detail.toSeq() + "]");
      this.detail = detail;
    }

    public Pause detail() { return detail; }
  }
}
