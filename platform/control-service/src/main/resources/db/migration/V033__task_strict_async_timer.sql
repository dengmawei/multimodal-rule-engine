-- 注册来源、消费帧及独立 R 在同一行保存；旧代留存用于恢复核验和拒绝重放。
CREATE TABLE IF NOT EXISTS task_strict_async_timer (
  operation_id VARCHAR(128) NOT NULL,
  unit_id VARCHAR(128) NOT NULL,
  timer_name VARCHAR(128) NOT NULL,
  generation BIGINT NOT NULL,
  registration_delivery VARCHAR(128) NOT NULL,
  due_millis BIGINT NOT NULL,
  timer_payload MEDIUMTEXT NOT NULL,
  phase VARCHAR(24) NOT NULL,
  marker_delivery VARCHAR(128),
  state_seq BIGINT,
  frame_digest VARCHAR(71),
  frame_payload MEDIUMTEXT,
  PRIMARY KEY(operation_id,unit_id,timer_name,generation),
  KEY ix_async_timer_due(operation_id,unit_id,phase,due_millis,timer_name),
  KEY ix_async_timer_mark(operation_id,unit_id,marker_delivery,state_seq),
  CHECK (generation>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
