-- 资产服务的独立逻辑库。按流修订保存目录，不存储实时读数。标识区分大小写。
CREATE TABLE asset_stream_revision (
  space_id VARCHAR(128) NOT NULL,
  stream_id VARCHAR(128) NOT NULL,
  stream_revision VARCHAR(128) NOT NULL,
  parser_revision VARCHAR(128) NOT NULL,
  declaration MEDIUMTEXT CHARACTER SET utf8mb4 NOT NULL,
  PRIMARY KEY (space_id, stream_id, stream_revision, parser_revision)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE acquisition_device (
  space_id VARCHAR(128) NOT NULL,
  stream_id VARCHAR(128) NOT NULL,
  stream_revision VARCHAR(128) NOT NULL,
  parser_revision VARCHAR(128) NOT NULL,
  device_id VARCHAR(128) NOT NULL,
  PRIMARY KEY (space_id, stream_id, stream_revision, parser_revision, device_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE acquisition_point (
  space_id VARCHAR(128) NOT NULL,
  stream_id VARCHAR(128) NOT NULL,
  stream_revision VARCHAR(128) NOT NULL,
  parser_revision VARCHAR(128) NOT NULL,
  device_id VARCHAR(128) NOT NULL,
  field_path VARCHAR(139) NOT NULL,
  point_id VARCHAR(128) NOT NULL,
  PRIMARY KEY (space_id, stream_id, stream_revision, parser_revision, device_id, field_path),
  UNIQUE KEY uq_acquisition_point (space_id, stream_id, stream_revision, parser_revision, point_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

-- 正文含完整目录声明与成员绑定，历史读取不回查当前目录。
CREATE TABLE asset_binding_snapshot (
  space_id VARCHAR(128) NOT NULL,
  group_id VARCHAR(128) NOT NULL,
  revision VARCHAR(128) NOT NULL,
  snapshot_body MEDIUMTEXT CHARACTER SET utf8mb4 NOT NULL,
  PRIMARY KEY (space_id, group_id, revision)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
