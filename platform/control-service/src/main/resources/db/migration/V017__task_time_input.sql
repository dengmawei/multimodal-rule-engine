-- 有限事件时间入箱独立保留固定分片和原始材料，不改变旧样本位置的解释。
CREATE TABLE IF NOT EXISTS task_time_input_binding (
  operation_id VARCHAR(128) NOT NULL,
  run_scope VARCHAR(128) NOT NULL,
  run_spec_fingerprint VARCHAR(71) NOT NULL,
  source_node_id VARCHAR(128) NOT NULL,
  source_actor VARCHAR(128) NOT NULL,
  source_service VARCHAR(128) NOT NULL,
  dependency_revision VARCHAR(128) NOT NULL,
  dependency_digest VARCHAR(71) NOT NULL,
  safe_watermark_millis BIGINT NULL,
  PRIMARY KEY (operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_time_input_lane (
  operation_id VARCHAR(128) NOT NULL,
  lane_id VARCHAR(128) NOT NULL,
  source_partition VARCHAR(128) NOT NULL,
  source_epoch BIGINT NOT NULL,
  admitted BIGINT NOT NULL,
  admitted_source_position BIGINT NOT NULL,
  admitted_watermark_millis BIGINT NULL,
  admitted_mode VARCHAR(12) NOT NULL,
  settled BIGINT NOT NULL,
  settled_source_position BIGINT NOT NULL,
  settled_watermark_millis BIGINT NULL,
  settled_mode VARCHAR(12) NOT NULL,
  PRIMARY KEY (operation_id,lane_id),
  UNIQUE KEY uq_task_time_input_partition (operation_id,source_partition),
  CHECK (source_epoch>0 AND admitted>=settled AND settled>=0
         AND admitted_source_position>=settled_source_position AND settled_source_position>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_time_input_material (
  operation_id VARCHAR(128) NOT NULL,
  delivery_id VARCHAR(128) NOT NULL,
  lane_id VARCHAR(128) NOT NULL,
  lane_sequence BIGINT NOT NULL,
  event_id VARCHAR(128) NULL,
  digest VARCHAR(71) NOT NULL,
  input_payload MEDIUMTEXT NOT NULL,
  PRIMARY KEY (operation_id,delivery_id),
  UNIQUE KEY uq_task_time_input_lane_sequence (operation_id,lane_id,lane_sequence),
  UNIQUE KEY uq_task_time_input_event (operation_id,event_id),
  CHECK (lane_sequence>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
