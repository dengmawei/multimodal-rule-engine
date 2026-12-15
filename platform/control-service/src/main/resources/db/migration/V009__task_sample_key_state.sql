-- KEY_BY 路由绑定稳定业务键；版本头指向含有完整值状态的提交帧。
CREATE TABLE IF NOT EXISTS task_sample_key_route (
  operation_id VARCHAR(128) NOT NULL,
  key_domain VARCHAR(128) NOT NULL,
  key_digest VARCHAR(71) NOT NULL,
  lane_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  PRIMARY KEY (operation_id,key_digest),
  UNIQUE KEY uq_task_sample_key_route_lane (operation_id,lane_id),
  UNIQUE KEY uq_task_sample_key_route_unit (operation_id,unit_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_sample_state_head (
  operation_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  key_digest VARCHAR(71) NOT NULL,
  source_position INT NOT NULL,
  unit_sequence BIGINT NOT NULL,
  PRIMARY KEY (operation_id,unit_id),
  CHECK (source_position BETWEEN 1 AND 256 AND unit_sequence BETWEEN 1 AND 256)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
