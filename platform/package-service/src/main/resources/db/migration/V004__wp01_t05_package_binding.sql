-- Minimal immutable package identity, not an Artifact publication/version-management subsystem.
CREATE TABLE IF NOT EXISTS operator_package_binding (
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 package_id VARCHAR(128) NOT NULL, package_version VARCHAR(128) NOT NULL,
 digest VARCHAR(71) NOT NULL, operation_id VARCHAR(128) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY (space_id,package_id,package_version),
 UNIQUE KEY uq_t05_binding_operation (operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
