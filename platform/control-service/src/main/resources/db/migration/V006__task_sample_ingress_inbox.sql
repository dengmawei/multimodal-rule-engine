-- 同一启动事务保存样本来源的发送身份、目的入箱及可恢复的序号。原载荷仍由样本来源材料持有。
CREATE TABLE IF NOT EXISTS task_sample_ingress (
  operation_id VARCHAR(128) NOT NULL,
  run_scope VARCHAR(128) NOT NULL,
  gate_decision_id VARCHAR(128) NOT NULL,
  layout_digest VARCHAR(71) NOT NULL,
  manifest_digest VARCHAR(71) NOT NULL,
  source_epoch INT NOT NULL,
  accepted_position INT NOT NULL,
  PRIMARY KEY (operation_id),
  CHECK (source_epoch>0 AND accepted_position BETWEEN 0 AND 256)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_sample_ingress_lane (
  operation_id VARCHAR(128) NOT NULL,
  lane_id VARCHAR(128) NOT NULL,
  source_unit_id VARCHAR(128) NOT NULL,
  edge_id VARCHAR(128) NOT NULL,
  exchange_id VARCHAR(128) NOT NULL,
  target_unit_id VARCHAR(128) NOT NULL,
  input_port_id VARCHAR(128) NOT NULL,
  accepted_sequence BIGINT NOT NULL,
  PRIMARY KEY (operation_id,lane_id),
  CHECK (accepted_sequence>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_unit_inbox (
  operation_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  inbox_epoch BIGINT NOT NULL,
  accepted_sequence BIGINT NOT NULL,
  PRIMARY KEY (operation_id,unit_id),
  CHECK (inbox_epoch>0 AND accepted_sequence>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_unit_inbox_delivery (
  operation_id VARCHAR(128) NOT NULL,
  source_position INT NOT NULL,
  event_id VARCHAR(128) NOT NULL,
  event_digest VARCHAR(71) NOT NULL,
  lane_id VARCHAR(128) NOT NULL,
  target_unit_id VARCHAR(128) NOT NULL,
  edge_sequence BIGINT NOT NULL,
  inbox_epoch BIGINT NOT NULL,
  unit_sequence BIGINT NOT NULL,
  delivery_id VARCHAR(128) NOT NULL,
  PRIMARY KEY (operation_id,delivery_id),
  UNIQUE KEY uq_task_inbox_delivery_source (operation_id,source_position,lane_id),
  UNIQUE KEY uq_task_inbox_delivery_lane_sequence (operation_id,lane_id,edge_sequence),
  UNIQUE KEY uq_task_inbox_delivery_unit_sequence (operation_id,target_unit_id,inbox_epoch,unit_sequence),
  CHECK (source_position BETWEEN 1 AND 256 AND edge_sequence>0 AND inbox_epoch>0 AND unit_sequence>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
