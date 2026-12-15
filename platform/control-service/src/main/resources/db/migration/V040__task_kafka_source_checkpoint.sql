CREATE TABLE IF NOT EXISTS task_kafka_source_checkpoint (
  operation_id VARCHAR(128) NOT NULL,
  source_id VARCHAR(128) NOT NULL,
  cluster_id VARCHAR(128) NOT NULL,
  topic_id VARCHAR(128) NOT NULL,
  topic VARCHAR(249) NOT NULL,
  partition_number INT NOT NULL,
  lane_id VARCHAR(128) NOT NULL,
  start_offset BIGINT NOT NULL,
  next_offset BIGINT NOT NULL,
  admitted BIGINT NOT NULL,
  leader_epoch INT NULL,
  PRIMARY KEY (operation_id, source_id),
  UNIQUE KEY uq_kafka_source_lane (operation_id, lane_id),
  CHECK (partition_number >= 0 AND start_offset >= 0 AND next_offset >= start_offset AND admitted >= 0),
  CHECK (leader_epoch IS NULL OR leader_epoch >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
