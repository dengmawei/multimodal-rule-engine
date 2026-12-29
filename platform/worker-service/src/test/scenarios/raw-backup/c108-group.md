# 原报备份组、计算入口和 ClickHouse 同轮核对

2026-12-29 北京时间，基线 `d6601489a03d2b23727c7cf90d87027dc8e481c6`。按[七阶段计划](c108-group-plan.md)执行一次 [RawBackupGroupIT](../../java/io/gewu/platform/worker/ingress/backup/RawBackupGroupIT.java)。**用例失败**。前五阶段三方断言通过，第六阶段原表行集不符，第七阶段未执行。未改生产代码、原 DDL 或断言预期。

## 实际记录

[脱敏输出](c108-group-results.txt)保留 5 条整阶段检查、9 行跨阶段原表快照、JUnit 结果和失败栈位置。每条 archive-row 在阶段名之后依次为测试空间、同一临时来源、分区、位点、SQL NULL 标记和十六进制字节。只记录通过逐行比对的合成数据。文件末尾的 diagnostic class 是进程输出筛选出的符号，不能用来归因。文件 SHA-256 为 `90ed06661a57133870e3fe152e2100475f0181fd6a69b836c96b032d4cd703ba`。

| 阶段 | Admin 实读备份组下一位置 | IngressRun 下一位置 | 原表实收 | 结果 |
| --- | ---: | ---: | --- | --- |
| initial | 1 | 0 | 1 行 | 位点 0 已确认 |
| unavailable | 1 | 3 | 1 行 | 归档接口拒绝从 1 开始的批次，计算实读 0 至 3，3 解析拒绝 |
| reopened | 1 | 3 | 1 行 | 更高许可重开同一事务日志，前三批触发位置、扇出及原文字节复核通过 |
| reply-interrupted | 1 | 3 | 2 行 | 位点 1 已写入，读取 HTTP 应答首字节后主动关闭，本会话未确认 |
| caught-up | 4 | 3 | 4 行 | 同组重开实读 1、2、3，只新增 2、3，各位点只有一行 |
| seeded-conflict | 4 | 3 | 实收行集与七行预期不等 | 两个位点断言通过后，在原表逐行断言处失败。无实收行数记录 |
| conflict-stopped | 未执行 | 未执行 | 未执行 | 本轮未验证冲突停领及尾条未写 |

Kafka 发送 4、5 收到对应回执，直接追加位点 4 的 A、A、B 收到成功返回。[独立 Mapper](../../resources/mapper/RawArchiveVerificationMapper.xml) 不用 FINAL、去重或位点过滤。实跑版 RawArchiveFixture 第 40 行先比较整表，失败后没有输出该阶段实际行，不能区分缺行、多行、顺序或内容差异。原表采用 ReplacingMergeTree，同值合并仅为待查假设。保留物理重复和异文共存的七行要求，未认定冲突停领通过。

## 运行和回收

- 离线串行用 Maven 对 worker-service 及所需模块执行 test-compile 和 build-classpath，-gs 和 -s 均指向仓内 platform/build-support/maven-central.settings.xml。构建成功。临时 JUnit 启动器首次编译用错统计方法名，改用带 Count 后缀的方法后编译通过。构建退出后只选本用例。JUnit 发现 1、失败 1、跳过 0、中止 0。
- 只读核对三组 Kafka 4.1.2 依赖，前两组各 45 个 jar 同名同哈希，第三组多一个日志绑定。选第一组，逐包 CRC 校验通过。按 PowerShell Sort-Object Name 排序，每行文件名、空格、小写 SHA-256，UTF-8 以 LF 连接，末尾无换行，清单 SHA-256 为 `7dc534dbc1b2878417f6f2eb733967ad4b24e9ec974e5ec7d0769adc4d2b62bd`。
- 启动前可用内存 5202 MiB。复核[离线制品](c108-clickhouse.md)，新建回环隔离的 2 GiB 无盘 QEMU，宿主无目录挂载。核实 ClickHouse 25.3.6.56，新身份、新库、[原 DDL](../../../main/resources/db/clickhouse/raw_kafka_message.sql)。JUnit 启动前可用内存 2914 MiB。JournalBroker 新建独占回环集群，测试只使用一条来源分区和六份合成消息。
- 受控进程 24720、19724、7560、33108、27004、30760、20156 均退出，61947、63870、63871 均无监听。临时内存盘和启动日志已移除。清理阶段另有 OSError，外层退出码 25，发生在 JUnit 结果保存之后。本轮 Kafka 临时卷最长路径 267 字符，自动审批策略拒绝后续递归清理，保留在本工位 worker-service 的 target/raw-group-99240f7228e32/instance-aj21wur3 下。未触碰历史目录。
- 暂停由归档接口注入，计算授权由夹具提供。未演练服务栈、实际存储停机、下游执行和交付。未做性能、全量或签收验证。

## 失败后准备的两条入口（仅源码）

上述实跑版和失败记录在 `8e2558bd56e9a5b56d1cc16a94ec9a4c71d90e78`。后续两个入口均需单独选择、使用各自全新空库和独占回环资源。当前只做了源码结构、调用点、Mapper 和既有输出校验，未编译或复跑后续改动。

1. 原 RawBackupGroupIT 保留七阶段。位点 4 仍要求 A、A、B 三条与前四行组成完全相同的有序列表。新版 [RawArchiveFixture](../../java/io/gewu/platform/worker/ingress/backup/RawArchiveFixture.java) 在不相等时，直接用同一次读回输出 archive-diff 后失败。保留诊断行时只收数字、布尔数组和固定差异分类。total 是总行数，firstFour 按前四行顺序列出匹配结果，offset4A 和 offset4B 只计本来源分区 0 位点 4 的精确匹配。unexpectedPositions、foreignRows、malformed 分别按行统计预期外分区位点、异空间或来源、列数异常。firstDifference 按行序和列序报告首个差异，若共同前缀完全相同则报告缺行或多行。不输出原文或未知字段，也不追查第二次快照来解释失败。
2. [RawBackupConflictIT](../../java/io/gewu/platform/worker/ingress/backup/RawBackupConflictIT.java) 的 stopBeforeTailWhenOffsetHasTwoDifferentPayloads 独立运行。先由真实备份组写入前四行并提交到 4，关闭该会话，再发送 4 和 5，归档仅追加位点 4 的 A 和 B。新会话必须从 4 收到 A，经生产归档核对后进入 CONFLICT、自行退出且本会话无提交时间。seeded-pair 和 pair-stopped 两次均要求 Admin 读到 4、原表逐行匹配六行、尾条 5 缺席。该入口不测同文副本或计算入口，不能替代原七行用例。
