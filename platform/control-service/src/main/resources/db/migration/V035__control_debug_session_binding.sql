-- 调试夹具和宿主归属在创建运行前持久化。业务钟与租约、鉴权的实际时钟相互独立。
CREATE TABLE IF NOT EXISTS control_debug_session_binding (
  session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  tenant_id VARCHAR(128) NOT NULL,
  org_id VARCHAR(128) NOT NULL,
  space_id VARCHAR(128) NOT NULL,
  actor_id VARCHAR(128) NOT NULL,
  request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  task_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  fixture_digest VARCHAR(71) NOT NULL,
  binding_json TEXT NOT NULL,
  fixture_json MEDIUMTEXT NOT NULL,
  status_json TEXT NOT NULL,
  pending_confirmation TEXT NULL,
  cancel_requested BOOLEAN NOT NULL DEFAULT FALSE,
  PRIMARY KEY (session_id),
  UNIQUE KEY uk_debug_run_request (request_id),
  UNIQUE KEY uk_debug_run_task (task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 空命令为该会话的串行执行锁。原命令保存版本、类型和不可变回执，支持丢包后的独立查回。
CREATE TABLE IF NOT EXISTS control_debug_command_receipt (
  session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  command_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  expected_version BIGINT NOT NULL,
  command_kind VARCHAR(16) NOT NULL,
  status_json TEXT NULL,
  PRIMARY KEY (session_id, command_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 期限使用控制库的真实时钟。到期后关闭新责任；原帧、保管及释放决定仍沿正式协议处理。
CREATE TABLE IF NOT EXISTS control_debug_session_deadline (
  session_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  expires_at_millis BIGINT NOT NULL,
  retry_at_millis BIGINT NOT NULL DEFAULT 0,
  released BOOLEAN NOT NULL DEFAULT FALSE,
  PRIMARY KEY(session_id),
  UNIQUE KEY uk_debug_deadline_request(request_id),
  KEY idx_debug_deadline_due(released,retry_at_millis,expires_at_millis)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 初版已登记期限的联验库可原位升级，旧材料没有可信清退组时保留手工查回。
SET @debug_retirement_upgrade = IF(EXISTS(
  SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
    AND table_name='control_debug_session_deadline' AND column_name='retirement_group'
), 'SELECT 1', 'ALTER TABLE control_debug_session_deadline ADD retirement_group VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL, ADD INDEX idx_debug_retirement_group(retirement_group,released,retry_at_millis,expires_at_millis)');
PREPARE debug_retirement_upgrade FROM @debug_retirement_upgrade;
EXECUTE debug_retirement_upgrade;
DEALLOCATE PREPARE debug_retirement_upgrade;
