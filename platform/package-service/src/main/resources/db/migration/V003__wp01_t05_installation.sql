-- Explicit migration in the already authorized platform database; no database creation or unrelated tables.
CREATE TABLE IF NOT EXISTS operator_package_catalog (
 operation_id VARCHAR(128) NOT NULL PRIMARY KEY,
 source_operation_id VARCHAR(128) NOT NULL, upload_id VARCHAR(128) NOT NULL,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, digest VARCHAR(71) NOT NULL, state VARCHAR(32) NOT NULL,
 attempt_id VARCHAR(128), owner_host_id VARCHAR(128),
 profile_digest VARCHAR(71) NOT NULL, sdk_digest VARCHAR(71) NOT NULL, trust_policy_digest VARCHAR(71) NOT NULL,
 material_use_id VARCHAR(128) NOT NULL, catalog_use_id VARCHAR(128),
 revision BIGINT NOT NULL, catalog_generation BIGINT NOT NULL,
 report_json MEDIUMTEXT, manifest_json MEDIUMTEXT, error_code VARCHAR(64),
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_t05_scope_digest (space_id,digest),
 UNIQUE KEY uq_t05_material_use (material_use_id),
 KEY ix_t05_owner (owner_host_id,state),
 CHECK (revision >= 0), CHECK (catalog_generation >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS package_install_request (
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, request_id VARCHAR(128) NOT NULL,
 source_operation_id VARCHAR(128) NOT NULL, digest VARCHAR(71) NOT NULL, operation_id VARCHAR(128) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY (space_id,actor_id,request_id), KEY ix_t05_operation (operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
