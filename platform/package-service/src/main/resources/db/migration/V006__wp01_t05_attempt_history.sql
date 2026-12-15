-- Retain old verification bindings and final reports independently of the current catalog projection.
CREATE TABLE IF NOT EXISTS package_validation_attempt (
 operation_id VARCHAR(128) NOT NULL,attempt_id VARCHAR(128) NOT NULL,
 tenant_id VARCHAR(128) NOT NULL,org_id VARCHAR(128) NOT NULL,space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL,host_id VARCHAR(128) NOT NULL,workspace_id VARCHAR(128) NOT NULL,directory_key VARCHAR(72) NOT NULL,
 digest VARCHAR(71) NOT NULL,profile_digest VARCHAR(71) NOT NULL,sdk_digest VARCHAR(71) NOT NULL,trust_policy_digest VARCHAR(71) NOT NULL,
 material_use_id VARCHAR(128) NOT NULL,phase VARCHAR(32) NOT NULL,outcome VARCHAR(32) NOT NULL,
 report_json MEDIUMTEXT,manifest_json MEDIUMTEXT,inventory_digest VARCHAR(71),error_code VARCHAR(64),resources_released BOOLEAN NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(operation_id,attempt_id),UNIQUE KEY uq_t05_attempt_directory(host_id,workspace_id,directory_key),
 UNIQUE KEY uq_t05_attempt_use(material_use_id),KEY ix_t05_attempt_host(host_id,phase)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
