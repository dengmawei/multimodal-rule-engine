-- 分析范围在输入登记时固定，迟到和坏值始终保留明确业务终结事实。
CREATE TABLE IF NOT EXISTS task_time_analysis_range (
  operation_id VARCHAR(128) NOT NULL,
  start_millis BIGINT NOT NULL,
  end_millis BIGINT NOT NULL,
  PRIMARY KEY (operation_id),
  CHECK (start_millis < end_millis)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_time_input_discard (
  operation_id VARCHAR(128) NOT NULL,
  delivery_id VARCHAR(128) NOT NULL,
  reason VARCHAR(64) NOT NULL,
  PRIMARY KEY (operation_id,delivery_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
