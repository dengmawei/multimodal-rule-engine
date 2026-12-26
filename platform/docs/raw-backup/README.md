# Kafka 原始报文备份

[需求 #51](https://github.com/dengmawei/multimodal-rule-engine/issues/51) · [来源契约](../source-catalog/README.md) · [F1 联验与复跑](verification.md)

每个启用的来源独占一个消费组和一条 Worker 线程。没有规则、规则停用或解析失败时都能备份。唯一输入是 Kafka 的已提交记录。唯一数据出口是指定 ClickHouse 库的原文表。备份不持有运行授权，不调用解析、规则执行、采样提交或交付，不提供向正式主题回灌的入口。

## 启用一个来源

1. 确认空间、主题和真实集群及主题 ID 的登记授权。物理实例为 `kafka.<clusterId>.<topicId>`。主题重建后必须重新登记、授权，新实例使用新组。
2. 在隔离的授权备份库手动执行 [raw_kafka_message.sql](../../worker-service/src/main/resources/db/clickhouse/raw_kafka_message.sql)，核对现有表的列、排序键和 TTL。Worker 不建库、不迁移。指定一个可读到自身写入的固定 HTTP 端点。部署使用 HTTPS，回环测试可用 `http://127.0.0.1:端口`。禁止把认证信息放进 URL。
3. 为每个来源准备[独立凭据文件](../../config-examples/raw-backup-credentials.properties.example)，使用绝对路径，按 UTF-8 Java Properties 字面读取。只授予描述来源、读取该主题和操作该备份组的权限。ClickHouse 仅授予备份表 SELECT、INSERT，按空间和来源约束行权限。禁止给备份身份授予正式组、发布、生产消息或交付权限。
4. 由 Nacos 的 [worker-service.yaml](../../config-examples/nacos/worker-service.yaml) 或 [Properties 模板](../../config-examples/nacos/worker-service.properties.example) 设置总开关和来源列表。下例为合成登记，替换为实际元数据。增加来源时复制完整列表项，分别注入本机路径。配置随 Worker 重启生效。启用总开关但没有启用来源、重复登记或必需参数缺失会拒绝启动。停用全部来源时关闭总开关。

```yaml
gewu:
  raw-backup:
    enabled: true
    origin: https://archive.example.invalid
    database: gewu_archive
    sources:
      - enabled: true
        space-id: plant-a
        source-instance-id: kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ
        bootstrap-servers: broker.example.invalid:9093
        topic: pump-pressure
        credentials-file: ${WORKER_RAW_CREDENTIALS_FILE:}
```

## 对账与恢复

[消费适配器](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/backup/KafkaRawBackup.java)使用 `gewu-raw-<空间字符数>-<空间>-<物理实例>`。例如上例的组为 `gewu-raw-7-plant-a-kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ`。不使用正式的 `gewu-source-<runId>`。按分区查 Kafka 已提交的下一位置，新组或新分区从 0 开始。关闭自动提交、自动建主题和自动位点重置，隔离级别为 `read_committed`。

| 情况 | 处理与核对 |
| --- | --- |
| 正常 | 订阅前、取得批次后与提交前校验物理实例。每次最多 64 条，按完整位置批查已存内容，补写缺项并读回。只提交实际写入或查证相同的分区最后一条位置加一。空分区不提交。事务标记和中止记录可能造成位点间隙 |
| 写入前断连、部分写入、响应丢失或提交结果未知 | `RAW_BACKUP_RETRY` 后释放本轮客户端，等待 3 秒重建。使用同一组恢复，不沿用已预取的游标。先查已存记录，只补缺项。不能用最大位点或单纯行数代替逐条核账 |
| 同位置异内容 | `RAW_BACKUP_STOPPED` 记录组、分区、位置和 `RAW_POSITION_CONFLICT`。停止该来源线程，保留已有记录。停用该来源的全部副本，复核实例及 Kafka 原字节，排除误登记或外部写入，完成审计处置后重启。其他来源独立推进 |
| Kafka 位点越界、组位点丢失或来源变化 | 不自动跳到可读末端。检查原组每个分区的提交、最早可读位置、原文表和 Kafka 留存。确有缺口时记录缺失范围，核准恢复点后仅在备份组停止时调整该组位点。新实例不得接续旧组。调整位点不能补回已经删除的原文 |

[单表 SQL](../../worker-service/src/main/resources/mapper/RawKafkaMessageMapper.xml)按 `(space_id, source_instance_id, kafka_partition, kafka_offset)` 核对。原文指 Kafka value，不含 key 或 headers。非空 value 的字节以标准 Base64 保存，空字节为长度 0 的字符串，墓碑为 SQL NULL。不改变浮点文本、空白、换行或非法字节。备份不判断解析是否成功。

Kafka 和 ClickHouse 之间没有分布式事务。按至少一次写入设计。同位置同字节的并发重试可能留下临时物理副本。排序键包含空值标记和内容摘要，后台合并相同副本，保留异内容供核查。核账需先对完整位置与内容去重，同位置多个内容按冲突处理。禁止只按 offset 去重。

原文按 ClickHouse 的 UTC 写入时间保留 30 天，TTL 由后台合并异步清理，不能保证到秒清除。修改保留期需经授权单独升级表 TTL，重跑建表脚本不会修改旧表。已清理的数据无法再用于查重，倒退位点可能使旧报文重新进入保留期。部署时应让 Kafka 与组位点留存覆盖最长允许断连时间，并在 TTL 到期前核对未决位置。

## 交接

- C56、C57 可按完整位置和原始字节独立核对，使用只读授权。历史原文没有运行、提交、审计或交付效力。不得据此生成正式输出。
- FE02 分开表示备份关闭、重试、冲突和已确认进度。配置开关、最后提交和当前接收状况是不同信息。可按上面的组名从 Kafka 查询进度，结合 Worker 日志与表核对。指定独占备份宿主后，工作台可读取[授权来源状态](../acquisition/pressure/observations/README.md)。不提供浏览器原文读取接口，不能向前端分发存储凭据。
