-- Workbench-owned records only. No shared writes to package-service tables.
CREATE TABLE IF NOT EXISTS workbench_preview_session (
 session_id VARCHAR(128) NOT NULL PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128) NOT NULL, request_id VARCHAR(128) NOT NULL,
 grant_id VARCHAR(128) NOT NULL, page_instance_id VARCHAR(128) NOT NULL, node_id VARCHAR(128) NOT NULL,
 digest VARCHAR(71) NOT NULL, catalog_generation BIGINT NOT NULL, deadline_millis BIGINT NOT NULL,
 read_only BOOLEAN NOT NULL, phase VARCHAR(16) NOT NULL, revision BIGINT NOT NULL,
 close_reason VARCHAR(64), error_code VARCHAR(64),
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_t06_workbench_request (space_id,actor_id,request_id), UNIQUE KEY uq_t06_workbench_grant (grant_id),
 KEY ix_t06_workbench_close (service_actor,phase,deadline_millis),
 CHECK (revision >= 0), CHECK (catalog_generation >= 0), CHECK (deadline_millis > 0),
 CHECK (phase IN ('PREPARING','ACTIVE','CLOSING','CLOSED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS workbench_operation_audit (
 event_id VARCHAR(128) NOT NULL PRIMARY KEY, session_id VARCHAR(128) NOT NULL,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128) NOT NULL, event_type VARCHAR(64) NOT NULL, phase VARCHAR(16) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6), KEY ix_t06_workbench_audit_session (session_id,event_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
