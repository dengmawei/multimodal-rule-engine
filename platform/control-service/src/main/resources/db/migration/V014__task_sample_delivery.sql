-- 交付归属随逻辑运行范围保留，停止、重新执行和用户确认不会覆盖同一效果身份。
CREATE TABLE IF NOT EXISTS task_sample_delivery_binding (
  run_scope VARCHAR(128) NOT NULL,
  run_spec_fingerprint VARCHAR(71) NOT NULL,
  target_id VARCHAR(128) NOT NULL,
  target_digest VARCHAR(71) NOT NULL,
  PRIMARY KEY (run_scope)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_sample_delivery (
  run_scope VARCHAR(128) NOT NULL,
  effect_id VARCHAR(128) NOT NULL,
  origin_operation_id VARCHAR(128) NOT NULL,
  source_position INT NOT NULL,
  output_position INT NOT NULL,
  payload_digest VARCHAR(71) NOT NULL,
  state VARCHAR(20) NOT NULL,
  attempt_id VARCHAR(128) NULL,
  attempt_count INT NOT NULL DEFAULT 0,
  receipt_id VARCHAR(128) NULL,
  PRIMARY KEY (run_scope,effect_id),
  UNIQUE KEY uq_task_sample_delivery_position (run_scope,source_position,output_position),
  CHECK (source_position BETWEEN 1 AND 256 AND output_position BETWEEN 1 AND 32),
  CHECK ((state='PENDING' AND attempt_count=0 AND attempt_id IS NULL AND receipt_id IS NULL) OR
    (state='UNKNOWN' AND attempt_count>0 AND attempt_id IS NOT NULL AND receipt_id IS NULL) OR
    (state='ACKNOWLEDGED' AND attempt_count>0 AND attempt_id IS NOT NULL AND receipt_id IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
