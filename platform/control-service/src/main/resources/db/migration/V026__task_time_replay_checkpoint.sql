-- 持续执行的完整工作集与权威引用分开保存，旧有限帧无需迁移。
CREATE TABLE IF NOT EXISTS task_time_replay_checkpoint (
  operation_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  base_seq BIGINT NOT NULL,
  owner_epoch BIGINT NOT NULL,
  branch_id VARCHAR(128) NOT NULL,
  covered_bytes BIGINT NOT NULL,
  reclaimed_seq BIGINT NOT NULL,
  payload MEDIUMTEXT NOT NULL,
  digest VARCHAR(71) NOT NULL,
  PRIMARY KEY (operation_id,stage_id,unit_id),
  CHECK (base_seq > 0 AND owner_epoch > 0 AND covered_bytes >= 0 AND reclaimed_seq BETWEEN 0 AND base_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_time_replay_cut (
  operation_id VARCHAR(128) NOT NULL,
  payload TEXT NOT NULL,
  digest VARCHAR(71) NOT NULL,
  PRIMARY KEY (operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_time_effect_progress (
  operation_id VARCHAR(128) NOT NULL,
  produced BIGINT NOT NULL,
  captured BIGINT NOT NULL,
  released BIGINT NOT NULL,
  PRIMARY KEY (operation_id),
  CHECK (produced >= captured AND captured >= released AND released >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
