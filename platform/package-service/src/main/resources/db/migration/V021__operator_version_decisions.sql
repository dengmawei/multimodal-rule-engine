-- 已安装不等于已审核。每次审核只覆盖目录中的一个验证尝试，重新验证后须再次上架。
CREATE TABLE IF NOT EXISTS operator_version_decision (
 decision_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128), request_id VARCHAR(128) NOT NULL,
 operator_type VARCHAR(128) NOT NULL, digest VARCHAR(71) NOT NULL, catalog_generation BIGINT NOT NULL,
 validation_attempt_id VARCHAR(128) NOT NULL, action VARCHAR(16) NOT NULL, reason VARCHAR(512) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_version_decision_request (space_id,actor_id,request_id),
 KEY ix_version_decision_package (space_id,digest,catalog_generation,decision_id),
 KEY ix_version_recommended (space_id,action,operator_type,decision_id),
 CHECK (action IN ('LIST','RECOMMEND','RESTRICT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 图与发布计划共用关闭门和请求去重范围。原记录全部保留 GRAPH 用途。
SET @reference_purpose_upgrade = IF(EXISTS(
  SELECT 1 FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='package_graph_reference' AND column_name='purpose'
), 'SELECT 1', 'ALTER TABLE package_graph_reference ADD COLUMN purpose VARCHAR(16) NOT NULL DEFAULT ''GRAPH''');
PREPARE reference_purpose_upgrade FROM @reference_purpose_upgrade;
EXECUTE reference_purpose_upgrade;
DEALLOCATE PREPARE reference_purpose_upgrade;
