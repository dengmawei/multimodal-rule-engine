-- 控制面持有 Run 父锁，R 确认、交换接管和业务修订裁决同事务写入。
CREATE TABLE IF NOT EXISTS task_stage_exchange_lane (
  operation_id VARCHAR(128) NOT NULL,
  exchange_id VARCHAR(128) NOT NULL,
  admitted BIGINT NOT NULL,
  settled BIGINT NOT NULL,
  admitted_watermark BIGINT NULL,
  settled_watermark BIGINT NULL,
  PRIMARY KEY (operation_id,exchange_id),
  CHECK (admitted >= settled AND settled >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_stage_exchange_delivery (
  operation_id VARCHAR(128) NOT NULL,
  exchange_id VARCHAR(128) NOT NULL,
  position BIGINT NOT NULL,
  delivery_id VARCHAR(128) NOT NULL,
  producer_digest VARCHAR(71) NOT NULL,
  input_digest VARCHAR(71) NOT NULL,
  input_payload MEDIUMTEXT NOT NULL,
  PRIMARY KEY (operation_id,exchange_id,position),
  UNIQUE KEY uq_stage_exchange_delivery (operation_id,delivery_id),
  CHECK (position > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_stage_exchange_revision (
  operation_id VARCHAR(128) NOT NULL,
  exchange_id VARCHAR(128) NOT NULL,
  result_key VARCHAR(128) NOT NULL,
  revision BIGINT NOT NULL,
  payload_digest VARCHAR(71) NOT NULL,
  PRIMARY KEY (operation_id,exchange_id,result_key),
  CHECK (revision > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_stage_exchange_terminal (
  operation_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  effect_id VARCHAR(128) NOT NULL,
  frame_digest VARCHAR(71) NOT NULL,
  payload MEDIUMTEXT NOT NULL,
  PRIMARY KEY (operation_id,stage_id,effect_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
