-- Apply explicitly to the authorized platform database. Never creates a database or alters other tables.
CREATE TABLE IF NOT EXISTS package_upload (
 operation_id VARCHAR(128) NOT NULL PRIMARY KEY,
 upload_id VARCHAR(128) NOT NULL UNIQUE,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, action VARCHAR(64) NOT NULL, request_id VARCHAR(128) NOT NULL,
 expected_digest VARCHAR(71), expected_size BIGINT,
 phase VARCHAR(32) NOT NULL, attempt_id VARCHAR(128), object_key VARCHAR(512),
 digest VARCHAR(71), byte_size BIGINT, version_id VARCHAR(256), etag VARCHAR(128),
 revision BIGINT NOT NULL, error_code VARCHAR(64),
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_t02_request (space_id,actor_id,action,request_id),
 KEY ix_t02_scope (tenant_id,org_id),
 CHECK (expected_size IS NULL OR expected_size >= 0),
 CHECK (byte_size IS NULL OR byte_size >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS package_material_reference (
 use_id VARCHAR(128) NOT NULL PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 operation_id VARCHAR(128) NOT NULL, actor_id VARCHAR(128) NOT NULL, released BOOLEAN NOT NULL,
 holder_id VARCHAR(128), purpose VARCHAR(64),
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 KEY ix_t02_use (operation_id,released)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS package_operation_audit (
 event_id VARCHAR(128) NOT NULL PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, operation_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128), event_type VARCHAR(64) NOT NULL,
 detail VARCHAR(256) NOT NULL, projected BOOLEAN NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 KEY ix_t02_audit_projection (projected,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
