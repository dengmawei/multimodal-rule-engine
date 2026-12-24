-- 固定 Worker 会话的采样规则独立于旧均温日志。每图一行，整组分区随修订一起换代。
CREATE TABLE sampling_rule_control (
  space_id VARCHAR(128) NOT NULL,
  graph_id VARCHAR(128) NOT NULL,
  operation_id VARCHAR(128),
  control_revision BIGINT NOT NULL,
  state_body MEDIUMTEXT NOT NULL,
  PRIMARY KEY (space_id, graph_id),
  UNIQUE KEY uk_sampling_operation (space_id, operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 原命令、决定和分区凭据永久留存。待结算材料先于远端副作用登记，结算后单独清除。
CREATE TABLE sampling_rule_command (
  space_id VARCHAR(128) NOT NULL,
  request_id VARCHAR(128) NOT NULL,
  actor_id VARCHAR(128) NOT NULL,
  intent_body TEXT NOT NULL,
  result_body TEXT,
  proof_body MEDIUMTEXT,
  settlement_body MEDIUMTEXT,
  pending_until DATETIME(3),
  cleanup_due DATETIME(3),
  PRIMARY KEY (space_id, request_id),
  KEY ix_sampling_pending (space_id, pending_until),
  KEY ix_sampling_cleanup (space_id, cleanup_due)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
