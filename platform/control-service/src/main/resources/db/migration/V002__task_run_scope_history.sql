-- 显式续跑会创建新运行，但历史运行和续跑共享逻辑状态范围。
SET @task_run_scope_upgrade = IF(EXISTS(
  SELECT 1 FROM information_schema.statistics
  WHERE table_schema=DATABASE() AND table_name='task_run_start' AND index_name='uq_task_run_start_scope'
), 'ALTER TABLE task_run_start DROP INDEX uq_task_run_start_scope, ADD INDEX idx_task_run_start_scope (run_scope)',
   'SELECT 1');
PREPARE task_run_scope_upgrade FROM @task_run_scope_upgrade;
EXECUTE task_run_scope_upgrade;
DEALLOCATE PREPARE task_run_scope_upgrade;
