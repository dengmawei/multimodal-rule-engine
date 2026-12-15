-- 接管同事务创建的后台执行责任，仅持已授权运行的作用域与内部服务身份。租约过期可原位接续。
CREATE TABLE IF NOT EXISTS task_strict_async_dispatch (
  operation_id VARCHAR(128) NOT NULL,
  delivery_id VARCHAR(128) NOT NULL,
  run_scope VARCHAR(128) NOT NULL,
  tenant_id VARCHAR(128) NOT NULL,
  org_id VARCHAR(128) NOT NULL,
  space_id VARCHAR(128) NOT NULL,
  service_actor VARCHAR(128) NOT NULL,
  dispatch_group VARCHAR(128) NOT NULL,
  lease_id VARCHAR(128),
  available_millis BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY(operation_id,delivery_id),
  KEY ix_async_dispatch_due(dispatch_group,service_actor,available_millis,operation_id,delivery_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
