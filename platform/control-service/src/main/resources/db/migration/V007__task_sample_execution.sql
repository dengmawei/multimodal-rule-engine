-- 保留原约束名称，授权开发库重复应用时仍能校验和更新模式集合。
ALTER TABLE task_run_gate DROP CHECK task_run_gate_chk_1,
  ADD CONSTRAINT task_run_gate_chk_1 CHECK (mode IN ('PREPARING','RUNNING','CLOSED') AND revision>0);

CREATE TABLE IF NOT EXISTS task_sample_execution (
  operation_id VARCHAR(128) NOT NULL,
  gate_decision_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  sink_unit_id VARCHAR(128) NOT NULL,
  sink_profile VARCHAR(128) NOT NULL,
  sink_digest VARCHAR(71) NOT NULL,
  output_exchange_id VARCHAR(128) NOT NULL,
  PRIMARY KEY (operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_sample_frame (
  operation_id VARCHAR(128) NOT NULL,
  source_position INT NOT NULL,
  work_digest VARCHAR(71) NOT NULL,
  work_payload MEDIUMTEXT NOT NULL,
  previous_prefix VARCHAR(71) NOT NULL,
  prefix_digest VARCHAR(71) NULL,
  result_payload MEDIUMTEXT NULL,
  state VARCHAR(24) NOT NULL,
  PRIMARY KEY (operation_id,source_position),
  CHECK (source_position BETWEEN 1 AND 256),
  CHECK ((state='ISSUED' AND prefix_digest IS NULL AND result_payload IS NULL)
    OR (state IN ('COMMITTED','RECOVERY_CONFIRMED','CAPTURED') AND prefix_digest IS NOT NULL AND result_payload IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_sample_capture_effect (
  operation_id VARCHAR(128) NOT NULL,
  source_position INT NOT NULL,
  output_position INT NOT NULL,
  event_id VARCHAR(128) NOT NULL,
  effect_id VARCHAR(128) NOT NULL,
  event_digest VARCHAR(71) NOT NULL,
  event_payload MEDIUMTEXT NOT NULL,
  PRIMARY KEY (operation_id,source_position,output_position),
  UNIQUE KEY uq_task_sample_capture_effect (operation_id,effect_id),
  CHECK (source_position BETWEEN 1 AND 256 AND output_position BETWEEN 1 AND 32)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
