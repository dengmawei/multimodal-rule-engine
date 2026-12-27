-- 只追加版本。修订沿用资产协议的规范十进制串，不压缩为 BIGINT。
CREATE TABLE asset_resource_version (
  space_id VARCHAR(128) NOT NULL,
  resource_kind VARCHAR(32) NOT NULL,
  resource_id VARCHAR(128) NOT NULL,
  resource_version VARCHAR(128) NOT NULL,
  display_name VARCHAR(128) CHARACTER SET utf8mb4 NOT NULL,
  start_millis BIGINT NOT NULL,
  end_millis BIGINT NOT NULL,
  segment_digests MEDIUMTEXT NOT NULL,
  resource_body MEDIUMTEXT CHARACTER SET utf8mb4 NOT NULL,
  PRIMARY KEY (space_id, resource_kind, resource_id, resource_version)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE asset_calendar_segment (
  space_id VARCHAR(128) NOT NULL,
  calendar_id VARCHAR(128) NOT NULL,
  calendar_version VARCHAR(128) NOT NULL,
  segment_index INT UNSIGNED NOT NULL,
  segment_body MEDIUMTEXT CHARACTER SET utf8mb4 NOT NULL,
  PRIMARY KEY (space_id, calendar_id, calendar_version, segment_index)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

-- 只影响后续主动解析。实例、机组允许同名，不共用来源。
CREATE TABLE asset_calendar_default (
  space_id VARCHAR(128) NOT NULL,
  location_kind VARCHAR(16) NOT NULL,
  location_id VARCHAR(128) NOT NULL,
  calendar_id VARCHAR(128) NOT NULL,
  calendar_version VARCHAR(128) NOT NULL,
  active BOOLEAN NOT NULL,
  PRIMARY KEY (space_id, location_kind, location_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

-- 规则发布、运行和重放各自占用。释放先到也保留终态，不复用持有者。
CREATE TABLE asset_resource_hold (
  hold_id BIGINT NOT NULL AUTO_INCREMENT,
  space_id VARCHAR(128) NOT NULL,
  graph_id VARCHAR(128) NOT NULL,
  graph_revision VARCHAR(128) NOT NULL,
  node_id VARCHAR(128) NOT NULL,
  location_kind VARCHAR(16) NOT NULL,
  location_id VARCHAR(128) NOT NULL,
  owner_id VARCHAR(128) NOT NULL,
  resource_kind VARCHAR(32) NOT NULL,
  resource_id VARCHAR(128) NOT NULL,
  resource_version VARCHAR(128) NOT NULL,
  source_kind VARCHAR(16) NULL,
  source_id VARCHAR(128) NULL,
  selection_digest VARCHAR(71) NULL,
  released BOOLEAN NOT NULL,
  PRIMARY KEY (hold_id),
  UNIQUE KEY uk_resource_owner (space_id, graph_id, graph_revision, node_id, location_kind,
                               location_id, owner_id, resource_kind),
  KEY ix_resource_impact (space_id, resource_kind, resource_id, resource_version, released, hold_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
