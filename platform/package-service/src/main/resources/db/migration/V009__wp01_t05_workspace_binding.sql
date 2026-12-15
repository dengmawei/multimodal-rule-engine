-- An attempt can bind to one physical workspace incarnation; retained through cleanup.
CREATE TABLE IF NOT EXISTS package_validation_workspace (
 tenant_id VARCHAR(128) NOT NULL,org_id VARCHAR(128) NOT NULL,space_id VARCHAR(128) NOT NULL,
 operation_id VARCHAR(128) NOT NULL,attempt_id VARCHAR(128) NOT NULL,
 host_id VARCHAR(128) NOT NULL,workspace_id VARCHAR(128) NOT NULL,fingerprint VARCHAR(71) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(operation_id,attempt_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
