-- 切换证据和执行权变更通过同一运行行锁协调。活跃责任唯一，终态操作仍可按原身份查询。
CREATE TABLE IF NOT EXISTS task_unit_migration (
  operation_id VARCHAR(128) NOT NULL,
  migration_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  target_placement_id VARCHAR(128) NOT NULL,
  source_epoch BIGINT NOT NULL,
  source_branch_id VARCHAR(128) NOT NULL,
  source_session_id VARCHAR(128) NOT NULL,
  state VARCHAR(16) NOT NULL,
  copied_evidence TEXT,
  frozen_evidence TEXT,
  frozen_at_millis BIGINT,
  switched_at_millis BIGINT,
  active_unit_id VARCHAR(128) GENERATED ALWAYS AS
    (CASE WHEN state IN ('PRECOPY','FROZEN') THEN unit_id ELSE NULL END) STORED,
  PRIMARY KEY (operation_id, migration_id),
  UNIQUE KEY uq_task_unit_migration_active (operation_id, active_unit_id),
  KEY ix_task_unit_migration_target (operation_id, target_placement_id, state),
  KEY ix_task_unit_migration_frontier (operation_id, unit_id, source_epoch, state),
  CHECK (state IN ('PRECOPY','FROZEN','SWITCHED','CANCELLED') AND source_epoch > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
