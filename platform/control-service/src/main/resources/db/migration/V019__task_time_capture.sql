-- 捕获目标幂等保存同一运行内的原效果。帧确认与捕获是独立责任。
CREATE TABLE IF NOT EXISTS task_time_capture (
  operation_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  state_seq BIGINT NOT NULL,
  frame_digest VARCHAR(71) NOT NULL,
  effect_id VARCHAR(128) NOT NULL,
  output_payload MEDIUMTEXT NOT NULL,
  PRIMARY KEY (operation_id,effect_id),
  KEY idx_task_time_capture_frame (operation_id,stage_id,unit_id,state_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
