-- Cancellation targets one installation cycle; retained intents never cancel a later revalidation.
CREATE TABLE IF NOT EXISTS package_validation_cancellation (
 tenant_id VARCHAR(128) NOT NULL,org_id VARCHAR(128) NOT NULL,space_id VARCHAR(128) NOT NULL,
 operation_id VARCHAR(128) NOT NULL,material_use_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL,request_id VARCHAR(128) NOT NULL,expected_generation BIGINT NOT NULL,
 reason VARCHAR(512) NOT NULL,created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(space_id,actor_id,request_id),KEY ix_t05_cancel_cycle(operation_id,material_use_id),
 CHECK(expected_generation>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
