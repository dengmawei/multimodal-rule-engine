-- 有界终结使用已可靠接纳的数据及进度时间最大值，和来源顺序在同一事务记录。
CREATE TABLE IF NOT EXISTS task_time_input_observation (
  operation_id VARCHAR(128) NOT NULL,
  observed_millis BIGINT NOT NULL,
  PRIMARY KEY (operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
