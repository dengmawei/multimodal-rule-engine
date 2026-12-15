-- Explicit platform-only migration. Run by the authorized deployment/test operator, not at app startup.
CREATE TABLE IF NOT EXISTS package_catalog_action (
 operation_id VARCHAR(128) NOT NULL PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128), request_id VARCHAR(128) NOT NULL,
 digest VARCHAR(71) NOT NULL, catalog_operation_id VARCHAR(128) NOT NULL,
 action VARCHAR(32) NOT NULL, expected_generation BIGINT NOT NULL, accepted_generation BIGINT NOT NULL,
 reason VARCHAR(512) NOT NULL, status VARCHAR(32) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_t08_action_request (space_id,actor_id,action,request_id),
 KEY ix_t08_catalog_action (space_id,catalog_operation_id,created_at),
 CHECK (expected_generation>=0), CHECK (accepted_generation>expected_generation),
 CHECK (action IN ('DISABLE')), CHECK (status IN ('SUCCEEDED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
