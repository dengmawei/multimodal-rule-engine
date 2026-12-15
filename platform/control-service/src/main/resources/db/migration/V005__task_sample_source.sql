-- 来源清单是待释放的有限输入材料。绑定原运行和实际来源，不作为 UnitInbox 接管确认。
CREATE TABLE IF NOT EXISTS task_sample_source (
  operation_id VARCHAR(128) NOT NULL,
  run_id VARCHAR(128) NOT NULL,
  run_scope VARCHAR(128) NOT NULL,
  run_spec_fingerprint VARCHAR(71) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  connector_profile VARCHAR(128) NOT NULL,
  connector_digest VARCHAR(71) NOT NULL,
  manifest_id VARCHAR(128) NOT NULL,
  source_node_id VARCHAR(128) NOT NULL,
  source_port_id VARCHAR(128) NOT NULL,
  record_count INT NOT NULL,
  manifest_digest VARCHAR(71) NOT NULL,
  PRIMARY KEY (operation_id),
  UNIQUE KEY uq_task_sample_source_run (run_id),
  CHECK (record_count BETWEEN 1 AND 256)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS task_sample_source_record (
  operation_id VARCHAR(128) NOT NULL,
  source_position INT NOT NULL,
  event_id VARCHAR(128) NOT NULL,
  event_digest VARCHAR(71) NOT NULL,
  event_payload MEDIUMTEXT NOT NULL,
  PRIMARY KEY (operation_id,source_position),
  UNIQUE KEY uq_task_sample_source_event (operation_id,event_id),
  CHECK (source_position BETWEEN 1 AND 256)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
