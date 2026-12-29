# 告警控制账首段双版本定向核验

2026-12-29 使用 Java 17.0.19，从旧基线到现版依次执行。各版 5 次 Maven 均首次退出 0。核对了本轮新生成的 Surefire XML、逐项 testcase 和失败、错误、跳过节点，未发现缺报。按实际运行版本分别计数，[逐类记录](alarm-control-checks.tsv)保留 XML 文件摘要。没有改动被测源码、V048 或共享准入。

| 运行版本 | 控制 | Worker 单测 | 六包归档 | 原批交付 | 关联回归 | 类数 | 通过 | 失败 / 错误 / 跳过 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `93034a3d2db81aa3b240f233cf0d1f328880dc2f` | 13 | 36 | 11 | 1 | 3 | 17 | 64 | 0 / 0 / 0 |
| `5449ceb4145d45568698f20ad25f44fb45449839` | 48 | 36 | 11 | 1 | 3 | 21 | 99 | 0 / 0 / 0 |

旧版由 git archive 单独导出 platform，核对归档提交号和无 V048，未重置工作树。两版父 POM、控制和 Worker 的 POM、仓内 Maven 设置一致，contracts、contract-json、execution-plan 与 worker-service 的 src 文件忽略行尾差异后逐项相符。旧版独立编译，现版按原工作区增量编译，控制模块分别编译 166 / 168 个主源码和 91 / 94 个测试源码。旧版 Worker 单测完成后，调度脚本在启动归档前有一次参数类型错误，修正后从归档继续，未重跑已完成的 Maven 步骤。

## 控制侧证据

- 两版均跑 AlarmLeaseBoundaryTest 6 项、AlarmDeliveryApprovalTest 5 项和 AlarmDispatchTest 2 项。现版另跑 ManagedRunLifecycleTest 9 项、ManagedStartDispatchTest 13 项及本次新增 13 项。
- 新增 [AlarmDeliveryLedgerTest](../../control-service/src/test/java/io/gewu/platform/control/application/AlarmDeliveryLedgerTest.java) 12 项使用 Spring 事务传播、内存资源及控制协议向量。验证首次初始化和缺头拒绝、同计算代换租、旧回调及篡改代次拒绝、UNKNOWN 保留、排除原笔不占序、仅提交后入序、同号异文拒绝、空批及分页。外层回滚、头更新失败均不推进见证，提交后响应丢失可按原号查回。明细缺失、替换、头及明细同退和缺会话见证均拒绝。
- 新增 [AlarmDeliveryMappingTest](../../control-service/src/test/java/io/gewu/platform/control/application/AlarmDeliveryMappingTest.java) 1 项用正式 MyBatis 配置加载单表 XML，核对两行向量下五条语句的参数数、锁和批量结构。未取得数据库连接，未执行 DDL、SQL 或真实锁竞争。

## Worker 原批与回环

两版分别跑 GuardedSendTest、TargetDeliveryTest、DeliveryJournalTest 和 HttpDeliveryTest。持有应答丢失、持有后发送前中断、已见回执但确认未提交、旧代迟到及旧锚点丢尾使用隔离故障注入。归档顺序依赖由本轮六模块定向测试满足。两个版本的功率 ZIP 均核对过同一份本工位发布原件，载荷 SHA-256 为 `d3dd873bd03d40d07c37537495716a89f4b96ca0ebbbdd9169bdd3f6114150e4`。

[AlarmOutboxIT](../../worker-service/src/test/java/io/gewu/platform/worker/host/AlarmOutboxIT.java) 每版 1 项，内部串行覆盖 local 和 external。独占临时 Kafka 承载计算和交付日志，独立本机接收进程保存效果。每种映射均在原触发登记中断后查实未提交，再换隔离计算代，核对一笔排除、四个提交批、两条唯一责任和两条内部计数贡献。触发未查实时恢复等待，查实后才写恢复。两次确认分别复核已提交交付前缀。独立持有及控制账重放仍在测试 JVM 内，未将控制库和 Worker 串成正式通道。

| 原批交付 | 模式 | 触发实收 UTC | 恢复实收 UTC |
| --- | --- | --- | --- |
| 93034a3d | local | 12:46:35.635 | 12:46:41.580 |
| 93034a3d | external | 12:46:50.665 | 12:46:56.253 |
| 5449ceb4 | local | 12:52:55.536 | 12:53:01.427 |
| 5449ceb4 | external | 12:53:10.308 | 12:53:15.856 |

[回环实收](alarm-control-events.tsv)按提交和类名分开保存原批与 AlarmReceiptLossIT 独立测试消费者的记录。每个版本、每个类、每种映射均有 4 行，依序为 PUT MOVE、GET BLOCKED、GET FOUND、PUT MOVE。两次 GET 的效果、尝试和正文摘要均与触发 PUT 一致。恢复另用自己的身份。逐笔接收时刻来自接收进程，仅作事实核对。关联回归还包括旧图 AlarmGraphKafkaIT 和独立的 PowerHttpIT，未将其它测试的接收计入原批。

## 复跑和边界

1. 将旧版 platform 归档到本工位新的独立目录，分别进入两版 platform。先按[离线步骤](alarm-receipt-verification.md)核实 Java、仓内配置、已预热缓存和本机 Kafka 4.1.2 夹具。每次 Maven 的公共参数均同时包含 `-o -gs $settings -s $settings`，两个设置同指该版的 build-support/maven-central.settings.xml。对旧版另提供已核的功率发布原件及相同的独占回环依赖。
2. 每版按[五组选择器](alarm-outbox-boundaries.md)串行执行。控制组保留本地仓库优先参数，旧版选上述三类，现版按[首段清单](alarm-control-ledger.md)选七类。接着执行 Worker 四类单测、离线步骤中的六模块归档、单独的 AlarmOutboxIT 和最后三类关联回归。核对每轮退出码、新 XML 与接收端 TSV。新运行的标识和实收时刻可能变化。
3. 两版完成后确认 JVM 为 0、本轮观测到的 38 个监听端口均已释放，已交还独占。未启 MySQL、正式服务栈、浏览器、代理或 C104，未作性能判断。尚未验证真实控制库迁移及事务、独立跨进程见证、正式持有与确认、现场进度签发、外部目标或五图联验。原运行门禁未开放。
