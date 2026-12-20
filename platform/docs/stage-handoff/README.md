# 多阶段 Worker 交接与背压

[议题 #19](https://github.com/dengmawei/multimodal-rule-engine/issues/19) · C15 · 2026-12-20 · [交接进度与逐组结果](stage-progress.json) · [队列原始记录](stage-queue.csv) · [交接契约](../partition-commit.md)

在 Windows、Java 17 和本机独占 Kafka 4.1.2 KRaft 实例上，分别在共享泵 P101 的第二次采样交给均温阶段前、后强制终止 Worker JVM。两次重开均按原顺序处理完 16 条报文。G1 关联 10 次、均值 8 次，G2 关联 13 次、均值 12 次。每条触发、成员贡献、等待原因、组内序号和均值均与同主题[不中断会话](../point-routing/README.md)相等。

## 交接进度

三个来源分区均从 0 开始，冻结末端为 (8, 3, 5)。中断点是分区 0 的 offset 1，两个机组各自的第三次更新。下表使用下一来源位置和两个阶段各自已处理的数量。G1、G2 的先后次序固定。

| 观测点 | 来源 next | 关联 G1 / G2 | 均温 G1 / G2 | 交接槽归属 |
| --- | --- | --- | --- | --- |
| 交接前中断、重开 | 2, 1, 1 | 2 / 2 | 1 / 1 | ASSOCIATE，尚未覆盖 P101 |
| 交接后中断、重开 | 2, 1, 1 | 3 / 3 | 1 / 1 | MEAN，已接管两组集合 |
| 两轮放行同一采样 | 2, 1, 1 | 3 / 3 | 2 / 2 | OUTPUT，分别为 30 ℃ 和 50 ℃ |
| 两轮最终确认 | 8, 3, 5 | 10 / 13 | 8 / 12 | INPUT，可继续读 |

[故障测试](../../worker-service/src/test/java/io/gewu/platform/worker/ingress/StageInterruption.java)先确认前三条，再由独立 JVM 接续并在指定边界调用 `halt(73)`。父进程核对退出码，重新创建客户端和路由器。恢复只读取运行目录与原 Kafka 源，另存的中断快照只用于比较。逐条相等断言包括完整成员的原始位置，能区分同值、同毫秒但位置不同的两次更新。

## 队列曲线

![两次中断、恢复及限速期间的交接槽和归并缓存](queue.svg)

横轴按 CSV 行序在每轮从 1 计数，采样间隔不等。黄色区间为下游未发放计算令牌的连续三次观测，每次后等待 10 ms。每轮 14 个含完整集合的批次共 42 次限速观测。限速时来源位置、组内进度、批次身份与缓存数均保持不变。红线为第 20 次观测，进程退出丢弃两个尚未接管的队首，重开时仍持有原槽。两轮均观测到槽峰值 1、归并缓存峰值 2、合计峰值 3，最终清零。

`waitMicros` 是本次 Worker 打开以来累计等待均温令牌的单调时间，重开归零，不含停机时间。中断后首个批次两轮分别等待 51,559 和 42,867 微秒。停读原因包括等待分区队首 `MERGE_HEAD`、槽占用 `HANDOFF_FULL`、下游限速 `MEAN_THROTTLED` 和等待接管确认 `OUTPUT_UNCONFIRMED`。

## 所有权和上限

- [KafkaStageWorker](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/KafkaStageWorker.java) 由单消费线程驱动。宿主提供受控运行目录、运行身份、授权、原始起点和报文值字节上限。每次 `advance` 最多交接一次。新建和恢复显式区分，原目录由文件锁独占。恢复校验格式、摘要、运行、起点、冻结计划和主题实例，每步重查宿主传入的读权。
- [交接槽](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/PointHandoff.java) 按运行、计划摘要和完整来源位置识别一次扇出。子项与机组由同一冻结快照固定。重试沿用原身份，阶段由槽归属确定。原始位置和待关联输入一起落盘后才算接管。关联阶段一次替换各组最近值和序号。下游按同一机组键读取该版本的成员，缺员只推进关联位置。纯等待或未订阅的报文直接返回对账信息。
- [进度文件](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/PointCheckpoint.java) 在同目录刷盘后原子替换，保留一份正式文件和至多一份临时文件。失败时关闭客户端，从正式文件恢复。输出由宿主按 `BatchId` 幂等接管，确认前可重复读取，只有匹配的 `acknowledge` 能释放槽。宿主未确认时禁止继续拉取。
- 所有机组共用一个槽，慢组会阻塞其他组。每分区最多一个队首，取出一条后槽释放前禁止补读。N 个来源分区合计最多 N 条在途来源记录。扇出最多每组一条更新，最近值每组每泵一条。实测报文值上限为 4096 字节，额外用 256 字节上限验证超限停读。Kafka fetch 大小仅为客户端请求限制，超大首批仍可能由客户端接收。曲线统计应用队列，不涵盖客户端网络缓存和 JVM 总内存。
- 适用范围为同机进程退出、原目录完好且 Kafka 已提交前缀仍可重读。未提交消费组位点。跨主机故障、控制服务写许可、Kafka 事务、外部目标回执分别另行验收。

## 复跑

使用[本机 Kafka 联验准备步骤](../point-routing/README.md#复跑)，从仓库根目录执行。脚本仅启动临时回环实例。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -ntp -f platform/pom.xml -pl worker-service -am test `
  '-Dtest=Point*Test' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B platform/build-support/local-integration/point_routing.py --kafka "$kafkaLibs"
mvn.cmd -B -ntp -f platform/pom.xml verify
```

真实 Kafka 的 3 项测试均通过，包含中断恢复、限速、停机追加、超限停读、事务空位和来源错配。核对 `platform/worker-service/target/` 下的 `stage-progress.json`、`stage-queue.csv` 与同轮 `point-routing.json`。每次主题实例、计划摘要、拉取时机和等待时长可变化，输出顺序和组内进度应相同。
