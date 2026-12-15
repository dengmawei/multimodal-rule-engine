-- Only platform-owned tables in the approved database. No automatic application startup DDL.
CREATE TABLE IF NOT EXISTS package_preview_grant (
 grant_id VARCHAR(128) NOT NULL PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128) NOT NULL,
 request_id VARCHAR(128) NOT NULL, session_id VARCHAR(128) NOT NULL, page_instance_id VARCHAR(128) NOT NULL,
 operation_id VARCHAR(128) NOT NULL, source_operation_id VARCHAR(128) NOT NULL,
 digest VARCHAR(71) NOT NULL, catalog_generation BIGINT NOT NULL,
 material_use_id VARCHAR(128) NOT NULL, token_hash VARCHAR(71) NOT NULL,
 expires_at_millis BIGINT NOT NULL, read_only BOOLEAN NOT NULL, state VARCHAR(16) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_t06_preview_request (space_id,actor_id,request_id),
 UNIQUE KEY uq_t06_preview_use (material_use_id),
 KEY ix_t06_preview_expiry (state,expires_at_millis),
 KEY ix_t06_preview_catalog (space_id,digest,state),
 CHECK (catalog_generation >= 0), CHECK (expires_at_millis > 0),
 CHECK (state IN ('ACTIVE','REVOKED','RELEASED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS package_resource_read (
 read_id VARCHAR(128) NOT NULL PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 grant_id VARCHAR(128) NOT NULL, material_use_id VARCHAR(128) NOT NULL,
 host_fingerprint VARCHAR(71) NOT NULL, process_id BIGINT NOT NULL, process_start VARCHAR(40) NOT NULL,
 state VARCHAR(16) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_t06_read_use (material_use_id), KEY ix_t06_grant_reads (space_id,grant_id,state),
 CHECK (process_id > 0), CHECK (state IN ('READING','ENDED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
