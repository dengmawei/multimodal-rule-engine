# 分区提交、失联查证与接管

[工单 #20](https://github.com/dengmawei/multimodal-rule-engine/issues/20) · [分区契约](../partition-commit.md) · [本轮原始记录](partition-progress.json)

## C16 事务与分区进度

2026-12-20 在本机独占 Kafka 4.1.2 上执行[故障联验](../../control-service/src/test/java/io/gewu/platform/control/persistence/KafkaPartitionJournalProbe.java)。两个独立消费者都读到末端。允许读未提交记录时，业务序号依次为 1、2、3、3、4。只读已提交时，序号为 1、2、3、4，中止的 offset 6 不可见。表中不列授权记录及事务标记。

| 来源 offset | 日志 offset | 代次 | 提交序号 | 阶段下一位置 | 状态替换 | 待交付均温 |
| --- | --- | --- | --- | --- | --- | --- |
| 700 | 2 | 1 | 1 | 21 | P101 = 10 ℃ | 缺 P102，无输出 |
| 701 | 4 | 1 | 2 | 22 | P102 = 40 ℃ | 25 ℃ |
| 702 | 10 | 2 | 3 | 23 | P101 = 20 ℃ | 30 ℃ |
| 703 | 12 | 2 | 4 | 24 | P101 = 30 ℃ | 35 ℃ |

1. 第 3 帧已获 broker 收件确认，提交前退出进程（73）。重开仍在第 2 帧，原请求为 UNKNOWN。原 Worker 无法创建后继。
2. 接管后第 3 帧提交成功、返回前退出进程（74）。按新帧完整引用查得 COMMITTED。相同请求重发未追加，旧帧与新帧的交付身份一致、帧摘要不同。
3. 第 4 帧模拟提交响应丢失。控制会话停写且禁止换主，Worker 保留原候选。重开按原摘要查得 COMMITTED。逐帧比较重读材料与 Worker 原材料，包括原报文、状态增量、交付责任和正文。

## C17 归属代次与拒绝

worker-b 从 worker-a 继承第 2 帧的完整边界，阶段位置为 22。代次从 1 升到 2 后，旧第 3 帧查证为 NOT_COMMITTED。旧 Worker 迟到、按原帧再试、冒用新许可、重发已提交第 2 帧，四次均返回 PARTITION_FENCED。过期的调度指令也被拒绝。新 Worker 继续提交 702、703，重开后仍持有代次 2。

另保留一个仍缓存代次 1 的旧控制会话，向其提交迟到帧。Kafka 返回 `InvalidProducerEpochException`，旧会话随即停写，第二次请求在本地被拒。新旧路由会话从交接槽的同一前缀生成的第 3 份材料完全一致。

全量 Maven verify 的 20 个模块通过，共 719 项测试，失败、错误和跳过均为零。上述真实 Kafka 子进程故障联验独立运行。

## 提交边界

- [Worker](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/PointCommit.java) 从已关联的机组更新提取一条泵贡献的替换值。输入保留原报文，输出保留有序责任和目标正文。宿主按已接管的输入顺序提供阶段位置，来源 offset 只参与触发身份。缺员没有输出时，状态与位置仍然占一帧。
- [提交会话](../../execution-plan/src/main/java/io/gewu/platform/plan/PartitionSubmission.java) 在发出请求前保留候选。宿主须持有[交接槽](../stage-handoff/README.md)及原请求，超时后继续查原引用。已提交时先应用状态，再用当前头和有效许可恢复调度。多组扇出分别提交，全部确认后才能释放来源槽。
- [控制服务](../../control-service/src/main/java/io/gewu/platform/control/application/PartitionCoordinator.java) 将授权变更和业务帧写入同一有序日志。调度器用预期代次和完整继承头换主。认证层提供 Worker 身份，控制侧提供空间读权、实时写许可和已接管输入。日志写前和 broker 确认收件后都核对授权，事务结束前保持分区互斥。旧持有者可在读权内查询自己原来的帧，不能通过查询、迟到的调度或历史重试取得写权。
- [Kafka 日志](../../control-service/src/main/java/io/gewu/platform/control/persistence/KafkaPartitionJournal.java) 每事务写一条完整记录。分区进度由帧中 nextPosition 确定，不额外提交来源消费组位点。控制进程重开时，以固定事务身份隔离旧生产者，冻结高水位，再以 read_committed 回放至该位置。日志起点丢失、集群或主题实例变化、链断裂、材料校验失败或未读到冻结末端都会阻止开放分区。
- 写入或提交异常后该会话停用。重开后原帧完整引用命中才答复 COMMITTED。未命中且原代次仍可能落地时答复 UNKNOWN。已有同序号的另一帧或已持久换主后才可排除迟到写入。旧 Worker 即使取得 NOT_COMMITTED 也不能用失效许可重算。

## 适用范围与复跑

本次为 Java 17 宿主组件联验，使用两个独立 Worker 提交会话及独立控制子进程。输入为 G1 前四条样本，来源位置 700～703 为样例映射。控制侧依据独立读取的原样本核对候选。Kafka 仅承担分区提交，原有来源消费和事件时间运行链路保持原配置。未启动跨机 RPC、Redis 投影或外部交付。

每个逻辑分区独占一个物理日志分区。由受信任宿主固定集群、主题实例、分区映射和序号零边界，只有控制面持有写入及事务初始化权限。保持禁止压缩、禁止按时间和容量删除、禁止重建主题。当前实现保留全部帧并在重开时全量回放，适用于有界运行。扩展到长时运行前须另行验证检查点、未结责任和回收策略。

在 Windows 上按[本机联调说明](../point-routing/README.md#复跑)准备 Python 依赖和 Kafka 4.1.2 的 libs，在仓库根目录执行。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
python -B platform/build-support/local-integration/partition_commit.py --kafka "$kafkaLibs"
mvn.cmd -B -ntp -f platform/pom.xml verify
```

脚本先生成并断言 Worker 材料，再创建独占回环 KRaft 实例，核对集群身份后创建临时主题。两份测试报告和两份输出都必须为本次新生成，跳过、连接失败或缺少子进程退出证据均失败。比较 `platform/control-service/target/partition-progress.json` 中的序号、代次、贡献和责任。集群、主题和许可身份每次不同，依赖许可的帧摘要随之变化。
