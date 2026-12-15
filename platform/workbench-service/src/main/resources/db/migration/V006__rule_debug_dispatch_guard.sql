-- 发送控制请求前先记意图，响应丢失也不能将有执行可能的会话按空会话释放。
ALTER TABLE rule_debug_session
  ADD COLUMN dispatch_started BOOLEAN NOT NULL DEFAULT TRUE,
  ADD COLUMN next_reconcile_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  ADD INDEX ix_rule_debug_reconcile (tenant_id,org_id,space_id,next_reconcile_at,session_id);
-- TRUE 的列默认值保护旧制品和已有行；新制品仅在建立新会话时显式写 FALSE。
