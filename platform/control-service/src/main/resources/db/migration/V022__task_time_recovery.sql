-- 接管先持久固定旧权和候选会话；新分支只链接历史帧，不改写原帧字节。
CREATE TABLE IF NOT EXISTS task_time_recovery (
  operation_id VARCHAR(128) NOT NULL,
  recovery_id VARCHAR(128) NOT NULL,
  expected_gate_revision BIGINT NOT NULL,
  basis_payload MEDIUMTEXT NOT NULL,
  state VARCHAR(16) NOT NULL,
  failure VARCHAR(80) NULL,
  PRIMARY KEY (operation_id,recovery_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_time_commit_branch (
  operation_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  branch_id VARCHAR(128) NOT NULL,
  prior_branch_id VARCHAR(128) NOT NULL,
  base_seq BIGINT NOT NULL,
  base_digest VARCHAR(71) NOT NULL,
  owner_epoch BIGINT NOT NULL,
  recovery_id VARCHAR(128) NOT NULL,
  PRIMARY KEY (operation_id,stage_id,unit_id,branch_id),
  UNIQUE KEY uq_time_commit_branch_owner (operation_id,stage_id,unit_id,owner_epoch)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
