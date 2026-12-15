-- 初始归属、预授权与运行门由同一启动事务裁决。此版本实现 PREPARING 到 CLOSED 的路径。
CREATE TABLE IF NOT EXISTS task_run_gate (
  operation_id VARCHAR(128) NOT NULL,
  run_id VARCHAR(128) NOT NULL,
  run_scope VARCHAR(128) NOT NULL,
  decision_id VARCHAR(128) NOT NULL,
  command_id VARCHAR(128) NOT NULL,
  worker_id VARCHAR(128) NOT NULL,
  session_id VARCHAR(128) NOT NULL,
  layout_digest VARCHAR(71) NOT NULL,
  mode VARCHAR(16) NOT NULL,
  revision BIGINT NOT NULL,
  PRIMARY KEY (operation_id),
  UNIQUE KEY uq_task_run_gate_decision (decision_id),
  UNIQUE KEY uq_task_run_gate_run (run_id),
  CHECK (mode IN ('PREPARING','CLOSED') AND revision>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_unit_assignment (
  operation_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  replica_id VARCHAR(128) NOT NULL,
  worker_id VARCHAR(128) NOT NULL,
  session_id VARCHAR(128) NOT NULL,
  permit_id VARCHAR(128) NOT NULL,
  owner_epoch BIGINT NOT NULL,
  assignment_revision BIGINT NOT NULL,
  commit_branch_id VARCHAR(128) NOT NULL,
  state VARCHAR(16) NOT NULL,
  PRIMARY KEY (operation_id,unit_id),
  UNIQUE KEY uq_task_unit_permit (permit_id),
  UNIQUE KEY uq_task_unit_branch (commit_branch_id),
  KEY ix_task_unit_stage (operation_id,stage_id),
  CHECK (state IN ('ARMED','REVOKED') AND owner_epoch>0 AND assignment_revision>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
