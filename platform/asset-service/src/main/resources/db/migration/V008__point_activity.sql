-- 每个来源修订只保留最新一份有界观测，不作为计算或交付的权威日志。
CREATE TABLE asset_point_activity (
  space_id VARCHAR(128) NOT NULL,
  asset_id VARCHAR(128) NOT NULL,
  business_point_id VARCHAR(128) NOT NULL,
  binding_revision VARCHAR(128) NOT NULL,
  observation MEDIUMTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  PRIMARY KEY (space_id, asset_id, business_point_id, binding_revision)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
