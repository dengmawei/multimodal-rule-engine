-- Explicit, idempotent environment-failure revalidation; never delete old attempt history.
CREATE TABLE IF NOT EXISTS package_revalidation_request (
 tenant_id VARCHAR(128) NOT NULL,org_id VARCHAR(128) NOT NULL,space_id VARCHAR(128) NOT NULL,
 operation_id VARCHAR(128) NOT NULL,actor_id VARCHAR(128) NOT NULL,request_id VARCHAR(128) NOT NULL,
 previous_attempt_id VARCHAR(128) NOT NULL,expected_generation BIGINT NOT NULL,accepted_generation BIGINT NOT NULL,
 material_use_id VARCHAR(128) NOT NULL,profile_digest VARCHAR(71) NOT NULL,sdk_digest VARCHAR(71) NOT NULL,
 trust_policy_digest VARCHAR(71) NOT NULL,reason VARCHAR(512) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(space_id,actor_id,request_id),UNIQUE KEY uq_t05_revalidation_use(material_use_id),
 UNIQUE KEY uq_t05_revalidation_generation(operation_id,accepted_generation),
 CHECK(expected_generation>=0 AND accepted_generation=expected_generation+1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
