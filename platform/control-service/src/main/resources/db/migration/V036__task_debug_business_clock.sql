-- 原运行行锁串行化调试钟、已释放模拟步骤与取消意图。步骤数和大小由不可变夹具限制。
CREATE TABLE IF NOT EXISTS task_debug_business_clock (
  operation_id VARCHAR(128) NOT NULL,
  run_scope VARCHAR(128) NOT NULL,
  fixture_digest VARCHAR(71) NOT NULL,
  clock_millis BIGINT,
  cancelling BOOLEAN NOT NULL DEFAULT FALSE,
  steps MEDIUMTEXT NOT NULL,
  PRIMARY KEY (operation_id),
  UNIQUE KEY uk_debug_clock_scope (run_scope)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
