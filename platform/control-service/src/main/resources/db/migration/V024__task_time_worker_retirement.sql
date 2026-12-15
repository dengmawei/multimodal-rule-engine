-- 执行权已经失效的 Worker 命令仍可能持有加载资源。保留证据以及原运行的引用责任。
CREATE TABLE IF NOT EXISTS task_time_worker_retirement (
  operation_id VARCHAR(128) NOT NULL,
  command_id VARCHAR(128) NOT NULL,
  session_id VARCHAR(128) NOT NULL,
  successor_session_id VARCHAR(128) NOT NULL,
  gate_revision BIGINT NOT NULL,
  released BOOLEAN NOT NULL DEFAULT FALSE,
  PRIMARY KEY (operation_id,command_id),
  KEY idx_time_worker_retirement_release (operation_id,released),
  CHECK (gate_revision > 0 AND session_id <> successor_session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

ALTER TABLE task_run_start DROP CHECK task_run_start_chk_1,
  ADD CONSTRAINT task_run_start_chk_1 CHECK (phase IN
    ('ACCEPTED','PREPARING','PREPARED','ABORTING','ABORTED','STOPPING','STOPPED','COMPLETED','FINISHED_HELD'));
