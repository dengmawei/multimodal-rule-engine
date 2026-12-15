-- 同一父事务写入边上的终结信封和此证据。普通水位线保持原字段及含义。
CREATE TABLE IF NOT EXISTS task_stage_terminal_publication (
  operation_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  exchange_id VARCHAR(128) NOT NULL,
  cause_id VARCHAR(128) NOT NULL,
  evidence_digest VARCHAR(71) NOT NULL,
  delivery_id VARCHAR(128) NOT NULL,
  analysis_end_millis BIGINT NOT NULL,
  publication_millis BIGINT NOT NULL,
  target_millis BIGINT NOT NULL,
  acknowledged_units INT NOT NULL,
  PRIMARY KEY (operation_id,exchange_id),
  CHECK (acknowledged_units >= 0),
  CHECK (analysis_end_millis <= publication_millis AND publication_millis <= target_millis)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
