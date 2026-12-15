-- Stable preview close intention, not the separate package-removal tombstone policy.
CREATE TABLE IF NOT EXISTS package_preview_close_gate (
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 service_actor VARCHAR(128) NOT NULL, grant_id VARCHAR(128) NOT NULL, state VARCHAR(24) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY (space_id,service_actor,grant_id), CHECK (state IN ('OPEN_ALLOWED','CLOSE_REQUESTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
