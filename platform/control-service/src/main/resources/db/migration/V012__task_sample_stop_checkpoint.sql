-- 停止帧与恢复用途身份先固定，再等待包服务回执。停止后的放弃操作另行结算。这些记录不重写原输入和输出。
CREATE TABLE IF NOT EXISTS task_sample_checkpoint (
  operation_id VARCHAR(128) NOT NULL,
  checkpoint_id VARCHAR(128) NOT NULL,
  manifest_digest VARCHAR(71) NOT NULL,
  manifest_records INT NOT NULL,
  accepted_position INT NOT NULL,
  confirmed_prefix VARCHAR(71) NOT NULL,
  genesis_prefix VARCHAR(71) NOT NULL,
  sdk_digest VARCHAR(71) NOT NULL,
  material_digest VARCHAR(71) NOT NULL,
  material_payload MEDIUMTEXT NOT NULL,
  phase VARCHAR(16) NOT NULL,
  PRIMARY KEY (operation_id),
  UNIQUE KEY uq_task_sample_checkpoint (checkpoint_id),
  CHECK (manifest_records BETWEEN 1 AND 256 AND accepted_position BETWEEN 0 AND manifest_records),
  CHECK (phase IN ('PREPARING','READY','DISCARDING','DISCARDED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_sample_checkpoint_reference (
  operation_id VARCHAR(128) NOT NULL,
  reference_id VARCHAR(128) NOT NULL,
  parent_reference_id VARCHAR(128) NOT NULL,
  digest VARCHAR(71) NOT NULL,
  operator_type VARCHAR(1024) NOT NULL,
  catalog_generation VARCHAR(128) NOT NULL,
  validation_attempt_id VARCHAR(128) NOT NULL,
  source_operation_id VARCHAR(128) NULL,
  state VARCHAR(16) NOT NULL,
  PRIMARY KEY (operation_id,reference_id),
  UNIQUE KEY uq_task_sample_checkpoint_parent (operation_id,parent_reference_id),
  CHECK ((state='PENDING' AND source_operation_id IS NULL) OR
    (state IN ('ACQUIRED','RELEASED') AND source_operation_id IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
