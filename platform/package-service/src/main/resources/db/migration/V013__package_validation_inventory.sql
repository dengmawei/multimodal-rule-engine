-- 每个成功验证代次保存自己的环境与清单摘要；原资源条目仍按不可变包字节共享。
-- 必须由维护入口显式执行，不在应用启动类自动迁移。
CREATE TABLE IF NOT EXISTS package_validation_inventory (
 operation_id VARCHAR(128) NOT NULL, attempt_id VARCHAR(128) NOT NULL,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 digest VARCHAR(71) NOT NULL, profile_id VARCHAR(128) NOT NULL, profile_description VARCHAR(4096) NOT NULL,
 inventory_digest VARCHAR(71) NOT NULL, entry_count INT NOT NULL,
 PRIMARY KEY (operation_id,attempt_id),
 CHECK (entry_count > 0 AND entry_count <= 65536)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 仅回填与原索引摘要一致的真实成功 attempt；不推断失败尝试成功，不覆盖已有代次证据。
INSERT INTO package_validation_inventory
 (operation_id,attempt_id,tenant_id,org_id,space_id,digest,profile_id,profile_description,inventory_digest,entry_count)
SELECT a.operation_id,a.attempt_id,a.tenant_id,a.org_id,a.space_id,i.digest,i.profile_id,i.profile_description,i.inventory_digest,i.entry_count
FROM package_validation_attempt a JOIN package_resource_index i ON a.operation_id=i.operation_id
 AND a.tenant_id=i.tenant_id AND a.org_id=i.org_id AND a.space_id=i.space_id
 AND a.digest=i.digest AND a.inventory_digest=i.inventory_digest
WHERE a.outcome='SUCCEEDED' AND a.manifest_json IS NOT NULL AND a.report_json IS NOT NULL
 AND NOT EXISTS (SELECT 1 FROM package_validation_inventory v WHERE v.operation_id=a.operation_id AND v.attempt_id=a.attempt_id);
