# 压差结果的 HTTP 回执与 Redis 回读

2026-12-23 在 Windows 11、Temurin 17、Maven 3.9.10、Python 3.11.9、Kafka 4.1.2 和 Redis 5.0.14.1 上执行。原始两轮使用主线 `3cf737b2500d412483c8da179f5c76ee1e3acac3`，整理后的用例在 `22f31ed7d4c71810ca6930a69320135c80ce3c71` 复跑。两次基线之间仅工作台与场景模板文档变化。

## 验证边界

[上游用例](../README.md)由调度器提交 Kafka，换代回读得到相同的 13 步，包含 6 个阶段输入和 7 个定时动作。[回放夹具](../../../../../build-support/local-integration/PressureDeliveryProbe.java)把这些步骤的原触发、冻结绑定和正文字节交给控制服务。因旧版 PartitionCommit 要求每帧位置递增，在独立的交付日志中按步骤重新编号。控制服务实际运行 PartitionCoordinator、KafkaPartitionJournal、PointDelivery 和 HttpResultSink。四个独立 [HTTP 测试接收进程](../../../../../build-verification/src/test/java/io/gewu/platform/verification/ReceiptTargetProcess.java)分别落地请求。

夹具负责授权、路由、调度调用及故障注入。点值由夹具从已提交步骤取出，按原文调用 RedisPointStore。这里验证现有交付组件和存储行为。C49 正式接收 Worker 批次、连接器能力判定，以及 C51 虚拟点自动投影、失效和检查点修复仍待接入。未访问生产目标。

## 两轮实测

每轮启用独立 Kafka 集群、主题、Redis 实例和四个回环接收端。[归档](observations.json)中的 parallel 和 saturated 分别保留隔离标识与各阶段积压。两轮的报文、回执、点值及丢回执查证结果核对一致后共存一份，见 common。原始证据来自两端请求与生效日志、接收文件、重开后的控制日志和 Redis 逐次回读。

| 每轮目标 | PUT / 生效 / 确认 | 原结果时间（秒） |
| --- | --- | --- |
| joint-each | 5 / 5 / 5 | 1、3、4、6、8 |
| joint-change | 4 / 4 / 4 | 1、3、4、8 |
| joint-period | 3 / 3 / 3 | 计划 5、10、15 秒分别保留 4、8、8 秒 |
| joint-fresh | 2 / 2 / 2 | 计划 5、10 秒分别保留 4、8 秒 |

- 主分支在 (0, 10] 秒内为 5/4/2。每轮共 14 条，含第 15 秒默认重发一次及关闭重发的对照目标两次。所有效果都只有第 1 次尝试。
- 变化目标第二条写入生效后丢回执，状态为 UNKNOWN。第一次 GET 和重开 Kafka 日志后的第二次 GET 均受阻，第三次 GET 补回原证明，状态变为 ACKNOWLEDGED。期间其余目标清空积压，变化目标仍有 3 条，恢复后按序完成。再次重开日志，所有目标均无待办。
- 并行轮使用 2 个线程、1 个队列位。满载轮使用 1 个线程、1 个队列位，首项预留后用闩锁暂缓出网。第二项排队，第三个目标的 2 份责任保留且无 PUT。释放容量并重新调度后均已确认。
- 变化目标未决时，Redis 在原时间 1、3、4、6、8 秒对应的五次读回为 0.65、0.80、0.75、0.75、0.85 MPa。过期前驱写入被拒，重连仍读到第 8 秒的 0.85 MPa。

## 整理后回归

新基线重建输出包，OutputMappingTest 3 项、JointOutputIT 1 项、PartitionCoordinatorTest 18 项通过，均无跳过。上游重新回读 13 步并对照原始设计样本。两轮重新启动独立进程后，交付和 Redis 回读均与归档一致。另在内存中分别篡改回执 ID、尝试 ID、正文和摘要，删除一条 Redis 回读或一行积压记录，六项均被离线脚本拒绝。

## 复核步骤

从仓库根目录仅用 Python 3.11 离线复核。脚本对照[上游逐笔记录](../joint-clock.csv)，重算正文摘要、第 1 次尝试 ID 和接收端回执 ID，检查时间与积压。

```powershell
python -B -X utf8 platform/operator-examples/result-output/verify/joint/http/verify.py
```

真实复跑先按[上游步骤](../README.md#复跑)准备 Kafka 运行库、Maven 参数、结果 ZIP 和已通过的 JointOutputIT。按[本机联调说明](../../../../../docs/local-integration/README.md)准备 Redis 可执行文件及 psutil 7.2.2。保持在 platform 目录，令 `$redis` 指向该文件，使用同一次构建的测试报告和类文件。各命令成功后继续。

```powershell
mvn @opts -pl control-service -am test '-Dtest=PartitionCoordinatorTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 build-support/local-integration/pressure_delivery.py --kafka $env:GEWU_JOURNAL_KAFKA_LIBS --redis $redis
```

[启动脚本](../../../../../build-support/local-integration/pressure_delivery.py)仅在临时目录组合两个测试 classpath。配置和凭据位于仓库外的用户临时目录，服务结束后释放。每次在 platform/target/pressure-delivery-* 下保留两轮回放日志和接收文件，运行结束自动对照归档。复查时可给 verify.py 传入 `--runs <parallel目录> <saturated目录>`。重新运行会生成新的端口、主题和 Redis 分区标识。
