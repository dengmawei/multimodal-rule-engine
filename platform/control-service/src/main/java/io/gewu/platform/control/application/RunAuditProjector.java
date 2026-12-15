package io.gewu.platform.control.application;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** 后台补投已经提交的运行审计事实。网络调用在存储操作之间，业务事务不等待投影。 */
public final class RunAuditProjector {
  public record Event(String eventId, String operationId, String tenantId, String orgId, String spaceId,
      String actorId, String serviceActor, String eventType, Instant createdAt) {}

  public interface Repository {
    List<Event> pending(int limit);
    void confirm(String eventId);
    void defer(String eventId, Duration delay);
  }

  @FunctionalInterface
  public interface Target {
    boolean confirmDelivery(Event event);
  }

  public record Result(int confirmed, int deferred) {}

  private final Repository repository;
  private final Target target;
  private final int limit;
  private final Duration retryDelay;

  public RunAuditProjector(Repository repository, Target target, int limit, Duration retryDelay) {
    if (limit<1 || limit>64) throw new IllegalArgumentException("AUDIT_PROJECTION_BATCH_RANGE");
    if (retryDelay.toMillis()<100 || retryDelay.toMillis()>3_600_000)
      throw new IllegalArgumentException("AUDIT_PROJECTION_RETRY_RANGE");
    this.repository=repository;
    this.target=target;
    this.limit=limit;
    this.retryDelay=retryDelay;
  }

  public Result deliver() {
    int confirmed=0;
    int deferred=0;
    for (var event : repository.pending(limit)) {
      if (Thread.currentThread().isInterrupted()) break;
      boolean acknowledged=target.confirmDelivery(event);
      if (Thread.currentThread().isInterrupted()) break;
      if (acknowledged) {
        // 远端按原 eventId 原子接收。本地确认失败时，下次仍按同一事件补投。
        repository.confirm(event.eventId());
        confirmed++;
      } else {
        // 延迟未确认事件，允许本批后续项及已到期的其他批次继续投影。
        repository.defer(event.eventId(),retryDelay);
        deferred++;
      }
    }
    return new Result(confirmed,deferred);
  }
}
