-- 控制面单独拥有任务、启动意图、运行包用途进度及最小审计。
CREATE TABLE IF NOT EXISTS task_run_slot (
  tenant_id VARCHAR(128) NOT NULL,
  org_id VARCHAR(128) NOT NULL,
  space_id VARCHAR(128) NOT NULL,
  task_id VARCHAR(128) NOT NULL,
  graph_id VARCHAR(128) NOT NULL,
  active_run_id VARCHAR(128) NULL,
  PRIMARY KEY (tenant_id, org_id, space_id, task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_run_start (
  operation_id VARCHAR(128) NOT NULL,
  tenant_id VARCHAR(128) NOT NULL,
  org_id VARCHAR(128) NOT NULL,
  space_id VARCHAR(128) NOT NULL,
  actor_id VARCHAR(128) NOT NULL,
  service_actor VARCHAR(128) NOT NULL,
  request_id VARCHAR(128) NOT NULL,
  task_id VARCHAR(128) NOT NULL,
  graph_id VARCHAR(128) NOT NULL,
  graph_revision VARCHAR(20) NOT NULL,
  plan_fingerprint VARCHAR(71) NOT NULL,
  run_id VARCHAR(128) NOT NULL,
  run_scope VARCHAR(128) NOT NULL,
  phase VARCHAR(16) NOT NULL,
  run_spec_fingerprint VARCHAR(71) NULL,
  plan_payload_digest VARCHAR(71) NULL,
  plan_payload MEDIUMTEXT NULL,
  reason VARCHAR(64) NULL,
  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (operation_id),
  UNIQUE KEY uq_task_run_start_request (tenant_id, org_id, space_id, actor_id, request_id),
  UNIQUE KEY uq_task_run_start_run (run_id),
  UNIQUE KEY uq_task_run_start_scope (run_scope),
  CHECK (phase IN ('ACCEPTED','PREPARING','PREPARED','ABORTING','ABORTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_run_package_reference (
  operation_id VARCHAR(128) NOT NULL,
  reference_id VARCHAR(128) NOT NULL,
  request_id VARCHAR(128) NOT NULL,
  digest VARCHAR(71) NOT NULL,
  operator_type VARCHAR(1024) NOT NULL,
  catalog_generation VARCHAR(20) NOT NULL,
  validation_attempt_id VARCHAR(128) NOT NULL,
  state VARCHAR(16) NOT NULL,
  PRIMARY KEY (operation_id, reference_id),
  UNIQUE KEY uq_task_run_package_digest (operation_id, digest),
  UNIQUE KEY uq_task_run_package_request (request_id),
  CHECK (state IN ('PENDING','ACQUIRED','CLOSED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_run_start_audit (
  event_id VARCHAR(128) NOT NULL,
  operation_id VARCHAR(128) NOT NULL,
  tenant_id VARCHAR(128) NOT NULL,
  org_id VARCHAR(128) NOT NULL,
  space_id VARCHAR(128) NOT NULL,
  actor_id VARCHAR(128) NOT NULL,
  service_actor VARCHAR(128) NOT NULL,
  event_type VARCHAR(64) NOT NULL,
  created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (event_id),
  KEY idx_task_run_start_audit_operation (operation_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
