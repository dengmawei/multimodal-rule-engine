-- 完整变化来源的最新修订。普通 APPEND 来源无需创建记录。
CREATE TABLE IF NOT EXISTS task_time_source_revision (
  operation_id VARCHAR(128) NOT NULL,
  result_key VARCHAR(128) NOT NULL,
  lane_id VARCHAR(128) NOT NULL,
  revision BIGINT NOT NULL,
  PRIMARY KEY (operation_id,result_key),
  CHECK (revision>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
