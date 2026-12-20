-- 每个持有身份对应一次发布或一次运行，结束后保留终态，禁止迟到的重试再次占用。
CREATE TABLE asset_snapshot_reference (
  space_id VARCHAR(128) NOT NULL,
  group_id VARCHAR(128) NOT NULL,
  owner_id VARCHAR(128) NOT NULL,
  revision VARCHAR(128) NOT NULL,
  content_digest CHAR(71) NOT NULL,
  released TINYINT(1) NOT NULL,
  PRIMARY KEY (space_id, group_id, owner_id),
  KEY ix_snapshot_users (space_id, group_id, revision, released)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
