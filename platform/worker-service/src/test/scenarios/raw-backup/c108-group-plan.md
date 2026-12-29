# C108 同源原报、备份组与计算入口功能对照

2026-12-29 北京时间。基线 `aecffeb9c3690b1bacc101d3f9205620711879b2`，测试代码 `50377149fbe8b882af6a45e34ae80940a61aca84`。当前仅完成用例开发和静态核对。尚未编译、运行或取得三方实收证据，等待独占时段。

## 待运行入口

[RawBackupGroupIT](../../java/io/gewu/platform/worker/ingress/backup/RawBackupGroupIT.java) 的 `compareGroupAndIngressAcrossArchivePauseAndLostReply`。同一新建主题、单分区、同一组名、同一临时库。生产者对每笔发送核对实际回执。每个阶段用独立 Kafka Admin 读组提交，IngressRun 读入口下一位置，[独立 Mapper](../../resources/mapper/RawArchiveVerificationMapper.xml) 扫描原表逐行核对来源、位置、NULL 标记和原文字节。三项都通过才输出对应的 `archive-check` 行。以下数字仅为预期。

| 阶段 | 备份组下一位置 | 计算入口下一位置 | 物理行数 | 必须成立的条件 |
| --- | --- | --- | --- | --- |
| initial | 1 | 0 | 1 | 仅发送 0，生产归档确认后才继续 |
| unavailable | 1 | 3 | 1 | 归档接口确已拒绝从 1 开始的批次，原确认时间不变。计算从 0 实读，0 和 1 各扇出两条，2 过滤，3 解析拒绝 |
| reopened | 1 | 3 | 1 | 更高计算许可重开同一 Kafka 事务日志，核对前三批位置及下游原文 |
| reply-interrupted | 1 | 3 | 2 | 新消费者从 1 开始，落位置 1 后中断回执，本会话未确认 |
| caught-up | 4 | 3 | 4 | 同一组新会话实读 1、2、3，原表只新增 2 和 3 |
| seeded-conflict | 4 | 3 | 7 | 已发送 4、5，在库内追加位置 4 的 A、A、B 三行，逐行可见 |
| conflict-stopped | 4 | 3 | 7 | 位置 4 原报为 A，异文 B 触发冲突，备份线程自行退出，未写 5 |

复用 [BranchIngressIT](../../java/io/gewu/platform/worker/ingress/backup/BranchIngressIT.java) 的订阅、许可、入口和轮询，保留原测试入口。计算使用 SharedKafkaReader 的平台追加时间和独占事务日志。控制授权由测试提供。计算进度限于入口接管，不代表下游算子、交付或生产服务。

[RawArchiveFixture](../../java/io/gewu/platform/worker/ingress/backup/RawArchiveFixture.java) 抽取自原 [ClickHouseArchiveIT](../../java/io/gewu/platform/worker/ingress/backup/ClickHouseArchiveIT.java)。暂停在 RawArchive 接口注入，只阻断备份一侧。回执中断取真实批次首条，用生产 INSERT 格式和测试套接字读到 HTTP 首字节后关闭，阻止本次组提交。正常写入、追平和冲突使用生产 ClickHouseArchive。未引入代理。若后台合并提前消去物理重复样本，七行断言应失败，不能据此认定重复覆盖。不得以断连替代预期拒绝。

## 放行后的资源与检查

1. 独占本机时段。建议先单独编译，再按实际空闲资源判断能否同开。前轮虚机为 2 GiB 内存和 2 个虚拟 CPU，另需宿主、JDK 17 测试进程、Kafka 子进程及文件缓存余量，建议可用内存约 5 GiB 或更多。这是准备估算，尚无同轮资源实测。
2. 从 worker-service 目录运行，预备新私有临时目录。测试进程提供 `GEWU_JOURNAL_KAFKA_LIBS`，指向含 kafka_2.13-4.1.2.jar 的完整离线依赖目录，当前未注入。[JournalBroker](../../java/io/gewu/platform/worker/commit/JournalBroker.java) 经 SchedulerKafka 自建回环 broker、控制器及新卷，格式化子进程最大堆 192 MiB，broker 最大堆 384 MiB。不连接既有实例。
3. 按[独占实测前提](c108-clickhouse.md#复跑和回收)新建 ClickHouse 25.3.6.56、原 DDL 空库和临时身份，按该文四个 RAW_TEST 环境变量注入。两个显式 ClickHouse 测试各用独立空库。只为新入口选 RawBackupGroupIT。若使用 Maven，须同时指定仓内 platform/build-support/maven-central.settings.xml 作为全局和用户 settings，配合预热缓存及离线模式，保留脱敏结果。
4. 记录同一轮各阶段实际值、独立查询、线程退出、进程和端口回收。资源不足时先报告。[独立库记录](c108-clickhouse.md)和[模拟组记录](c108-complete-read.md)不可相加为本用例实测。

## 本轮静态核对

检查新增和调整的四个 Java 源文件的分隔符、类名和嵌入 SQL，核对合成设备、时间戳、冲突字节及七处阶段断言。解析两份 Mapper XML，独立读取未用 DISTINCT、FINAL、分组、位置过滤或联表，生产查询和写入仍分别使用 JSONCompact、TabSeparated。比对旧 BranchIngressIT，仅四个复用方法调整包内可见性。未改业务代码、存储、配置、既有证据或遗留目录。未启动构建、Kafka、虚拟机、服务、代理、联调、计时、负载或全量检查。未冻结候选或签收。
