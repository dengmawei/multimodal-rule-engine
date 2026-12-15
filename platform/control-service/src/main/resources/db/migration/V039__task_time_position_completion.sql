-- 可先完成同 Lane 的非冻结键，连续前沿越过该位置前保留已提交证据。
CREATE TABLE IF NOT EXISTS task_time_position_completion (
  operation_id VARCHAR(128) NOT NULL,
  channel VARCHAR(12) NOT NULL,
  lane_id VARCHAR(128) NOT NULL,
  lane_position BIGINT NOT NULL,
  delivery_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  state_sequence BIGINT NOT NULL,
  frame_digest VARCHAR(71) NOT NULL,
  PRIMARY KEY (operation_id, channel, lane_id, lane_position),
  CHECK (channel IN ('SOURCE','EXCHANGE') AND lane_position > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
