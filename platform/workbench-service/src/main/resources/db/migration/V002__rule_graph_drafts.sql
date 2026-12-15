-- 工作台拥有的草稿/修订/收据/审计。只能对本平台库显式执行，不由应用启动类自动迁移。
CREATE TABLE IF NOT EXISTS rule_graph (
 graph_id VARCHAR(128) NOT NULL PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 revision VARCHAR(128) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 KEY ix_rule_graph_space (space_id, graph_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS rule_graph_snapshot (
 graph_id VARCHAR(128) NOT NULL, revision VARCHAR(128) NOT NULL,
 title VARCHAR(256) NOT NULL, graph_json LONGTEXT NOT NULL, editor_state_json LONGTEXT NOT NULL,
 analysis_json LONGTEXT NOT NULL, analysis_state VARCHAR(16) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY (graph_id, revision),
 CHECK (analysis_state IN ('PARTIAL','INVALID','VALID')),
 CHECK (JSON_VALID(graph_json)), CHECK (JSON_VALID(editor_state_json)), CHECK (JSON_VALID(analysis_json))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS rule_graph_write (
 operation_id VARCHAR(128) NOT NULL PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128) NOT NULL,
 action VARCHAR(16) NOT NULL, request_id VARCHAR(128) NOT NULL, request_fingerprint VARCHAR(71) NOT NULL,
 graph_id VARCHAR(128) NOT NULL, expected_revision VARCHAR(128), outcome VARCHAR(16) NOT NULL,
 observed_revision VARCHAR(128), result_revision VARCHAR(128),
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_rule_graph_write_request (space_id, actor_id, action, request_id),
 KEY ix_rule_graph_write_graph (graph_id, operation_id),
 CHECK (action IN ('CREATE','SAVE')), CHECK (outcome IN ('PENDING','CREATED','SAVED','CONFLICT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS rule_graph_audit (
 event_id VARCHAR(128) NOT NULL PRIMARY KEY, operation_id VARCHAR(128) NOT NULL,
 graph_id VARCHAR(128) NOT NULL, tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL,
 space_id VARCHAR(128) NOT NULL, actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128) NOT NULL,
 event_type VARCHAR(32) NOT NULL, observed_revision VARCHAR(128), result_revision VARCHAR(128),
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_rule_graph_audit_write (operation_id), KEY ix_rule_graph_audit_graph (graph_id, event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
