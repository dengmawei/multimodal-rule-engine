-- 包服务拥有的图引用和关闭门；工作台不能直接写这些表。不依赖额外 REFERENCES 权限。
CREATE TABLE IF NOT EXISTS package_graph_reference_gate (
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 reference_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128) NOT NULL, state VARCHAR(16) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY (space_id, reference_id), CHECK (state IN ('OPEN','CLOSED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS package_graph_reference (
 reference_id VARCHAR(128) NOT NULL, tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL,
 space_id VARCHAR(128) NOT NULL, actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128) NOT NULL,
 request_id VARCHAR(128) NOT NULL, graph_id VARCHAR(128) NOT NULL, digest VARCHAR(71) NOT NULL,
 operator_type VARCHAR(256) NOT NULL, catalog_generation BIGINT NOT NULL,
 catalog_operation_id VARCHAR(128) NOT NULL, source_operation_id VARCHAR(128) NOT NULL,
 validation_attempt_id VARCHAR(128) NOT NULL, material_use_id VARCHAR(128) NOT NULL, state VARCHAR(16) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY (space_id, reference_id), UNIQUE KEY uq_graph_reference_request (space_id,actor_id,request_id),
 UNIQUE KEY uq_graph_reference_material_use (material_use_id), KEY ix_graph_reference_holder (space_id,graph_id,state),
 CHECK (catalog_generation >= 0), CHECK (state IN ('ACTIVE','RELEASED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
