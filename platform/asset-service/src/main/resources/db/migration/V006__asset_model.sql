-- 单点与清单按设备批取占用者，再核对来源和点码。历史占用冲突保留供显式换绑处理。
ALTER TABLE asset_point_binding ADD KEY ix_binding_device (space_id, device_id, asset_id);

-- 模板只追加定义。首次发布新版时同时记录原版的点数，老实例沿用原 template_revision。
CREATE TABLE asset_template_release (
  space_id VARCHAR(128) NOT NULL,
  template_id VARCHAR(128) NOT NULL,
  revision BIGINT NOT NULL,
  point_count INT UNSIGNED NOT NULL,
  allow_extensions BOOLEAN NOT NULL,
  PRIMARY KEY (space_id, template_id, revision)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE asset_attribute_definition (
  space_id VARCHAR(128) NOT NULL,
  template_id VARCHAR(128) NOT NULL,
  attribute_id VARCHAR(128) NOT NULL,
  introduced_revision BIGINT NOT NULL,
  value_type VARCHAR(128) NOT NULL,
  unit VARCHAR(128) CHARACTER SET utf8mb4 NOT NULL,
  PRIMARY KEY (space_id, template_id, attribute_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE asset_attribute_confirmation (
  space_id VARCHAR(128) NOT NULL,
  asset_id VARCHAR(128) NOT NULL,
  attribute_id VARCHAR(128) NOT NULL,
  confirmed_value VARCHAR(128) CHARACTER SET utf8mb4 NOT NULL,
  PRIMARY KEY (space_id, asset_id, attribute_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

-- 关系只描述编辑目录。移除保留原键，历史运行持有独立的精确快照。
CREATE TABLE asset_relation (
  space_id VARCHAR(128) NOT NULL,
  relation_kind VARCHAR(32) NOT NULL,
  parent_id VARCHAR(128) NOT NULL,
  role_code VARCHAR(128) NOT NULL,
  target_id VARCHAR(128) NOT NULL,
  active BOOLEAN NOT NULL,
  PRIMARY KEY (space_id, relation_kind, parent_id, role_code, target_id),
  KEY ix_relation_target (space_id, target_id, relation_kind, active)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
