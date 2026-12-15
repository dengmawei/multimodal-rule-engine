-- 同一 InnoDB 帧包含状态、定时器消费、进度与待发输出。确认游标独立于已提交游标。
CREATE TABLE IF NOT EXISTS task_time_execution_head (
  operation_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  commit_branch_id VARCHAR(128) NOT NULL,
  state_seq BIGINT NOT NULL,
  confirmed_seq BIGINT NOT NULL,
  material_bytes BIGINT NOT NULL,
  frame_digest VARCHAR(71) NULL,
  confirmed_digest VARCHAR(71) NULL,
  pending_lane_id VARCHAR(128) NULL,
  pending_delivery_id VARCHAR(128) NULL,
  completed_delivery_id VARCHAR(128) NULL,
  PRIMARY KEY (operation_id,stage_id,unit_id),
  CHECK (confirmed_seq>=0 AND state_seq>=confirmed_seq AND material_bytes>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_time_execution_frame (
  operation_id VARCHAR(128) NOT NULL,
  stage_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  commit_branch_id VARCHAR(128) NOT NULL,
  state_seq BIGINT NOT NULL,
  trigger_id VARCHAR(128) NOT NULL,
  frame_digest VARCHAR(71) NOT NULL,
  payload MEDIUMTEXT NOT NULL,
  progress_delivery_id VARCHAR(128) NULL,
  PRIMARY KEY (operation_id,stage_id,unit_id,state_seq),
  UNIQUE KEY uq_task_time_execution_trigger (operation_id,stage_id,unit_id,trigger_id),
  KEY idx_task_time_execution_publication (operation_id,stage_id,progress_delivery_id),
  CHECK (state_seq>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
