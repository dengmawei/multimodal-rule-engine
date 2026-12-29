# C108 原报查询完整性 · 离线反例与回归

2026-12-29 北京时间，`dengmawei/m3-c108-recovery-drill`。基线 `4f47dbc7ff393bcee67160d2f75ccfbe07f931ad`，代码 `8a3575da74493f9724a24d8638083f3b51f5b6b8`。承接[前次单行截断检查](c108-recovery.md)，本轮核实 HTTP 200 在整行边界截断或主体为空时的处理。

## 先复现，再修复

在合成来源分区 0 写入原报，模拟首次组提交未生效。重开后只破坏首次查询的响应，保留后续回读。HTTP 替身按请求位置读文件，写入直接追加，不替 Worker 去重。基线运行 12 项，以下 3 项失败。三个用例都进入了成功处理后的下一次 poll，模拟组均出现不应有的提交。

| 故障 | 原实现观测 | 修复后观测 |
| --- | --- | --- |
| 位置 0 已存，查询返回空主体 | 文件从 1 行增到 2 行 | 拒绝，文件仍为原 1 行，组无提交 |
| 位置 0、1 已存，只收到第 1 行 | 文件从 2 行增到 3 行 | 拒绝，文件仍为原 2 行，组无提交 |
| 位置 0 有两种原文，截掉后面的异文 | 匹配第 1 行即确认，漏掉冲突 | 拒绝，原文件不变。再次完整回读报告 RAW_POSITION_CONFLICT，组仍无提交 |

另测补写后的查询已返回全部预期行但缺少结尾。保留已写原件，组无提交。重开回读完整后下一位置为 1，文件仍只有 1 行。回读中断不证明前次写入未生效。

## 读写边界

- [单表 Mapper](../../../main/resources/mapper/RawKafkaMessageMapper.xml) 仅将 SELECT 的输出切到 [ClickHouse JSONCompact](https://clickhouse.com/docs/reference/formats/JSON/JSONCompact)。列名、类型、顺序、去重条件、身份、查询参数、DDL 和写入的 TabSeparated 字节规则保留。核对 XML 差异只有一处格式变化，更新后 Git blob 为 `72c3622fa4ff7030eb49ea58bfa92c38337e9ad0`。
- [归档适配器](../../../main/java/io/gewu/platform/worker/ingress/backup/ClickHouseArchive.java) 在补写前和写后回查使用相同校验。严格读取单个完整对象，拒绝重复字段、尾随内容、异常结果、列不符、缺少数组和行数不符。只有完整结果中的零行才表示本批无匹配。按[格式说明](https://clickhouse.com/docs/reference/formats/JSON/JSON)兼容两种 Int64 表示，禁止浮点或溢出转换。墓碑仅认 JSON null，空字节、字面量反斜线 N 均与墓碑不同。
- [单测](../../java/io/gewu/platform/worker/ingress/backup/KafkaRawBackupTest.java)核对完整空集补缺、写后仍缺件拒绝、稀疏位置 100 和 109、9007199254740993 与 Long.MAX_VALUE、空字节、墓碑及异文冲突。[恢复用例](../../java/io/gewu/platform/worker/ingress/backup/RawBackupRecoveryTest.java)使用生产单会话消费逻辑、模拟 Admin、MockConsumer 和临时文件。回环端点只模拟数据格式，不执行 SQL。
- KafkaRawBackup 仍调用 RawArchive.save。BranchIngressIT 使用 Map 归档替身，本轮仅编译。raw_backup.py、managed_services.py、mixed_capacity.py 和 source_browser.py 分别查询原表，未消费这个 Mapper 的返回结果。未更改这些脚本、配置或授权。历史 TSV 回读夹具需与同提交的 Worker 一起更新。

## 复跑与实机前提

按[前次离线复跑命令](c108-recovery.md#复跑和限制)，只选 KafkaRawBackupTest 和 RawBackupRecoveryTest。JDK 17，离线 Maven 使用预热缓存，-gs 和 -s 同时指向仓内 platform/build-support/maven-central.settings.xml。最终 Maven 退出码 0，核对两份新生成的 Surefire XML 分别为 9 项和 6 项，共 15 项，失败、错误、跳过均为 0。未累加反例轮。

后续可分两步实测，待协调端安排独占时段。

1. 先以独占回环 ClickHouse 和临时库按[原 DDL](../../../main/resources/db/clickhouse/raw_kafka_message.sql)建表，使用专用测试身份及可读自身写入的固定 HTTP 端点，核实实际 meta、data、rows、空集、墓碑、大整数及异文。建库建表由测试准备方负责，Worker 只需授权表的 SELECT 和 INSERT。
2. 核实实际组提交另需独占 Kafka、临时主题和独立备份组，按真实集群 ID 与主题 ID 登记，另用独立客户端查组位置与原表逐位置内容。[历史环境](../../../../../docs/raw-backup/verification.md)使用 Kafka 4.1.2、ClickHouse 25.3.6.56。本工位未找到 Kafka 4.1.2 服务包，未见已注入的联验路径、端口和临时身份。历史脚本还需专用目录、Worker 制品和代理，未执行。

本轮未启动 Kafka、ClickHouse、Redis、MySQL、代理、正式服务或 C104 联调，未跑全量、性能或负载。未验证实机输出、清理、故障切换或跨进程接管。结构和行数校验无法识别服务端已返回自洽但内容不全的结果，仍依赖正确的查询权限和存储可见性。未冻结候选或签收 #180。
