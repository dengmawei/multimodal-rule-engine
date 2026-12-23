# Worker 执行池与分区调度

[议题 #62](https://github.com/dengmawei/multimodal-rule-engine/issues/62) · [分区事务约定](../partition-journal/worker/README.md) · [标准采样事件](../sampling/README.md) · [受管状态与样包](../sampling/sdk.md) · [构建摘录](build-summary.txt) · [Kafka 回读](scheduler-evidence.txt)

## 宿主接入

[PartitionScheduler](../../worker-service/src/main/java/io/gewu/platform/worker/host/PartitionScheduler.java) 在一个资源域内共享计算池和可靠提交池。由宿主按授权分配构造 `Limits`、`Quota` 和阶段路由。正式运行、试算和回放各用独立资源域。没有新增部署配置键或后台消费入口。控制、来源、外发与恢复不得借用这两个池做阻塞工作。

1. 宿主完成写权、计划、状态版本、受管快照和前驱核验，打开分区独占的 `PartitionJournal`，用 `register` 绑定许可、确认头、不可变快照、分区专用算子和原尝试保管回调。注册数有上限。停稳后同一分区可用更高代次和一致的完整确认头重新注册。旧许可不能入队、取消或交付查证结果。
2. 上游核对空间、来源、原文、分组、重投与顺序。按冻结映射投递 `Event`，业务键取 `Trigger.groupId`，完整采样组可用 `Event.sampling` 生成。阶段输入按连续位置推进，定时动作需自带唯一触发且不推进输入位置。多个生产者竞争时，遇到 `GAP` 必须核对重读或等待缺口补齐。错误归属、旧许可、已停、单条超限分别返回 `MISROUTED`、`FENCED`、`STOPPED`、`TOO_LARGE`。
3. `ACCEPTED` 仅确认本地入队。输入可靠保管及共享来源连续前缀确认仍由上游负责。`FULL` 时保留原输入，按 `status` 的条数、字节和最老等待时间实施背压。Worker、分区和批次按条数及 Event 的 UTF-8 JSON 字节分别限制。在途、失败和未决输入继续计费。候选批另检查编解码上限，Kafka 实际可写大小还须计入日志外层开销及集群限制。算子工作集另受 SDK 与宿主状态配额约束。
4. [轮转器](../../worker-service/src/main/java/io/gewu/platform/worker/host/PartitionRotation.java) 先按空间等权，再按运行权重，最后按分区就绪顺序领取。空间和运行槽位从计算开始占用到本次提交调用结束。计算前预留 I/O 槽，总数为提交线程数与等待额度之和。满载时不再领取，不在调用方执行提交。单分区同时至多一轮，提交返回后才重新登记。
5. `Processor.apply` 每次只接收上一候选和一笔事件，返回新快照及原身份的一个 `Step`。同键顺序合批须显式开启，关闭时第二次遇同键即截批。定时动作独占批次。单轮到达时间预算后在算子返回处让出，不等待凑批。任一步失败整批不安装。算子不得就地修改旧快照或自行外发。
6. `retain` 在提交池先持久保管原输入、批与完整尝试引用。随后直接调用既有 `PartitionJournal.submit`，事务、授权和来源交接复核仍在日志侧。只有原引用匹配且已提交才安装快照与确认头。计算或保管失败进入 `FAILED`，提交调用异常保守进入 `UNKNOWN`，冻结候选，禁止自动重试。宿主隔离旧写入者、以新代次恢复完整日志后，把 `lookup(original)` 的原引用决定交给 `resolve`。确认未提交时从旧头重读，确认已提交时从新头接续，旧代次均不再推进。
7. `cancel` 先关闭准入。尚未提交时协作式丢弃候选，已进入提交时等实际决定。返回计算中、保管中、提交中或未决都不能确认停止完成。`close` 非阻塞关闭全部准入，宿主等待 `awaitTermination`，核对每个分区的未决责任并关闭日志和算子。线程退出不能代替事务查证或外发确认。

## 验证与边界

基线 `9650cd16503311ea9f87fa8933f4860706904908`，代码与测试 `b31f9801a04c5a96b2827722a930e8c132ba1ca2`。2026-12-23 北京时间，Windows 11、Temurin 17.0.19、Maven 3.9.10、Kafka 4.1.2。Worker 及依赖 9 模块 `verify` 共 215 项通过。专项 24 项通过，包含复跑的调度和分区事务单测 18 项、样包构造验证 4 项、样包与调度集成各 1 项。两轮均无失败、错误或跳过。

| 范围 | 输入或注入 | 实际核对 |
| --- | --- | --- |
| [并发与队列](../../worker-service/src/test/java/io/gewu/platform/worker/host/PartitionSchedulerTest.java) | 2、4、6 条计算线程，同数量分区各 25 笔热键计数。首轮用闩锁保证并发，随后批上限 1、4、6 | 各分区分别 25、7、5 批，逐项与顺序计数的完整 Step 相同。另用 4 个生产者竞争 100 个位置，仅 100 笔接纳并推进 |
| 有界与公平 | 单次占满保管槽、分区字节上限和 Worker 条数上限。空间等权、同空间两运行 2 比 1 轮转 | 不超领、不回退调用线程。热、温两个分区轮流领取，低频运行持续获配。核对时间、字节、定时切批和同键开关 |
| 模拟失败 | 内存日志与测试授权。闩锁阻塞一个提交，注入提交前后超时、错引用、错误步骤、保管失败、候选超限 | 另一个有额度的分区完成。计算及保管阶段取消不提交，提交中取消等待决定。超时原头冻结，隔离后分别查得未提交和已提交。旧许可和迟到查证均被拒绝 |
| [样包与真实 Kafka](../../worker-service/src/test/java/io/gewu/platform/worker/host/SamplingSchedulerIT.java) | 使用标准 event-2.json 和 8 组移位同值样本，P001 入口 0.30、出口 1.00。首笔在保管回调暂停，余下 8 笔排队。两轮隔离主题 | 精确样包回调使用真实 VALUE 与 MAP。单条 9 批，合批 1+4+4 共 3 批。两轮重开至第 2 代，逐原尝试确认。9 笔触发、状态变化和下游材料逐笔相等，18 个输出身份唯一，组计数 9 |

真实联验使用独立回环端口、临时 KRaft 数据目录和随机 `gewu-scheduler-` 主题。样本输入映射、许可、原尝试保管及下游路由为测试提供。首次联验在插件加载器内创建 Kafka 客户端导致类加载失败，修正宿主与插件作用域后复跑。真实验证只覆盖本机单节点事务写入和换代回读。未执行生产来源接管、控制授权、原尝试持久保管、Redis 检查点恢复、HTTP 实效、浏览器、代理、整仓构建或生产容量基准。后续接入方按确认头消费分区交接、目标责任和恢复增量，再接正式运行及隔离试算。此次可独立合并执行池、轮转器和联验样例。

## 复跑

在仓库根目录运行。以下仅使用本机 Maven 缓存，测试环境变量 `GEWU_JOURNAL_KAFKA_LIBS` 是显式 Kafka 联验的必需项。逐条检查退出码与对应模块测试数。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$lab = "$PWD\platform\worker-service\target\execution-lab"
New-Item -ItemType Directory -Path $lab -Force
Set-Content -Encoding ascii "$lab/pom.xml" '<project><modelVersion>4.0.0</modelVersion><groupId>io.gewu</groupId><artifactId>execution-lab</artifactId><version>1</version><dependencies><dependency><groupId>org.apache.kafka</groupId><artifactId>kafka_2.13</artifactId><version>4.1.2</version></dependency></dependencies></project>'
mvn -o -f "$lab/pom.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies '-DoutputDirectory=libs'
$env:GEWU_JOURNAL_KAFKA_LIBS = "$lab/libs"
mvn -B -ntp -o -f platform/pom.xml -pl worker-service -am verify
mvn -B -ntp -o -f platform/pom.xml -pl package-service,worker-service -am test '-Dtest=SamplingPackageTest,SamplingPackageIT,PartitionSchedulerTest,PartitionJournalTest,SamplingSchedulerIT' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-Content platform/worker-service/target/scheduler-evidence.txt
```
