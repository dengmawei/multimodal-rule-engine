# v2 计算日志跨 JVM 提交边界恢复

2026-12-29 北京时间。基线 `6c08cc4be2ce2dee6a09ca6468b5700abe65c134`，实测源码 `c693eb1390c61e0e2fb421077d31f26f3d2ae8d7`。[RuntimeJournalRestartIT](../../java/io/gewu/platform/worker/commit/RuntimeJournalRestartIT.java) 的 resolveOriginalAcrossBothProcessExits 独占运行一次，JUnit 发现 1、通过 1，失败、跳过和中止均为 0。见[脱敏原始记录](c108-journal-restart.txt)。

**同一计算分区的第二批，第一代尝试未提交，第二代重试已提交。第三代恢复后，计算头、输入下一位置和定时动作代次均为 2。** 父进程独立核对归档、原意向与 Kafka 两种读取视图，最终只出现一次已提交的第二批。

## 本轮补充的边界

- [KafkaBatchLogIT](../../java/io/gewu/platform/worker/commit/KafkaBatchLogIT.java) 在旧 PartitionJournal 批次格式上覆盖发送后退出、同进程提交后注入超时和旧生产者隔离。[RuntimeRecoveryIT](../../java/io/gewu/platform/worker/commit/RuntimeRecoveryIT.java) 在预写 v2 帧上核对基点、回放和 Redis 副本。[DeliveryRestartTest](../../java/io/gewu/platform/worker/commit/DeliveryRestartTest.java) 的子进程覆盖交付退出，交付前缀由文件模拟。
- [RuntimeAccessIT](../../java/io/gewu/platform/worker/commit/RuntimeAccessIT.java) 在登记后丢应答并回读空前缀，[RuntimeSamplingGraphKafkaIT](../../java/io/gewu/platform/worker/commit/RuntimeSamplingGraphKafkaIT.java) 含同进程结算异常。本轮通过两个独立子 JVM 在同一 v2 计算分区先后退出，父进程存活，持有同一个临时 broker、独立计算与交付日志、非零基点证明和受控临时归档。
- 每次子进程先校验父 PID，在原意向登记时保存 UNKNOWN，命中时写出 PID、原代次、序号和规范帧摘要。父进程核对预定退出码、实际命中标记、原意向、归档规范字节和状态摘要。进程退出或归档存在本身均不决定事务结果。

## 实际命中与恢复

| 边界 | 子 JVM 与退出码 | 原批及 Kafka 位置 | 同代重开并隔离旧事务后的结果 |
| --- | --- | --- | --- |
| AFTER_SEND | PID 21872，75 | 第一代，序号 2，位置 2 | NOT_COMMITTED，头和输入下一位置仍为 1 |
| AFTER_COMMIT | PID 33144，76 | 第二代，序号 2，位置 4 | COMMITTED，头和输入下一位置均为 2 |

第一处回调位于 [KafkaBatchLog](../../../main/java/io/gewu/platform/worker/commit/KafkaBatchLog.java) 的发送确认之后、commitTransaction 之前。第二处在 [RuntimeJournal](../../../main/java/io/gewu/platform/worker/commit/RuntimeJournal.java) 的 appendRuntime 已返回、控制替身尚未写结论时退出。此时内存头尚未安装，上层 append 没有返回。两个退出都发生在子 JVM，自身退出不会关闭父进程持有的 broker。

[RuntimeAccess](../../../main/java/io/gewu/platform/worker/commit/RuntimeAccess.java) 用原许可、最后意向和归档重新打开新实例。首次排除提交后，日志本地索引对该引用仍返回 UNKNOWN，已结算的原意向给出 NOT_COMMITTED，才允许通过 RuntimeJsonCodec.retry 用第二代许可重试。两次尝试保留同一前驱、批号、输入、状态和动作，因写权不同而具有不同帧摘要。第二次重开确认原批后，重试被 COMMIT_RETRY_FORBIDDEN 拒绝，直接重复追加得到 PREDECESSOR_MISMATCH，前沿不变。

| 独立消费者读取时点 | 两种视图末端 | read_uncommitted 数据位置 | read_committed 数据位置 |
| --- | ---: | --- | --- |
| 首次重开后 | 4 | 0、2 | 0 |
| 第三代恢复后 | 6 | 0、2、4 | 0、4 |

消费者从物理零位读取，逐条比对规范字节，要求两个视图到达相同末端。物理位置包含事务标记所占的间隔。位置 2 从未出现在已提交视图，位置 4 的帧摘要与第二个子进程登记的原件匹配。完整引用摘要与日志绑定见原始记录。

第三代会话拒绝第二代帧，返回 FENCED_WRITER。故意让旧控制替身继续认可旧许可，旧生产者尝试写下一批时收到 Kafka 的 InvalidProducerEpochException，旧会话要求重开。新实例从第一批落盘基点与独立交付前缀经 [RuntimeRecovery](../../../main/java/io/gewu/platform/worker/commit/RuntimeRecovery.java) 重建，逐项核对第二批边界、状态原件、输入位置、完整定时动作及交付扫描和释放前沿。测试帧没有外发责任。

## 执行条件和限制

- 先静态核对生产回调顺序和断言，再于独占时段串行编译。Maven 使用 -o 和预热缓存，-gs 与 -s 同时指定 platform/build-support/maven-central.settings.xml，仅对 worker-service 及所需依赖执行 test-compile 与 build-classpath。构建退出后用临时 JUnit Platform 入口只选择新增类，未重跑上述既有测试。
- Kafka 4.1.2 本机回环单节点，独占新集群、两个不同的新主题和新短路径。[SchedulerKafka](../../java/io/gewu/platform/worker/commit/SchedulerKafka.java) 仅增加到 JournalBroker 既有子进程入口的包内转发。授权、登记、结算、交付许可及合成计算材料由测试提供。未演练正式控制服务接管、跨机卷迁移、broker 故障、掉电、未决外发或 Redis 恢复，未作性能、全量或签收验证。
- 启动前可用内存 4960 MiB。退出后复核 10 个受控 PID 均不存活，62822、62823 均无监听。本轮临时实例和卷已回收，旧卷未动。原始记录仅保留合成标识、摘要、位置、退出及断言结果，SHA-256 为 `5d14403e0493186107e84ee09e34d9caa42f7175db26fafa13d803f38256f49f`。
