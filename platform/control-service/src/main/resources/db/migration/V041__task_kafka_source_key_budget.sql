-- 仅持久化 Kafka 持续来源的非默认键额度。历史运行无此记录，继续使用 128。
CREATE TABLE IF NOT EXISTS task_kafka_source_key_budget (
  operation_id VARCHAR(128) NOT NULL,
  max_source_keys INT NOT NULL,
  PRIMARY KEY (operation_id),
  CHECK (max_source_keys BETWEEN 1 AND 10000 AND max_source_keys <> 128)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
