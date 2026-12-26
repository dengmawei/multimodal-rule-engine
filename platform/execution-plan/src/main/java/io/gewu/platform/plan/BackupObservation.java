package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import java.util.Objects;

/** 固定备份宿主的只读回执。提交时间只代表本会话最后一次已确认的批次。 */
public record BackupObservation(Query query, State state, long observedAt, Long committedAt) {
  public enum State { DISABLED, ENABLED, RETRYING, CONFLICT }

  public record Query(String workerId, String spaceId, String sourceInstanceId) {
    public Query {
      new Identity(workerId);
      new Identity(spaceId);
      new Identity(sourceInstanceId);
    }
  }

  public BackupObservation {
    Objects.requireNonNull(query);
    Objects.requireNonNull(state);
    if (observedAt <= 0 || committedAt != null && (state == State.DISABLED
        || committedAt <= 0 || committedAt > observedAt)) throw new IllegalArgumentException("INVALID_BACKUP_TIME");
  }
}
