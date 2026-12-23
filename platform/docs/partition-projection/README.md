# Worker 分区状态恢复与 Redis 投影

[任务 #71](https://github.com/dengmawei/multimodal-rule-engine/issues/71) · [分区批日志](../partition-journal/worker/README.md) · [执行池](../worker-execution/README.md) · [联验记录](projection-evidence.txt) · [构建摘录](build-summary.txt)

## 接管与接续

1. 受信宿主按固定物理绑定和受控零号切点打开 `KafkaBatchLog`，用更高代次隔离旧生产者。先查原尝试，未决时保留原输入并停领。每个执行分区分别核对空间、运行、版本、阶段、分区和状态编码。日志中换权记录不占业务序号，缺批在授予新写权前按包含两端的区间抛出 `PartitionHistory.Paused`。
2. 宿主将独立保存的 `Checkpoint` 清单与快照原文交给 [PartitionProjection](../../worker-service/src/main/java/io/gewu/platform/worker/commit/PartitionProjection.java)。[PartitionSnapshot](../../worker-service/src/main/java/io/gewu/platform/worker/commit/PartitionSnapshot.java) 核对规范字节、摘要、状态编码、完整前驱和 Kafka 中原批的结果边界。逐批应用到冻结目标，再复核实时许可与头。输入推进阶段位置，定时动作只占提交顺序。恢复过程只消费变更，原批的点、下游、目标责任和查证材料继续由日志持有。
3. 首次运行或明确选择从零完整重建时可用 `PartitionSnapshot.initial(journal)`。缺失或不符的清单和正文会暂停，不能从 Redis 推导清单。运行中由宿主独立线程调用 `projection.checkpoint()`，持久化 `snapshot.bytes()`、核实可读后再发布 `snapshot.checkpoint()`。清单必须来自受信存储。新基点发布前保留旧基点和连续日志。快照只保存有值的 STATE、TIMER 槽，按类别、节点、业务键和槽位排序。空字节串保留，空引用删除。
4. [PartitionScheduler](../../worker-service/src/main/java/io/gewu/platform/worker/host/PartitionScheduler.java) 的 `registerRecovered` 绑定同一会话、许可、确认头和快照解码器。宿主按状态版本解码，不调用历史算子。原有 `register` 路径保持兼容。确认后只通知独立投影池，每分区至多排一个任务，合并通知仍逐批应用变更。提交未知禁止通知或重做。接管前先停稳旧调度，查清原尝试，等待投影任务退出后由宿主关闭旧资源。

## 积压与故障处置

[RedisPartitionMirror](../../worker-service/src/main/java/io/gewu/platform/worker/commit/RedisPartitionMirror.java) 使用 `gewu:worker:state:` 加完整分区身份摘要，与旧机组镜像隔离。一个分区一个哈希。增量脚本比较许可、编码和完整前驱，按批内顺序增删各槽并设置新头。全量核对时读取整份镜像，差异按实读头条件替换并回读。镜像只作缓存，计算从已提交候选或 Kafka 恢复，不能以缓存确认输入、点或交付。

| 观察 | 动作 |
| --- | --- |
| 落后、断连或写应答丢失 | 宿主显式传入正整数 `maxLag`，单位为提交批。计算头减最后确认写入序号小于上限时可继续一批。冷接管 Redis 不可读按零计，重启不能续发额度。只有连接异常允许离线降级。 |
| 达到上限 | 分区进入 `PAUSED`，保留排队责任，新输入返回 `FULL`。异步写入释放额度后仅唤醒原许可当前队列。未决、取消、已换代队列不能唤醒。 |
| 缺键、回退、陈旧字段、断线恢复 | 宿主用独立 I/O 线程定期及重连后调用 `refresh()`，即使没有新提交也检查全量。核对 `status().failure()` 和 `applied()`，调用 `resumeProjection(permit)` 重新检查额度。失败不能声明已追平。 |
| 旧代次、条件冲突、头无法解析、执行池拒绝 | 停止继续领取，核实当前许可、原日志、镜像归属和容量。禁止旧持有者覆盖更高代次。无法证明归属时由运维隔离问题键后重建。 |
| 基点损坏、缺批或来源不可证 | 保留输入、旧镜像和责任。恢复原材料或使用更早可验证基点及完整日志再接管，不能跳到最新采样。 |

宿主提供有界投影池（饱和抛出 `RejectedExecutionException`，禁止调用线程代跑或静默丢弃）、有限连接超时和受权 Jedis 客户端。沿用分区批日志的有界运行条件，重开仍需全量日志。单份快照按 `WorkerPreparationCodec.MAX_BYTES` 限制导出，状态容量由宿主控制。未新增部署配置、服务启动入口、数据库迁移或自动回收。

## 复跑

在仓库根目录使用 Windows PowerShell、Java 17、Maven 3.9.x。按[日志联验步骤](../partition-journal/worker/README.md)生成 Kafka 4.1.2 依赖目录。可在测试用临时 POM 补充 `org.slf4j:slf4j-jdk14:1.7.36` 以保留 broker 日志。另将 `$redisServer` 设为已授权的本机 Redis 服务端可执行文件绝对路径。两个测试环境变量仅供显式 IT 使用，无默认值。每轮使用独立回环端口、临时目录和随机 Redis 口令，禁止连接共享实例。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:GEWU_JOURNAL_KAFKA_LIBS = "$PWD/platform/worker-service/target/journal-lab/libs"
$env:GEWU_TEST_REDIS_SERVER = $redisServer
mvn.cmd -B -ntp -o -f platform/pom.xml -pl worker-service -am test '-Dtest=HttpDeliveryTest,HttpDeliveryIT,PartitionProjectionIT,PartitionProjectionTest,PartitionJournalTest,PartitionSchedulerTest' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-Content platform/worker-service/target/projection-evidence.txt
mvn.cmd -B -ntp -o -f platform/pom.xml verify
```

先核对本轮 Maven 成功和各类测试数量，再读本轮记录。全量构建不自动启动外部进程联验。

## 实测与差异

首轮基线 `d2c4ade3c4b99d1bdb6c2cd2310f0eba83097622`，受测代码 [39e2634](https://github.com/dengmawei/multimodal-rule-engine/commit/39e2634e659acb5c683a2e70d573a98998e8b594)。2026-12-23 北京时间，Windows 11、Temurin 17.0.19、Maven 3.9.10、Kafka 4.1.2 回环单节点、Redis 5.0.14.1 Windows 版。首轮专项 25 项通过，无失败、错误或跳过。

[单元用例](../../worker-service/src/test/java/io/gewu/platform/worker/commit/PartitionProjectionTest.java) 使用内存日志和可控执行队列。检查损坏正文、异版本和异前驱拒绝，同槽空值与定时器删除，写入后丢响应，投影池拒绝与撤权。按单批一笔把 3 笔压进同一队列，投影未执行时只计算前 2 笔，保留第 3 笔。释放投影任务后自动接续，计算与增量应用各 3 次。

首轮进程联验使用真实事务、独立主题、真实 Redis 和无去重的回环 HTTP 计数目标。控制授权为测试替身。输入与交付内容预置，测试只在初始提交后按原责任发送请求。快照写入本地文件，清单在测试进程内独立保管。

| 演练与预期 | 实测 |
| --- | --- |
| p0 从阶段位置 20 开始。批 1 只写 10，批 2 顺序写 40、20。镜像回退至批 1 或删键都应恢复两个成员 | 两次均到序号 2、下一位置 23，值为 20、40 |
| 强制停止 Redis，允许落后 2 批。继续写入 30、32，不再允许第 5 批 | 实际捕获连接中断，镜像最后确认序号 2，Kafka 头 4，继续领取被拒 |
| 第二代在离线时从批 1 的清单、文件和后续三批接管。重启空 Redis，独立恢复 p1 | p0 在离线时已恢复 32、40 并保持暂停。重连后 p0 到 4 / 25，p1 从 80 到 1 / 81，值 75。旧许可全量和增量均被拒 |
| 故障副本只写批 1 和 3，原批 3 仍引用批 2 | 报 `PARTITION_REPLAY_GAP`，区间 [2, 2]，Redis 原文保持不变。另注入多余字段，核对时已移除 |
| 第三代重开，逐批比较原内容，重建不增加点、目标责任和请求 | 4 个原批完全一致，2 条点更新、4 份交付责任，重建前后 HTTP 请求体依次均为 25、25、30、30 |

首轮 Kafka 进程在就绪前退出，未取得业务证据。原日志缺少 SLF4J 实现，退出根因未确认。补充测试日志依赖后在全新集群完整复跑，表内结果来自受测提交的成功轮次。

首轮全量 Maven `verify` 的 23 个模块构建成功，Surefire 与 Failsafe 合计 894 项，失败、错误、跳过均为 0，含工程约定检查。专项测试中 24 项与全量重合，另有 1 项显式进程联验。

## 合入双目标交付后的复验

主线 `115e775` 同时修改了批日志和分区调度。[集成提交 2e4a0d1](https://github.com/dengmawei/multimodal-rule-engine/commit/2e4a0d1581aea22c571a5c195af4e63f02e0f862) 保留交付 `THROTTLED` 和投影 `PAUSED` 两个状态。二者均拒绝新输入并支持取消。交付额度恢复不能越过投影暂停，投影回调也不能唤醒交付限流。预留和回执继承原计算头，不计入投影积压。

[接管联验](../../worker-service/src/test/java/io/gewu/platform/worker/commit/PartitionProjectionIT.java) 改用 [Worker 正式交付组件](../http-delivery/worker/README.md) 和两个独立回环对端，重跑上表全部故障。[实读记录](takeover-evidence.txt) 包含批 2 成功交付后、删键重建后、第二代接管重连后、第三代重开后的四次核对。每次主动轮询 A、B 均为空闲；各端请求正文依次为 25、30，原始请求和生效记录各 2 条。逐个效果比对原回执编号，未决和待发均为零。计算批仍为 4 个，点更新仍为 2 条。专项 33 项通过，失败、错误、跳过均为 0。

集成提交全量 Maven `verify` 通过 23 个模块、901 项测试，无失败、错误或跳过。专项与全量重合 31 项，另含 2 项显式进程联验。随后主线 `26ab478` 的资产联验改动与本次 Worker 文件无交集。

## 影响与交接

沿用原 Kafka 记录格式，缺批增加结构化暂停信息。未修改旧机组协议或 HTTP 派发。C67 接入时须按计划版本提供快照解码、原尝试查证、清单持久保管、投影池、刷新周期和额度。C51 对照运行时应按分区核对完整头与责任，使用独立资源域。此次没有验证生产控制面授权、跨机 Worker 故障切换、外部业务点落库、第三方 HTTP 持久化、长历史回收、多节点容灾、浏览器或代理。
