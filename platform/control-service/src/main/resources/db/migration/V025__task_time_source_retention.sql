-- 持续来源登记时固定段大小与保管额度。已有运行不补记录、不改入箱材料或有限位置语义。
CREATE TABLE IF NOT EXISTS task_time_source_retention (
  operation_id VARCHAR(128) NOT NULL,
  segment_size INT NOT NULL,
  max_retained_positions INT NOT NULL,
  PRIMARY KEY (operation_id),
  CHECK (segment_size BETWEEN 1 AND 256 AND max_retained_positions BETWEEN segment_size AND 4096)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 已回收位置是段前缀的证明。接纳摘要保留到最新位置，恢复时复核仍受保管的区间。
CREATE TABLE IF NOT EXISTS task_time_source_lane_retention (
  operation_id VARCHAR(128) NOT NULL,
  lane_id VARCHAR(128) NOT NULL,
  released_through BIGINT NOT NULL,
  released_prefix VARCHAR(71) NOT NULL,
  admitted_prefix VARCHAR(71) NOT NULL,
  PRIMARY KEY (operation_id,lane_id),
  CHECK (released_through >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 运行范围内仅保留有限的规范化设备键摘要，供新键入箱前核对。
CREATE TABLE IF NOT EXISTS task_time_source_key (
  operation_id VARCHAR(128) NOT NULL,
  key_digest VARCHAR(71) NOT NULL,
  PRIMARY KEY (operation_id,key_digest)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 已终结来源的原因计数独立于原始材料生命周期，回收后仍可核对业务质量。
CREATE TABLE IF NOT EXISTS task_time_source_discard_count (
  operation_id VARCHAR(128) NOT NULL,
  reason VARCHAR(64) NOT NULL,
  count BIGINT NOT NULL,
  PRIMARY KEY (operation_id,reason),
  CHECK (count > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
