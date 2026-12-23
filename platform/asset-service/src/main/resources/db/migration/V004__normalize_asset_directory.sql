-- 停写后执行。旧行默认禁止新服务读写，维护工具逐空间核对后切换。
-- 保留旧正文供回退。普通编辑只锁空间行并推进编辑次数。
ALTER TABLE asset_directory
  ADD COLUMN normalized BOOLEAN NOT NULL DEFAULT FALSE,
  ADD COLUMN legacy_digest CHAR(64) NULL,
  ADD COLUMN edit_count BIGINT NOT NULL DEFAULT 0;

CREATE TABLE asset_template (
  space_id VARCHAR(128) NOT NULL,
  template_id VARCHAR(128) NOT NULL,
  name VARCHAR(128) CHARACTER SET utf8mb4 NOT NULL,
  revision VARCHAR(128) NOT NULL,
  PRIMARY KEY (space_id, template_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE asset_instance (
  space_id VARCHAR(128) NOT NULL,
  asset_id VARCHAR(128) NOT NULL,
  name VARCHAR(128) CHARACTER SET utf8mb4 NOT NULL,
  template_id VARCHAR(128) NOT NULL,
  template_revision VARCHAR(128) NOT NULL,
  revision VARCHAR(128) NOT NULL,
  PRIMARY KEY (space_id, asset_id),
  KEY ix_instance_template (space_id, template_id, template_revision, asset_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE asset_group (
  space_id VARCHAR(128) NOT NULL,
  group_id VARCHAR(128) NOT NULL,
  revision BIGINT NOT NULL,
  PRIMARY KEY (space_id, group_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE asset_template_point (
  space_id VARCHAR(128) NOT NULL,
  template_id VARCHAR(128) NOT NULL,
  position_index INT UNSIGNED NOT NULL,
  template_point_id VARCHAR(128) NOT NULL,
  name VARCHAR(128) CHARACTER SET utf8mb4 NOT NULL,
  point_code VARCHAR(128) NOT NULL,
  value_type VARCHAR(128) NOT NULL,
  unit VARCHAR(128) CHARACTER SET utf8mb4 NOT NULL,
  PRIMARY KEY (space_id, template_point_id),
  UNIQUE KEY uq_template_position (space_id, template_id, position_index),
  UNIQUE KEY uq_template_code (space_id, template_id, point_code)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE asset_business_point (
  space_id VARCHAR(128) NOT NULL,
  asset_id VARCHAR(128) NOT NULL,
  position_index INT UNSIGNED NOT NULL,
  business_point_id VARCHAR(128) NOT NULL,
  template_point_id VARCHAR(128) NULL,
  name VARCHAR(128) CHARACTER SET utf8mb4 NOT NULL,
  point_code VARCHAR(128) NOT NULL,
  value_type VARCHAR(128) NOT NULL,
  unit VARCHAR(128) CHARACTER SET utf8mb4 NOT NULL,
  PRIMARY KEY (space_id, business_point_id),
  UNIQUE KEY uq_point_position (space_id, asset_id, position_index),
  UNIQUE KEY uq_point_code (space_id, asset_id, point_code),
  UNIQUE KEY uq_point_inheritance (space_id, asset_id, template_point_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE asset_point_binding (
  space_id VARCHAR(128) NOT NULL,
  asset_id VARCHAR(128) NOT NULL,
  business_point_id VARCHAR(128) NOT NULL,
  source_instance_id VARCHAR(128) NOT NULL,
  stream_id VARCHAR(128) NOT NULL,
  stream_revision VARCHAR(128) NOT NULL,
  parser_revision VARCHAR(128) NOT NULL,
  acquisition_point_id VARCHAR(128) NOT NULL,
  device_id VARCHAR(128) NOT NULL,
  field_path VARCHAR(139) NOT NULL,
  binding_revision VARCHAR(128) NOT NULL,
  PRIMARY KEY (space_id, business_point_id),
  KEY ix_binding_instance (space_id, asset_id, business_point_id),
  KEY ix_binding_source (space_id, source_instance_id, device_id, acquisition_point_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE asset_group_member (
  space_id VARCHAR(128) NOT NULL,
  group_id VARCHAR(128) NOT NULL,
  -- NULL 表示已移出。再次加入沿用原成员键，历史成员清单仍从快照读取。
  position_index INT UNSIGNED NULL,
  asset_id VARCHAR(128) NOT NULL,
  PRIMARY KEY (space_id, group_id, asset_id),
  UNIQUE KEY uq_member_position (space_id, group_id, position_index),
  KEY ix_member_groups (space_id, asset_id, group_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE asset_group_snapshot (
  space_id VARCHAR(128) NOT NULL,
  group_id VARCHAR(128) NOT NULL,
  position_index INT UNSIGNED NOT NULL,
  revision VARCHAR(128) NOT NULL,
  content_digest CHAR(71) NOT NULL,
  PRIMARY KEY (space_id, group_id, revision),
  UNIQUE KEY uq_snapshot_position (space_id, group_id, position_index)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
