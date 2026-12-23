-- 每个物理来源独立串行发布完整候选。预览只更换候选，确认才推进点身份及本地登记。
CREATE TABLE asset_source_preview (
  space_id VARCHAR(128) NOT NULL,
  source_instance_id VARCHAR(128) NOT NULL,
  snapshot_version VARCHAR(128) NOT NULL,
  import_method VARCHAR(16) NOT NULL,
  declaration MEDIUMTEXT CHARACTER SET utf8mb4 NOT NULL,
  catalog_pages MEDIUMTEXT CHARACTER SET utf8mb4 NOT NULL,
  confirmed BOOLEAN NOT NULL DEFAULT FALSE,
  PRIMARY KEY (space_id, source_instance_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

-- 已确认身份跨流修订保留。来源缺项不释放点码和路径，也不改业务绑定。
CREATE TABLE asset_source_point (
  space_id VARCHAR(128) NOT NULL,
  source_instance_id VARCHAR(128) NOT NULL,
  device_id VARCHAR(128) NOT NULL,
  point_code VARCHAR(128) NOT NULL,
  field_path VARCHAR(139) NOT NULL,
  value_type VARCHAR(16) NOT NULL,
  unit VARCHAR(1024) CHARACTER SET utf8mb4 NOT NULL,
  device_name VARCHAR(1024) CHARACTER SET utf8mb4 NOT NULL,
  point_name VARCHAR(1024) CHARACTER SET utf8mb4 NOT NULL,
  PRIMARY KEY (space_id, source_instance_id, device_id, point_code),
  UNIQUE KEY uq_source_field (space_id, source_instance_id, device_id, field_path)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
