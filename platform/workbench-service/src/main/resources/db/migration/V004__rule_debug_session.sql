-- 工作台持有固定样本和会话责任。已受理的请求可在浏览器或工作台重启后原位查询。
CREATE TABLE IF NOT EXISTS rule_debug_session (
  session_id VARCHAR(128) NOT NULL PRIMARY KEY,
  tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
  actor_id VARCHAR(128) NOT NULL, request_id VARCHAR(128) NOT NULL,
  graph_id VARCHAR(128) NOT NULL, graph_revision VARCHAR(128) NOT NULL,
  snapshot_digest VARCHAR(71) NOT NULL, plan_fingerprint VARCHAR(71) NOT NULL,
  spec_digest VARCHAR(71) NOT NULL, fixture_digest VARCHAR(71) NOT NULL,
  spec_json MEDIUMTEXT NOT NULL,
  phase VARCHAR(32) NOT NULL, driver_cursor INT UNSIGNED NOT NULL DEFAULT 0,
  control_version BIGINT NOT NULL DEFAULT 0, wait_reason VARCHAR(128),
  release_state VARCHAR(64) NOT NULL DEFAULT 'NOT_ACQUIRED', clock_millis BIGINT,
  operation_id VARCHAR(128), run_scope VARCHAR(128),
  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  UNIQUE KEY uq_rule_debug_request (tenant_id,org_id,space_id,actor_id,request_id),
  KEY ix_rule_debug_owner (space_id,actor_id,phase,session_id),
  KEY ix_rule_debug_active (tenant_id,org_id,space_id,phase),
  CHECK (JSON_VALID(spec_json))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 配额行用于串行化同空间的创建请求；终态会话仍可按原身份查历史结果。
CREATE TABLE IF NOT EXISTS rule_debug_space_budget (
  tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
  PRIMARY KEY (tenant_id,org_id,space_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
