-- 对齐既有 manifest 的 1024 字符契约；保留 V015 已有数据与引用身份。
-- 上线前显式执行，不在应用启动类自动变更；不缩短字段或重写已有算子类型。
ALTER TABLE package_graph_reference MODIFY COLUMN operator_type VARCHAR(1024) NOT NULL;
