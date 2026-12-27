-- 工作台独占，同一授权主体的请求与试算原报告一一对应。只保存脱敏样本的时序及隔离输出。
CREATE TABLE IF NOT EXISTS rule_isolated_trial (
  tenant_id VARCHAR(128) NOT NULL,
  org_id VARCHAR(128) NOT NULL,
  space_id VARCHAR(128) NOT NULL,
  actor_id VARCHAR(128) NOT NULL,
  request_id VARCHAR(128) NOT NULL,
  report_id CHAR(36) NOT NULL PRIMARY KEY,
  evidence LONGTEXT NOT NULL,
  recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  UNIQUE KEY uq_isolated_trial_request (tenant_id,org_id,space_id,actor_id,request_id),
  CHECK (JSON_VALID(evidence))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
