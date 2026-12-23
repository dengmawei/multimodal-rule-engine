-- 工作台独占。模板文档只保存脱敏后的包身份和业务参数，草稿审核后显式发布，停用不删除历史。
CREATE TABLE IF NOT EXISTS rule_scenario_template (
 template_id VARCHAR(128) NOT NULL PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 owner_id VARCHAR(128) NOT NULL, title VARCHAR(256) NOT NULL, state VARCHAR(16) NOT NULL,
 versions LONGTEXT NOT NULL, created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 KEY ix_scenario_catalog (space_id,state,template_id),
 CHECK (state IN ('DRAFT','PUBLISHED','ACTIVE','DISABLED')), CHECK (JSON_VALID(versions))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 仅保留当前操作者最近一次整图试算的身份和断言结论，不保存现场样本。
CREATE TABLE IF NOT EXISTS rule_scenario_trial (
 graph_id VARCHAR(128) NOT NULL, actor_id VARCHAR(128) NOT NULL,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 revision VARCHAR(128) NOT NULL, fingerprint VARCHAR(71) NOT NULL,
 report_id VARCHAR(128) NOT NULL, passed BOOLEAN NOT NULL,
 recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 PRIMARY KEY (graph_id,actor_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 操作身份同时作为审计记录。预占、业务变更和回执在同一事务提交。
CREATE TABLE IF NOT EXISTS rule_scenario_command (
 operation_id VARCHAR(36) NOT NULL PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, org_id VARCHAR(128) NOT NULL, space_id VARCHAR(128) NOT NULL,
 actor_id VARCHAR(128) NOT NULL, service_actor VARCHAR(128) NOT NULL,
 action VARCHAR(16) NOT NULL, request_id VARCHAR(128) NOT NULL, fingerprint VARCHAR(71) NOT NULL,
 receipt LONGTEXT, created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uq_scenario_request (space_id,actor_id,action,request_id),
 CHECK (receipt IS NULL OR JSON_VALID(receipt))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
