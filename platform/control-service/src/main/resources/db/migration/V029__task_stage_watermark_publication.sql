-- 水位线发布时固定实际达 R 的阶段范围，后创建的 Unit 不改变历史发布证据。
CREATE TABLE IF NOT EXISTS task_stage_watermark_publication (
  operation_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  cause_id VARCHAR(128) NOT NULL,
  evidence_digest VARCHAR(71) NOT NULL,
  watermark_millis BIGINT NOT NULL,
  acknowledged_units INT NOT NULL,
  PRIMARY KEY (operation_id,stage_id,cause_id),
  CHECK (acknowledged_units >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
