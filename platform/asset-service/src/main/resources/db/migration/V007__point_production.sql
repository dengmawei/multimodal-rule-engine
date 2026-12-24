-- 以空间目录锁串行裁决。预留不创建实例点，终态原文用于查证，禁止复用请求身份。
CREATE TABLE asset_point_production (
  space_id VARCHAR(128) NOT NULL,
  request_id VARCHAR(128) NOT NULL,
  phase VARCHAR(16) NOT NULL,
  plan_body MEDIUMTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  PRIMARY KEY (space_id, request_id),
  KEY ix_production_phase (space_id, phase, request_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
