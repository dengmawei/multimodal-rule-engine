-- 有界时间结果外部交付依赖原操作、恢复后捕获的帧和固定目标。
CREATE TABLE IF NOT EXISTS task_time_delivery_binding (
  operation_id VARCHAR(128) NOT NULL,
  run_scope VARCHAR(128) NOT NULL,
  run_spec_fingerprint VARCHAR(71) NOT NULL,
  target_id VARCHAR(128) NOT NULL,
  target_digest VARCHAR(71) NOT NULL,
  PRIMARY KEY (operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_time_delivery_effect (
  enqueue_seq BIGINT NOT NULL AUTO_INCREMENT,
  operation_id VARCHAR(128) NOT NULL,
  effect_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  state_seq BIGINT NOT NULL,
  frame_digest VARCHAR(71) NOT NULL,
  payload_digest VARCHAR(71) NOT NULL,
  state VARCHAR(20) NOT NULL,
  attempt_id VARCHAR(128) NULL,
  attempt_count INT NOT NULL,
  lease_until_millis BIGINT NOT NULL,
  receipt_id VARCHAR(128) NULL,
  PRIMARY KEY (operation_id,effect_id),
  UNIQUE KEY uq_task_time_delivery_enqueue (enqueue_seq),
  KEY idx_task_time_delivery_first (operation_id,enqueue_seq),
  CHECK (state_seq > 0),
  CHECK ((state='PENDING' AND attempt_count=0 AND attempt_id IS NULL AND receipt_id IS NULL AND lease_until_millis=0) OR
    (state='UNKNOWN' AND attempt_count>0 AND attempt_id IS NOT NULL AND receipt_id IS NULL AND lease_until_millis>0) OR
    (state IN ('TARGET_OBSERVED','ACKNOWLEDGED') AND attempt_count>0 AND attempt_id IS NOT NULL
      AND receipt_id IS NOT NULL AND lease_until_millis=0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
