-- 使用原启动事务保护命令和回执，Worker 会话改变时保留历史责任。
CREATE TABLE IF NOT EXISTS task_worker_preparation (
  operation_id VARCHAR(128) NOT NULL,
  command_id VARCHAR(128) NOT NULL,
  worker_id VARCHAR(128) NOT NULL,
  session_id VARCHAR(128) NOT NULL,
  sdk_digest VARCHAR(71) NOT NULL,
  command_digest VARCHAR(71) NOT NULL,
  state VARCHAR(32) NOT NULL,
  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (operation_id),
  UNIQUE KEY uq_worker_prepare_command (command_id),
  CHECK (state IN ('ISSUED','OPERATORS_PREPARED','CLOSED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
