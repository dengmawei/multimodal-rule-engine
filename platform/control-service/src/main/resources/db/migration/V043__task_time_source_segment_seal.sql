CREATE TABLE IF NOT EXISTS task_time_source_segment_seal (
  operation_id VARCHAR(128) NOT NULL,
  lane_id VARCHAR(128) NOT NULL,
  end_position BIGINT NOT NULL,
  prefix_digest VARCHAR(71) NOT NULL,
  PRIMARY KEY (operation_id, lane_id, end_position),
  CHECK (end_position > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
