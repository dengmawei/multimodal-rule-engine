package io.gewu.platform.control.persistence;

import io.gewu.platform.control.application.RunAuditProjector.Event;
import io.gewu.platform.control.application.RunAuditProjector.Repository;
import io.gewu.platform.contracts.Identity;
import java.time.Duration;
import java.util.List;

/** 每次确认或延期仅更新投影元数据，原审计字段和运行状态均由原控制事务持有。 */
public final class MyBatisRunAuditProjection implements Repository {
  private final RunStartMapper mapper;
  private final String spaceId;

  public MyBatisRunAuditProjection(RunStartMapper mapper,Identity space) {
    this.mapper=mapper;
    // 同一部署范围同时约束待投选择和两种投影写回，避免在应用层读出其他空间的审计载荷。
    this.spaceId=space==null ? null : space.value();
  }

  @Override public List<Event> pending(int limit) {
    return mapper.pendingRunAudit(limit,spaceId);
  }

  @Override public void confirm(String eventId) {
    mapper.confirmRunAuditProjection(eventId,spaceId);
  }

  @Override public void defer(String eventId, Duration delay) {
    mapper.deferRunAuditProjection(eventId,delay.toMillis()*1_000,spaceId);
  }
}
