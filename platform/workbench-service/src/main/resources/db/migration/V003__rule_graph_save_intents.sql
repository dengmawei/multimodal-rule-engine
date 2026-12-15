-- 工作台保存责任；与草稿快照共享本地事务，不能跨服务写包引用表。
CREATE TABLE IF NOT EXISTS rule_graph_save_intent (
 operation_id VARCHAR(128) NOT NULL PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128) NOT NULL, save_id VARCHAR(128) NOT NULL,
 graph_id VARCHAR(128) NOT NULL, expected_revision VARCHAR(128) NOT NULL, fingerprint VARCHAR(71) NOT NULL,
 phase VARCHAR(16) NOT NULL, reason VARCHAR(64), title VARCHAR(256) NOT NULL,
 graph_json LONGTEXT NOT NULL, editor_state_json LONGTEXT NOT NULL, analysis_json LONGTEXT NOT NULL,
 analysis_state VARCHAR(16) NOT NULL, deadline_millis BIGINT NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_graph_save_request (space_id,actor_id,save_id),
 KEY ix_graph_save_holder (service_actor,phase,operation_id),
 KEY ix_graph_save_graph (graph_id,operation_id),
 CHECK (phase IN ('PREPARING','COMMITTED','ABORTING','ABORTED')),
 CHECK (JSON_VALID(graph_json)), CHECK (JSON_VALID(editor_state_json)), CHECK (JSON_VALID(analysis_json)),
 CHECK (analysis_state IN ('PARTIAL','INVALID','VALID'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS rule_graph_save_reference (
 operation_id VARCHAR(128) NOT NULL, binding_key VARCHAR(71) NOT NULL,
 reference_id VARCHAR(128) NOT NULL, request_id VARCHAR(128) NOT NULL,
 digest VARCHAR(71) NOT NULL, operator_type VARCHAR(1024) NOT NULL, generation BIGINT NOT NULL,
 ownership VARCHAR(8) NOT NULL, state VARCHAR(16) NOT NULL,
 catalog_operation_id VARCHAR(128), source_operation_id VARCHAR(128), validation_attempt_id VARCHAR(128),
 PRIMARY KEY (operation_id,binding_key), UNIQUE KEY uq_graph_save_reference (operation_id,reference_id),
 KEY ix_graph_save_binding (binding_key,operation_id),
 CHECK (generation >= 0), CHECK (ownership IN ('NEW','REUSED')),
 CHECK (state IN ('PLANNED','ACQUIRED','CLOSED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS rule_graph_save_audit (
 event_id VARCHAR(128) NOT NULL PRIMARY KEY, operation_id VARCHAR(128) NOT NULL,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128) NOT NULL,
 event_type VARCHAR(32) NOT NULL, detail VARCHAR(256),
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 KEY ix_graph_save_audit (operation_id,event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
