-- 在授权备份库显式执行。时间由 ClickHouse 指定，设备时间不影响保留期限。
-- 相同内容的未知结果重试可合并。异内容不共享排序键，核账时必须报冲突。
CREATE TABLE IF NOT EXISTS raw_kafka_message
(
    space_id String,
    source_instance_id String,
    kafka_partition Int32,
    kafka_offset Int64,
    payload_base64 Nullable(String),
    stored_at DateTime('UTC') DEFAULT now()
)
ENGINE = ReplacingMergeTree
ORDER BY (space_id, source_instance_id, kafka_partition, kafka_offset,
          isNull(payload_base64), SHA256(ifNull(payload_base64, '')))
TTL stored_at + INTERVAL 30 DAY DELETE
