-- 同一停止边界最多有一个有效声明。取消已关闭的准备责任可释放槽，保留全部历史请求。
CREATE TABLE IF NOT EXISTS task_sample_resume_claim (
  operation_id VARCHAR(128) NOT NULL,
  source_operation_id VARCHAR(128) NOT NULL,
  checkpoint_id VARCHAR(128) NOT NULL,
  material_digest VARCHAR(71) NOT NULL,
  confirmed_position INT NOT NULL,
  confirmed_prefix VARCHAR(71) NOT NULL,
  genesis_prefix VARCHAR(71) NOT NULL,
  sdk_digest VARCHAR(71) NOT NULL,
  state VARCHAR(16) NOT NULL,
  claim_slot TINYINT NULL,
  PRIMARY KEY (operation_id),
  UNIQUE KEY uq_task_sample_resume_claim (source_operation_id,claim_slot),
  CHECK (confirmed_position>=0),
  CHECK ((state IN ('CLAIMED','CONSUMED') AND claim_slot IS NOT NULL AND claim_slot=1) OR
    (state='RELEASED' AND claim_slot IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 开始新运行时锁定本任务的终态历史，索引将裁决限制在当前任务。
SET @task_run_phase_index = IF(EXISTS(
  SELECT 1 FROM information_schema.statistics
  WHERE table_schema=DATABASE() AND table_name='task_run_start' AND index_name='idx_task_run_start_task_phase'
), 'SELECT 1', 'ALTER TABLE task_run_start ADD INDEX idx_task_run_start_task_phase (tenant_id,org_id,space_id,task_id,phase)');
PREPARE task_run_phase_index FROM @task_run_phase_index;
EXECUTE task_run_phase_index;
DEALLOCATE PREPARE task_run_phase_index;
