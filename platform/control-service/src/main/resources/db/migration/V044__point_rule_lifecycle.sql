-- 每个空间的规则有独立的控制修订。运行与发布分别持有资源，停止保留最后进度。
CREATE TABLE point_rule_control (
  space_id VARCHAR(128) NOT NULL,
  graph_id VARCHAR(128) NOT NULL,
  operation_id VARCHAR(128),
  control_revision BIGINT NOT NULL,
  state_body MEDIUMTEXT NOT NULL,
  PRIMARY KEY (space_id, graph_id),
  UNIQUE KEY uk_point_control_operation (space_id, operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 先登记持有者再获取跨库引用。待释放材料随决定提交，远端关闭失败时可以重查。
CREATE TABLE point_rule_command (
  space_id VARCHAR(128) NOT NULL,
  request_id VARCHAR(128) NOT NULL,
  actor_id VARCHAR(128) NOT NULL,
  intent_body TEXT NOT NULL,
  result_body TEXT,
  release_body MEDIUMTEXT,
  pending_until DATETIME(3),
  cleanup_due DATETIME(3),
  PRIMARY KEY (space_id, request_id),
  KEY ix_point_command_pending (pending_until),
  KEY ix_point_command_cleanup (cleanup_due)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 持有代次与分区帧按追加顺序重放。输入、状态增量与逐目标责任保存在同一帧。
CREATE TABLE point_partition_entry (
  operation_id VARCHAR(128) NOT NULL,
  entry_no BIGINT NOT NULL,
  entry_body MEDIUMTEXT NOT NULL,
  PRIMARY KEY (operation_id, entry_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
