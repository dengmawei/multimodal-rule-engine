-- Catalog metadata only. No plugin bytes, credentials or host filesystem locations.
CREATE TABLE IF NOT EXISTS package_resource_index (
 operation_id VARCHAR(128) NOT NULL PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL,org_id VARCHAR(128) NOT NULL,space_id VARCHAR(128) NOT NULL,
 digest VARCHAR(71) NOT NULL,profile_id VARCHAR(128) NOT NULL,profile_description VARCHAR(4096) NOT NULL,
 inventory_digest VARCHAR(71) NOT NULL,entry_count INT NOT NULL,
 CHECK (entry_count > 0 AND entry_count <= 65536)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
CREATE TABLE IF NOT EXISTS package_resource_entry (
 operation_id VARCHAR(128) NOT NULL,ordinal_number INT NOT NULL,
 tenant_id VARCHAR(128) NOT NULL,org_id VARCHAR(128) NOT NULL,space_id VARCHAR(128) NOT NULL,
 path_name VARCHAR(1024) NOT NULL,path_digest VARCHAR(71) NOT NULL,
 byte_size BIGINT NOT NULL,digest VARCHAR(71) NOT NULL,
 PRIMARY KEY (operation_id,ordinal_number),UNIQUE KEY uq_t05_resource_path (operation_id,path_digest),
 CHECK (byte_size >= 0),CHECK (ordinal_number >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
