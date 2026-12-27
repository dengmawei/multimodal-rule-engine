# 分区执行与跨阶段接管验证 · [#152](https://github.com/dengmawei/multimodal-rule-engine/issues/152)

2026-12-27 北京时间。工作区 `m3-c86-partition-execution`，分支 `dengmawei/m3-c86-partition-execution`。启动时工作树干净，远端无同名分支，HEAD、origin/main、远端 main 均为 `e6b45cb798e964ff460758597b44d1eb481ca64a`。代码和测试提交 `69a1f3bf69ee44b56835c98db2587ca7c49c4394`，本目录单独提交。尚无集成提交，合并候选及主线回归由协调端记录。

| 已关闭前置 | 代码、证据、合入点 | 本次使用 |
| --- | --- | --- |
| [#142 分区规划](../../../execution-plan/PartitionPlanningVerification.md) | 8793380、f6fa381、c9d2be8 | 同版冻结、按摘要重读、按键查归属和逐笔换键 |
| [#144 共享入口](../../shared-ingress/joint-verification.md) | 73a172d、1b407cd、5cfb89c | 分支时间 v2、入口责任原文、按目标重读确认前缀 |
| [#145 事务日志](../../commit-latency/verification.md) | 83a842a、ba990d3、7b6dc06 | 原尝试查证、规范批复用写入及标准方式回读 |

三处合入点均在开工基线的提交历史内。Windows 11 amd64、Temurin 17.0.19、Maven 3.9.10、Python 3.11.9，项目 0.1.0-SNAPSHOT。父 POM、Worker POM、Worker application.properties 和本地 broker.xml 的 Git blob 依次为 `5bd9bb8`、`02661fd`、`9579db6`、`55d3aae`。无新增部署键、表、对外接口或旧帧格式变更。

## 宿主接线

- 在同一个正式资源域创建一份 [PartitionRoutes](../../../worker-service/src/main/java/io/gewu/platform/worker/host/PartitionRoutes.java) 和一份 [PartitionScheduler](../../../worker-service/src/main/java/io/gewu/platform/worker/host/PartitionScheduler.java)。按空间、运行、版本提供已授权的冻结计划。入口和计算共用路由，按审定并发和本机可用额度构造 Limits、Quota、Reserves。算子及快照归分区独占。旧两参构造保留原权重和准入语义。隔离试算与旧均温驱动沿用原资源边界。
- 控制短命令使用 control，恢复按验证过的材料字节调用 recover。拒绝时保留原任务，独立线程执行，恢复排队和执行均占用申请额。权重 1 运行共享最低条数与字节保留，较高权重的有效连续轮数上限为 maxBurst。机会保证适用于有可用槽、前驱明确、持续就绪的运行，不保证无限期阻塞时的完成时限。queues 给出全池占用，service 记录单许可领取轮次、就绪等待、计算和提交阶段累计时间。提交阶段含排队和保管。
- 调用方用稳定消息号区分同次触发的多端口输出。上游 Step.downstream 随计算批可靠追加，计算池先按原步业务键、触发、目标阶段和载荷摘要检查冻结映射。只允许上游确认后接管。每个换键目的分区由宿主另配独立许可和事务日志，以 [StageInbox.start](../../../worker-service/src/main/java/io/gewu/platform/worker/ingress/StageInbox.java) 绑定计划与目的，状态版本 stage-inbox-v1。使用 Worker 的 PartitionBatch 原边界，不能拿其他编码的帧摘要替代。
- 提供全部预期上游的已恢复日志、原接管尝试和实时授权回调。独立交接线程轮转调用 advance，每次最多扫描一个原批、登记一个目标项。SCANNED 表示该批没有目标项，EMPTY 仅表示这轮读至当前头。接管记录包含上游完整边界、代次、整批交接序号、原业务键、触发、路由及原载荷。接管日志固定汇合顺序，重开按原记录逐笔回查，重分批、异文、缺源或错路由均停止。
- 目标日志的 Access.requireAccepted 必须调用 inbox.requireAccepted，目标通过 IngressTarget.offer 逐笔入队，FULL 保留队首。只认 reconcile 核实的已提交前缀。原尝试由宿主持久保管，未知时隔离旧会话，重开查证。接管原批只有明确未提交才可按原步重做。取消后需等待决定，UNKNOWN 须 resolve 后才能换权。停止单个分区时关闭已停稳日志再 unregister，其余分区继续。保留全部恢复前缀，不能凭本地入队或暂时读空裁剪日志。

## 专项实测

16:13:03 结束的[专项摘要](selected.txt)共 67 项，规划 11、样包 4、控制 2、Worker 50，均为零失败、错误和跳过。以下为同一代码提交的受控验证，测试数与全量构建重叠。

16:20:34 结束的[全量 verify](verify.txt)通过全部 24 个模块，按 Surefire、Failsafe 模块汇总共 1,084 项，零失败、错误和跳过。含 Worker 132、控制 188、工作台 177、工程验证 58+7，其中 EngineeringGuardsTest 8 项。复跑文档初稿曾遗漏测试选择器，已修正并回读两份报告，17 类与原命令逐项一致。另删去一份日志副本中的 StageInboxIT 报告行，脚本检出缺类。

[逐键顺序](partition-order.csv)与[队列记录](partition-queues.csv)来自 [PartitionExecutionTest](../../../worker-service/src/test/java/io/gewu/platform/worker/ingress/PartitionExecutionTest.java)。16 个冻结成员，按等成本负载规划，1、2、4、8 档分别使用独立的 v2 入口日志和相同的 160 条位置序列。控制时钟 200 ms，首收 150 ms，事件时间 100 ms。入口按分支携带原文与接管序号，计算为不可变逐键计数，日志存储用内存夹具。均匀每键 10 条，40% 样本中 P0 占 64 条，单键极限全给 P0。

计算与提交各 2 线程、提交等待 6，空间及运行槽各 8，单批最多 8 条、64,000 字节、5 秒，允许同键连续。每分区及全池上限均为 256 条、2,000,000 字节。首轮保管阻塞，到 160 笔全部排队后采集各分区条数、字节和最老年龄，再放行采集领取轮次、阶段耗时及剩余量。各列按 1、2、4、8 分区排列，批数受自然调度时机影响。

| 输入 | 最忙分区排队条数 | 总领取轮次 | 结果 |
| --- | --- | --- | --- |
| 均匀 | 160 / 80 / 40 / 20 | 20 / 21 / 23 / 30 | 16 键逐笔一致 |
| 40% 热键 | 160 / 109 / 83 / 70 | 20 / 21 / 23 / 28 | 热键连续，其他 15 键均推进 |
| 100% 同键 | 160 / 160 / 160 / 160 | 20 / 20 / 20 / 20 | 单写，未拆键 |

12 轮共 1,920 笔，45 行分区观测。每轮位置覆盖 0 至 159，逐键触发身份、顺序和状态计数与单分区相符，最终各分区积压和全池字节均为 0。另在隔离副本交换同键两行、替换二分区一条触发身份、将一个队列剩余量改成 1，脚本分别报 count、baseline、backlog，均非零退出。

| 预期 | 实测 |
| --- | --- |
| 提交占满不阻塞控制、恢复和最低权重准入 | 单计算、单提交、无等待，8 条容量保留 1 条和 1,024 字节。高权重占 7 条后第 8 条 FULL，低权重仍准入。maxBurst=3，前三轮高权重，第四轮低权重。控制线程仍可用。恢复申请 90/100 字节时拒绝另 11 字节，完成或异常均归还 |
| 旧会话不得越过未决前驱 | 提交落地后撤权，调度保持 UNKNOWN，快照未安装，公共提交槽归还。原尝试查清才允许释放。目标首笔在提交中取消，另 4 条仅排队。换代后从 1 接到 5，旧许可被拒绝 |
| 跨阶段重投防重、错误停止 | [交接测试](../../../worker-service/src/test/java/io/gewu/platform/worker/ingress/StageInboxTest.java)覆盖双端口、无输出步和同池上下游，错误路由在原尝试保管前拒绝。缺来源、替换原批、撤销读权、伪造目标输入被拒。写前中断与写后丢确认分别查得未提交和已提交，未提交禁止抢先换源 |
| 汇合后重开保持原接管序和独立目标前缀 | [四日志 Kafka](stage-inbox-kafka.txt) 独立两份上游、一份接管、一份目标，代次 1 使用 REUSE_CANONICAL，接管 B1 A1 A2 B2，目标只确认 2 条。代次 2 用 STANDARD 反向注册来源，查得原接管已提交，重开前四项次序不变，从原批内继续 A3，目标 2→5，重复扫描为空 |
| 既有消费方保持逐次结果与查证 | [压差样包及 Kafka](scheduler-evidence.txt) 单条 9 批与 1+4+4 三批逐步相等，9 组、18 个唯一输出。SharedIngressIT 核到 11 个唯一效果，BranchIngressIT 重开 next=2、进度和截止均为 10。KafkaBatchLogIT 两种编码原批查证与旧写者隔离通过，HttpDeliveryIT 四项含独立回环 HTTP 及换权查证 |

### 失败记录及适用边界

- 首轮新增测试编译因两种 Candidate 通配导入歧义失败，改显式导入。下一轮把新路由套在旧入口日志上被 INGRESS_HISTORY_CONFLICT 拒绝，改为每档独立建日志。接管起点直接交给 PlanningFingerprint 的 Worker Partition 不在通用 DTO 范围，改用空间、运行、版本、阶段和分区完整五字段。未调整原校验。旧入口验证通过后又接入 v2 分支并按原始采样位置复核。
- 真实持久化仅覆盖独占回环单节点 Kafka 的事务和重新打开日志。授权、原尝试保管、部分输入和故障注入由测试宿主提供。接管使用本机可读的完整上游日志，交接索引随历史增长。未验证跨机、日志裁剪、真实控制授权、Redis、生产来源及目标、代理、浏览器或持续容量。不改变原温度路径、控制面自动装配和外发协议。
- 联调时由正式宿主按授权装配共享池、独立接管日志和保管回调，接入实际算子、分阶段观测、恢复和换版。在同一候选复跑下列命令，特别核对上游换权、下游撤权、积压重读与原结果身份。远端 main 后续已到 `fea59ddb1da4c3a4efe5d4c1932c99a5e7363b80`，包含 #150 和 #151，其中 KafkaBatchLog 有更新，本分支未纳入。未操作主线、议题或工作区关闭。

## 复跑

从仓库根目录进入 platform。使用本机已准备的 Maven 缓存，Kafka 4.1.2 测试夹具仅启动独占临时 KRaft 和随机回环端口。按顺序执行并逐项核验退出码。

~~~powershell
Set-Location platform
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
$libs = "$PWD\target\kafka-libs"
mvn.cmd -o -B -ntp -f build-support/local-integration/broker.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DoutputDirectory=$libs"
if ($LASTEXITCODE) { throw 'broker' }
mvn.cmd -o -B -ntp -f build-support/local-integration/broker.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy '-Dartifact=org.slf4j:slf4j-jdk14:1.7.36' "-DoutputDirectory=$libs"
if ($LASTEXITCODE) { throw 'logging' }
$env:GEWU_JOURNAL_KAFKA_LIBS = $libs
mvn.cmd -o -B -ntp -pl package-service,control-service,worker-service -am test '-Dtest=LogicalPartitionPlanTest,PartitionPlannerTest,IngressPlannerTest,BranchTimelineTest,SharedIngressTest,BranchIngressIT,SharedIngressIT,PartitionJournalTest,KafkaBatchLogIT,PartitionSchedulerTest,PartitionExecutionTest,StageInboxTest,StageInboxIT,SamplingPackageTest,SamplingPackageIT,SamplingSchedulerIT,HttpDeliveryIT' '-Dsurefire.failIfNoSpecifiedTests=false' *> target/partition-selected.log
if ($LASTEXITCODE) { throw 'selected' }
python -B -X utf8 docs/worker-execution/partition-verification/check.py worker-service/target target/partition-selected.log
if ($LASTEXITCODE) { throw 'order' }
Remove-Item Env:GEWU_JOURNAL_KAFKA_LIBS
mvn.cmd -o -B -ntp verify
~~~

[独立复核脚本](check.py) 不传参数时检查本目录归档。专项命令允许依赖模块没有指定测试，脚本另从本文命令读取 17 类清单，逐类比对当前日志，空跑、缺类、重复、跳过、失败或总数少于 67 均拒绝。归档文本只统一换行，构建摘要截取实际报告行。顺序比较只约束每键，分区间无全局排序要求。原始时间来自 System.nanoTime 的差值，受同机调度影响，不能据此估计吞吐或生产 P99。
