package io.gewu.platform.plan;

import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate.Candidate;
import java.util.Objects;

/** Worker 单分区提交会话。宿主先保留交接槽，取得确定答复并应用状态后才能释放原输入。 */
public final class PartitionSubmission {
  private final Permit writer;
  private Boundary applied;
  private Candidate pending;
  private boolean confirmed;

  public PartitionSubmission(Permit writer, Boundary applied) {
    this.writer = Objects.requireNonNull(writer);
    if (!writer.partition().equals(applied.partition())) throw new IllegalArgumentException("PARTITION_MISMATCH");
    this.applied = applied;
  }

  /** 发请求前占槽。发送或查询超时均保留原引用，不允许生成后继。 */
  public synchronized Candidate begin(PartitionUpdate update) {
    if (pending != null) throw new IllegalStateException("PARTITION_QUERY_REQUIRED");
    pending = update.prepare(writer, applied);
    return pending;
  }

  public synchronized Candidate pending() {
    if (pending == null) throw new IllegalStateException("PARTITION_NO_PENDING");
    return pending;
  }

  public synchronized Action resolve(Lookup reply, Authority authority, Input available) {
    var action = pending().frame().resolve(reply, authority, applied, available);
    if (action == Action.RESTORE_COMMITTED) confirmed = true;
    if (action == Action.REDO_ORIGINAL && confirmed) throw new IllegalStateException("PARTITION_ALREADY_COMMITTED");
    return action;
  }

  /** 宿主核实状态已应用且仍获授权。旧持有者可以查证历史，但不能凭历史确认继续。 */
  public synchronized void resume(Authority authority, Boundary restored) {
    if (!confirmed || !pending().frame().reference().equals(restored)
        || !restored.equals(authority.head()) || !writer.equals(authority.current())) {
      throw new IllegalStateException("PARTITION_RESUME_DENIED");
    }

    applied = restored;
    pending = null;
    confirmed = false;
  }
}
