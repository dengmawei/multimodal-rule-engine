-- 必须显式迁移；与新版用途门同时部署，旧版本写入进程必须先排空。
-- 不删除历史行，不对旧包自动产生移除操作。
CREATE TABLE IF NOT EXISTS package_removal_operation (
 operation_id VARCHAR(128) NOT NULL PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128), request_id VARCHAR(128) NOT NULL,
 digest VARCHAR(71) NOT NULL, catalog_operation_id VARCHAR(128) NOT NULL, source_operation_id VARCHAR(128) NOT NULL,
 expected_generation BIGINT NOT NULL, accepted_generation BIGINT NOT NULL, reason VARCHAR(512) NOT NULL,
 object_key VARCHAR(512) NOT NULL, version_id VARCHAR(256), etag VARCHAR(256), byte_size BIGINT NOT NULL,
 status VARCHAR(32) NOT NULL, last_error VARCHAR(128),
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_removal_request (space_id,actor_id,request_id),
 UNIQUE KEY uq_removal_catalog (space_id,catalog_operation_id),
 KEY ix_removal_source (space_id,source_operation_id),
 KEY ix_removal_pending (status,updated_at),
 CHECK (status IN ('DRAINING','DELETING','REMOVED')),
 CHECK (expected_generation>=0 AND accepted_generation>expected_generation AND byte_size>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
