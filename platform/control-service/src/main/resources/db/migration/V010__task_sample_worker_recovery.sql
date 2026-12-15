-- 原 Worker 被围栏后，保留其归属快照、废弃尾部及替代实例的确认前缀。
CREATE TABLE IF NOT EXISTS task_sample_recovery (
  operation_id VARCHAR(128) NOT NULL,
  recovery_id VARCHAR(128) NOT NULL,
  expected_gate_revision BIGINT NOT NULL,
  prior_command_id VARCHAR(128) NOT NULL,
  prior_session_id VARCHAR(128) NOT NULL,
  prior_authority JSON NOT NULL,
  target_command_id VARCHAR(128) NOT NULL,
  target_worker_id VARCHAR(128) NOT NULL,
  target_session_id VARCHAR(128) NOT NULL,
  target_sdk_digest VARCHAR(71) NOT NULL,
  target_command_digest VARCHAR(71) NOT NULL,
  genesis_prefix VARCHAR(71) NOT NULL,
  protected_position INT NOT NULL,
  protected_prefix VARCHAR(71) NOT NULL,
  accepted_position INT NOT NULL,
  state VARCHAR(16) NOT NULL,
  PRIMARY KEY (operation_id,recovery_id),
  UNIQUE KEY uq_task_sample_recovery_command (target_command_id),
  UNIQUE KEY uq_task_sample_recovery_revision (operation_id,expected_gate_revision),
  CHECK (state IN ('FENCED','ACTIVE') AND expected_gate_revision>0),
  CHECK (protected_position BETWEEN 0 AND 256 AND accepted_position BETWEEN protected_position AND 256)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_sample_discarded_frame (
  operation_id VARCHAR(128) NOT NULL,
  recovery_id VARCHAR(128) NOT NULL,
  source_position INT NOT NULL,
  work_digest VARCHAR(71) NOT NULL,
  work_payload MEDIUMTEXT NOT NULL,
  previous_prefix VARCHAR(71) NOT NULL,
  prefix_digest VARCHAR(71) NULL,
  result_payload MEDIUMTEXT NULL,
  state VARCHAR(24) NOT NULL,
  PRIMARY KEY (operation_id,recovery_id,source_position),
  KEY ix_task_sample_discarded_frame_position (operation_id,source_position),
  CHECK (source_position BETWEEN 1 AND 256 AND state IN ('ISSUED','COMMITTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 独立保存 R，已确认帧不可达时可以判定缺失；旧版本按原有效记录初始化一次。
CREATE TABLE IF NOT EXISTS task_sample_confirmed_frontier (
  operation_id VARCHAR(128) NOT NULL,
  source_position INT NOT NULL,
  prefix_digest VARCHAR(71) NOT NULL,
  PRIMARY KEY (operation_id),
  CHECK (source_position BETWEEN 1 AND 256)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

INSERT INTO task_sample_confirmed_frontier (operation_id,source_position,prefix_digest)
SELECT f.operation_id,f.source_position,f.prefix_digest FROM task_sample_frame f JOIN (
  SELECT operation_id,MAX(source_position) AS confirmed_position FROM task_sample_frame
  WHERE state IN ('RECOVERY_CONFIRMED','CAPTURED') GROUP BY operation_id
) m ON m.operation_id=f.operation_id AND m.confirmed_position=f.source_position
LEFT JOIN task_sample_confirmed_frontier prior ON prior.operation_id=f.operation_id
WHERE prior.operation_id IS NULL;

ALTER TABLE task_run_gate DROP CHECK task_run_gate_chk_1,
  ADD CONSTRAINT task_run_gate_chk_1 CHECK (mode IN ('PREPARING','RUNNING','RECOVERING','DRAINING','CLOSED') AND revision>0);
