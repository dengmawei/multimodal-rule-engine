-- 检查点保护独立于运行引用。恢复证据与材料用途一起进入移除排空范围。
CREATE TABLE IF NOT EXISTS package_recovery_reference (
  reference_id VARCHAR(128) NOT NULL,
  tenant_id VARCHAR(128) NOT NULL,
  org_id VARCHAR(128) NOT NULL,
  space_id VARCHAR(128) NOT NULL,
  actor_id VARCHAR(128) NOT NULL,
  service_actor VARCHAR(128) NOT NULL,
  checkpoint_id VARCHAR(128) NOT NULL,
  parent_reference_id VARCHAR(128) NOT NULL,
  run_id VARCHAR(128) NOT NULL,
  run_spec_fingerprint VARCHAR(71) NOT NULL,
  digest VARCHAR(71) NOT NULL,
  operator_type VARCHAR(1024) NOT NULL,
  catalog_generation BIGINT NOT NULL,
  source_operation_id VARCHAR(128) NOT NULL,
  validation_attempt_id VARCHAR(128) NOT NULL,
  material_use_id VARCHAR(128) NOT NULL,
  state VARCHAR(16) NOT NULL,
  PRIMARY KEY (tenant_id,org_id,space_id,reference_id),
  UNIQUE KEY uq_package_recovery_checkpoint_parent (tenant_id,org_id,space_id,checkpoint_id,parent_reference_id),
  CHECK (state IN ('ACTIVE','RELEASED') AND catalog_generation>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
