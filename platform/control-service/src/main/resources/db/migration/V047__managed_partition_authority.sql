-- 沿用 managed_run_control 的运行行锁。按原帧保留意向，未决时不允许新批或换权。
CREATE TABLE managed_compute_attempt (
  attempt_order BIGINT NOT NULL AUTO_INCREMENT,
  space_id VARCHAR(128) NOT NULL,
  run_id VARCHAR(128) NOT NULL,
  partition_digest CHAR(71) NOT NULL,
  frame_digest CHAR(71) NOT NULL,
  outcome VARCHAR(16) NOT NULL,
  attempt_body MEDIUMTEXT NOT NULL,
  PRIMARY KEY (attempt_order),
  UNIQUE KEY uk_compute_frame (partition_digest, frame_digest),
  KEY idx_compute_frontier (partition_digest, attempt_order),
  KEY idx_compute_unresolved (space_id, run_id, outcome)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 每个计算分区的交付日志独立换代，保留历史绑定及到期时间，不复用计算代次。
CREATE TABLE managed_delivery_lease (
  partition_digest CHAR(71) NOT NULL,
  lease_epoch BIGINT NOT NULL,
  lease_body MEDIUMTEXT NOT NULL,
  PRIMARY KEY (partition_digest, lease_epoch)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
