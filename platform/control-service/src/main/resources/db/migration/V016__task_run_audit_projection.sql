-- 审计事件及其原有时间保持不变。新增字段仅用于可选索引的补投。
ALTER TABLE task_run_start_audit
  ADD COLUMN projection_confirmed_at TIMESTAMP(6) NULL,
  ADD COLUMN projection_retry_after TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  ADD INDEX idx_task_audit_projection_due (projection_confirmed_at, projection_retry_after, created_at, event_id);
