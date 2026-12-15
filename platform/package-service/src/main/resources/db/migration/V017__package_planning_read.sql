-- 规划读责任与原材料用途在同一事务建立和释放。部署前在包服务权威库显式执行。
CREATE TABLE IF NOT EXISTS package_planning_read (
 read_id VARCHAR(128) NOT NULL, tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL,
 space_id VARCHAR(128) NOT NULL, actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128) NOT NULL,
 digest VARCHAR(71) NOT NULL, catalog_generation BIGINT NOT NULL, catalog_operation_id VARCHAR(128) NOT NULL,
 source_operation_id VARCHAR(128) NOT NULL, validation_attempt_id VARCHAR(128) NOT NULL,
 inventory_digest VARCHAR(71) NOT NULL, host_fingerprint VARCHAR(71) NOT NULL,
 process_id BIGINT NOT NULL, process_start VARCHAR(40) NOT NULL, released BOOLEAN NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY (read_id), KEY ix_package_planning_read_owner (host_fingerprint,released,read_id),
 CHECK (catalog_generation >= 0 AND process_id > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
