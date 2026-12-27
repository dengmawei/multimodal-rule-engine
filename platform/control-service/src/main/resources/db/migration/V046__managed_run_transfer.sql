-- 仅供受管图。控制行独占换权，旧版单阶段任务与采样运行沿用原表和原许可。
CREATE TABLE managed_run_control (
  space_id VARCHAR(128) NOT NULL,
  rule_id VARCHAR(128) NOT NULL,
  run_id VARCHAR(128) NOT NULL,
  state_body MEDIUMTEXT NOT NULL,
  -- 运行帧按空间和运行定位。另一规则不得复用同一运行身份。
  PRIMARY KEY (space_id, run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 仅成功启用的新版本占用版本名。拒绝、搬移和撤权保留原命令及决定，不能用于回放写权。
CREATE TABLE managed_run_decision (
  space_id VARCHAR(128) NOT NULL,
  rule_id VARCHAR(128) NOT NULL,
  run_id VARCHAR(128) NOT NULL,
  request_id VARCHAR(128) NOT NULL,
  activated_version VARCHAR(128),
  decision_body MEDIUMTEXT NOT NULL,
  decided_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (space_id, rule_id, run_id, request_id),
  UNIQUE KEY uk_managed_run_activation (space_id, rule_id, run_id, activated_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
