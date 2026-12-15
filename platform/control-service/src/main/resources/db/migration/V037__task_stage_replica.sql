-- 每次放置固定目标 Worker 会话以及预期就绪证据。Unit 归属由 task_unit_assignment 持有。
CREATE TABLE IF NOT EXISTS task_stage_replica (
  operation_id VARCHAR(128) NOT NULL,
  placement_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  replica_id VARCHAR(128) NOT NULL,
  worker_id VARCHAR(128) NOT NULL,
  session_id VARCHAR(128) NOT NULL,
  sdk_digest VARCHAR(71) NOT NULL,
  command_id VARCHAR(128) NOT NULL,
  command_digest VARCHAR(71) NOT NULL,
  layout_digest VARCHAR(71) NOT NULL,
  state VARCHAR(16) NOT NULL,
  PRIMARY KEY (operation_id, placement_id),
  UNIQUE KEY uq_task_stage_replica_identity (operation_id, replica_id),
  KEY ix_task_stage_replica_state (operation_id, stage_id, state),
  CHECK (state IN ('PREPARING','READY','DRAINING','CLOSED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
