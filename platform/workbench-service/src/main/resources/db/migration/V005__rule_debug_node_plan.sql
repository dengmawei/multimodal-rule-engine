-- 单节点样本独立保存正式 Planner 生成的计划。会话主记录与该材料在同一工作台事务内建立。
CREATE TABLE IF NOT EXISTS rule_debug_node_plan (
  session_id VARCHAR(128) NOT NULL PRIMARY KEY,
  payload_digest VARCHAR(71) NOT NULL,
  plan_payload MEDIUMTEXT NOT NULL,
  CHECK (JSON_VALID(plan_payload))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
