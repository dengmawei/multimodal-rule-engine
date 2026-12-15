-- 捕获明细可回收，重复捕获仍由每 Unit 的处置前沿裁决。
CREATE TABLE IF NOT EXISTS task_time_capture_release (
  operation_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  released_through BIGINT NOT NULL,
  checkpoint_digest VARCHAR(71) NOT NULL,
  PRIMARY KEY (operation_id,stage_id,unit_id),
  CHECK (released_through > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
