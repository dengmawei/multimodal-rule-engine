# 同批告警日志的控制账本准入核对

**本轮原件不满足签租前提，未进入 MySQL。** 只读核实原件和生产条件后即停止。
没有对原请求重新签发，没有更换许可、时钟、起点、日志、回执、目标或交付代次。
以下为静态核对，未执行生产拒绝分支，不能记作数据库用例通过。

## 固定版本

独立合并 `a0fbd2ce75ac4db78982a90abaf59a50efef0b81` 的双亲依次为
`71623f0c66057fadc60854f2f7cb9ea885857a10`、`9512dfc57401f56f708dc41057fd46ec5332c815`。
唯一冲突 SchedulerKafka.java 依次保留 crashWriter、alarmRecords，newLog 及之后内容与两侧一致。
文件对象 `237c24e6fa6bae1836bbdba40c509cf7d13314c3`，合并树 `b460e01256f7110334251db242244f9d12b96caa`。

## 只读原件

先与[上游同次导出清单](../../../../../docs/shared-ingress/alarm-journal-replay.md)的临时样本列逐一比较 SHA-256，三项相同后才解析。
未复制或提交样本。数目来自本轮原件，未沿用先前的内存重放或合成 MySQL 结果。

| 模式 | 文件 SHA-256 | 原签发 | 计算帧 | 交付记录 |
| --- | --- | --- | ---: | ---: |
| fixed | `ae1526837bdcc6abac548127120e099f9fe0f0ec2c53ee12ad0253e2b560f822` | 有，已过期 | 11 | 27 |
| local | `42c34ee6a8207de6c74e1e3939306c0bc90324206e077274bfcd2173fffa7213` | 无 | 4 | 17 |
| external | `b6b1e6f4180c256a8088568c3978064aa38566133c8001c5d82660dd9dc3cf42` | 无 | 4 | 17 |

## 无法沿用原签发的原因

1. fixed 中 `issued.start.until` 为 1798550920505 毫秒，首次核对时本机 UTC 为 2026-12-29 13:33:47，已晚于原截止时间 13:28:40.505。
   再次只读核对时系统毫秒为 1798551278490。
   [AlarmDeliveryLedger.issue](../../../main/java/io/gewu/platform/control/application/AlarmDeliveryLedger.java) 第 127 至 128 行在写首租和账本头前要求
   `start.until() > clock.millis()`，已不成立。即使此前的运行锁、见证与授权全部成立，该条件仍会拒绝，错误为 `DELIVERY_LEASE_DENIED`。
2. 11 帧的计算代次和原写者均为 1，许可逐笔相同，原交付代次为 1。
   [Worker 夹具](../../../../../worker-service/src/test/java/io/gewu/platform/worker/host/AlarmTestLog.java)使用测试许可。
   [TransferChecks.decide](../../../main/java/io/gewu/platform/control/domain/TransferChecks.java) 的新 START 生成不同的随机运行许可。
   [ManagedRunLifecycle](../../../main/java/io/gewu/platform/control/application/ManagedRunLifecycle.java) 要求许可完全相同，且只有首次 START 成功才登记空账见证。
   原样本不能替代该见证，另起运行也不能直接沿用原帧。正式发放另受 `AlarmPlan.requireRuntime` 的带目标限制。
3. fixed 的交付记录中持有、确认、持有、确认依次在 14、25、26、27。
   [原重放探针](../../java/io/gewu/platform/control/application/AlarmJournalReplayProbe.java)对缺末尾确认要求 `TAIL_UNPROVEN`，
   对 local 和 external 无原签发要求 `START_MISSING`。本轮只核对了原件结构，未重跑上述 Java 断言。

本轮未新增模拟层或 MySQL 入口，未启动构建、JVM、MySQL 或 Kafka，未创建临时卷或监听。
同一批原件在数据库中的四次动作、原尝试确认、持有丢应答、重复只读与回滚均未验证。
继续同批实测需要可核验且仍有效的原控制签发、匹配的计算许可、会话见证与真实可用的交付证明来源。
