-- 空间内的模板、实例和机组共同维护一份有界编辑目录。运行引用仍只指向独立的不可变快照。
CREATE TABLE asset_directory (
  space_id VARCHAR(128) NOT NULL,
  directory_body MEDIUMTEXT CHARACTER SET utf8mb4 NOT NULL,
  PRIMARY KEY (space_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
