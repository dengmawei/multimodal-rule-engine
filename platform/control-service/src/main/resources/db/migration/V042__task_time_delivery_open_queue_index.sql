-- 队首按原入队顺序选择。把已确认历史隔离在索引的另一段，保留现有记录与旧读取路径。
CREATE INDEX idx_task_time_delivery_open_queue
  ON task_time_delivery_effect (operation_id, (state <> _utf8mb4'ACKNOWLEDGED'), enqueue_seq);
