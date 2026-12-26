# 跨规则点订阅与独立恢复

[任务 #115](https://github.com/dengmawei/multimodal-rule-engine/issues/115) · [点流与最近值](../point-stream/README.md) · [发布与准入](../sampling/admission/README.md) · [百泵链路](../pump-journey/linked/README.md)

## 数据通道接入

1. 控制面为每个运行单独签发许可。宿主按当前命令从 `PreparationLedger.pointBindings` 取得写点范围，用生产分区的 `trackPoints` 打开来源。可显式传入每点允许补读的最近事件数，最小为 1。原三参入口沿用完整可回放历史。源日志仍要求完整前缀，不能用删除 Kafka 日志的方式模拟单点保留。
2. 每个消费运行独占自己的入口日志和写许可。按冻结路由为每个实际点创建一个 [PointSubscription](../../worker-service/src/main/java/io/gewu/platform/worker/commit/PointSubscription.java)。路由包含生产者分区、空间内实际点、来源绑定修订和消费目标阶段、分区。下游 `PartitionJournal.Access` 核验当前许可和输入去向，上游 `PointStream.Access.requireRead` 按消费者运行范围复核读权，包括事务提交前。回调不得反向等待另一分区的锁。
3. 新订阅调用 `start(stream, now)`。首次切点与最近值随下游控制步骤提交，返回值用于初始化，不产生阶段输入。宿主按运行串行调用 `poll(stream, limit)`，每页 1 至 1000 条，步骤正文合计达到 900 KiB 时提前分批。当前页追平后再读新头。点位置独立于阶段输入位置和提交序号，同值新事件、明确失效和自然到期各自接管。
4. 下游日志在同一事务中写入原事件、保留槽 `point-subscription-v1` 和发往目标阶段的 `StageInput`。含义是消费者已持久接管该事件。计算和 HTTP 生效分别查目标计算批、原尝试与回执。禁止由其他算子写此槽。旧日志无该槽时继续按原协议读取。新增路由不得借用其他运行或旧绑定的确认。
5. 暂停时停止领取并按控制面流程撤销原许可。宿主负责在发送前保管原尝试，遇到 `JOURNAL_QUERY_REQUIRED` 后封存会话。更高代次重开原日志，调用 `lookup` 查证原尝试，恢复原输入与责任。用 `resume(stream)` 冻结补读区间，按 `(resumeAfter, resumeThrough]` 补齐。只计算已确认部分。游标不存在时拒绝恢复，禁止退回首次初始化。上游不可用时保留下游状态，其他运行和独立直报可继续。
6. `progress()` 返回原消费者确认。资产观测用 `initial.startAfter`、`confirmed`、恢复区间和生产者连续末页调用 `PointActivity.committed`。宿主提供真实观测时间、代次和窗口序号。沿用原只读 dependencies 接口，页面不能写游标。示例见[资产视图](subscription-view.json)和[Chrome 截图](subscription-replay.png)。

| 失败 | 处置 |
| --- | --- |
| POINT_RETENTION_GAP | 仅暂停受影响的订阅，异常包含实际点及两端都包含的缺失位置。保持原确认，恢复连续历史并重新核权后接管 |
| POINT_ROUTE_CHANGED、POINT_BINDING_MISMATCH、POINT_BOUNDARY_MISMATCH | 核对原生产运行、版本、分区、修订和提交摘要，禁止串换同名点 |
| POINT_SUBSCRIPTION_MODE_MISMATCH、POINT_SUBSCRIPTION_NOT_ATTACHED | 检查首次或恢复意图及当前代次，不能用重开覆盖旧进度 |
| PARTITION_REPLAY_GAP、POINT_SUBSCRIPTION_CONFLICT、POINT_WINDOW_GAP | 停止接管，检查分区原批、原事件和阶段交接，禁止用 Redis 最近值跳过缺失前缀 |

## 2026-12-26 联验

基线 `c9de632`，Worker、资产及页面用例 `5770bb6`。Windows、Java 17.0.19、Maven 3.9.10、Python 3.11.9、Node 24.14.1、Chrome 159.0.8154.113。使用独占回环 Kafka 4.1.2 和新建 MySQL 8.0.46。未写共享环境。

### F4 单点与百泵

[独立进度与输出](point-subscriptions.json)来自 [Worker 联验](../../worker-service/src/test/java/io/gewu/platform/worker/commit/PointSubscriptionIT.java)。U、D1、D2 冻结 V7、p0，P101.dp 绑定 R3。单独的 first 日志检验首次订阅，另一个 D2 副本只做保留故障。U 使用[压差表](../../operator-examples/result-output/verify/joint/joint-clock.csv)的五个 point 行构造发布正文。相对秒为 1、3、4、6、8。原位置 2、4、5、6、7 对应 0.65、0.8、0.75、0.75、0.85 MPa。均温另有补两条的时间线，不混用。

| 运行与动作 | 预期与 Kafka 重开核对 |
| --- | --- |
| U 生产，D1 常驻 | 三批五条。D2 关闭时 D1 已接到 4，最终为 1～5。第 3 和 4 条同值，事件身份不同 |
| first 第 7 秒加入 | 起点 4，初值 0.75，初始化零交接。只接到第 5 条 |
| D2 第 1 条后关闭，第二代恢复 | 冻结 (1,4]。先补 2、3，再写入第 5 条，下一页只补 4，追平后接 5。总计 5，补读 3 |
| 更高代次重开所有日志 | D1、first、D2 的交接正文与生产者逐条相等，空轮询不增加提交。资产窗口按已确认事件计算为 5、1、5，差异 0 |
| D2 故障副本 | 已确认 1，头 5，仅允许补读最近 3 条。缺口 [2,2]，仍只输出 1，原确认与提交头不变 |
| 百泵独立日志 | U 启动前 P062 直报独占 1/40。99 个虚拟点接入后 GA20 为 60，GB20 为 40，均值 0.7975。15 秒 P061 到期后 39 等待，16 秒恢复到 40 和 0.79。关闭 U 后直报继续提交，重开确认 103 个输入位置 |

单点与百泵使用独立 Kafka 主题。单点输出按交接消息核对，百泵此段用测试代码对交接值复算。控制授权、时钟、原尝试保管为测试夹具。另在内存日志注入丢确认、提交前撤权、旧分页、错路由、伪造保留槽及多字节大报文，验证查证、拒绝和分批。

### F4、F5、F6 双模式联调

联调代码 `d48a433`。在 [独立来源](local.json) 和 [混合来源](hybrid.json) 下各启动一套 Kafka、六个实际算子包和两个回环 HTTP 接收端。[浏览器联调探针](../../workbench-ui/tests/acceptance/pump-journey/PumpJourney.java)从本轮保存范围和实际算子输出生成测试绑定，沿用 U、V、H 的 V2、V3、V5。两套均符合下表，差异 0。

| 运行 | 分区重开结果 |
| --- | --- |
| U → V | U 一批 100 条。V 入口第 6 代初始化 99 个点，第 7 代逐点恢复，第 8 代重读 298 批共 100 条交接。按更新身份逐条提取对应已提交原行。直报和两个判定回调独立，V 计算日志共 103 个输入 |
| V → H | 15 秒 P061 到期，GB20 从 40 降至 39，16 秒恢复至 40 和 0.79 MPa。H 入口 6 批，交接 3 条有效和 1 条撤回。H 计算日志共 6 批，含两次定时动作。18 秒等待，20 秒交付保留 16 秒原时间 |
| H → A、B | A 写入一次确认。B 写入后丢失响应，同一尝试查询两次，先未知再确认。两个接收端各生效一次，无重复写入 |

测试探针按冻结样本选择跨点领取顺序，按事件身份关联上游完整行，回调由样本时钟驱动。工作台首页、运行图和回执来自联调适配器。独立故障窗口及首次订阅另见上节。完整分区日志仍是恢复前提，保留窗口只限制点流读取。本轮在受信宿主显式接入，未增加生产环境自动发现或跨机订阅调度。

[验证摘录](checks.txt)记录 Maven 全量 23 模块、950 项，另跑激活、MySQL 准入各 1 项，Java 联调 55 项、前端单测 203 项、Chrome 定向 11 项、开启联调后重跑 4 项。各轮有重合，未累加。两轮 Worker 事件、游标、各步进度和资产视图一致，比较进度时排除了随机尝试产生的批摘要。

### 关联任务和复跑

- #102 点流与 #104 准入分别使用生产实现。实际加载六个 ZIP 后，按激活的输出阶段、正式许可、写点和修订初始化消费者，关闭原准备会话后拒绝继续领取。独占 MySQL 另跑控制和资产联验，16 条命令核清。两轮未共用实例。
- #74 读取资产侧从上述 Kafka 序列和确认区间生成的观测。#45、#76、#89 回归首页、运行列表、缺员定位、压差独立时序和原请求查证。Chrome 通过 Vite 加载工作台，目录、运行和依赖 API 由测试响应。独立页面缺口和仅保留 4、5 的故障窗口仍用既有夹具。未把页面模拟计作真实代理验收。
- GitHub 任务正文的两项硬前置和四项协作项均已关闭。C54 是后续计划项，复核时未找到对应标题的工单。接续时保留原生产切点、来源修订、独立入口分区、原始交接和未决尝试。未验证生产发布、跨机切换、长历史回收、现网授权及全服务双模式代理。没有改动 DDL、外部 API 或部署配置。

从 platform 执行。采用[独占 Kafka 依赖准备](../partition-journal/worker/README.md)，额外放入 slf4j-jdk14 1.7.36。按[准入说明](../sampling/admission/verification.md)准备独占 MySQL 可执行文件和 Python 联调依赖。每步成功后继续。Maven 不并发启动多个反应堆。

~~~powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
mvn.cmd -o -B -ntp -T 2 verify
python -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -o -B -ntp -pl workbench-service -am test '-Dsampling.trial.joint' '-Dtest=SamplingTrialJointIT#samplingWorkerActivation' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 control-service/src/test/scenarios/sampling-admission/verify.py --mysql $env:MYSQLD
mvn.cmd -o -B -ntp '-Pfield-pipeline,member-pipeline' -pl operator-examples/field-calculation,operator-examples/member-aggregation,control-service,workbench-service -am test '-Dtest=FieldPipelineIT,MemberPipelineIT,PointExecutionOwnerTest,PointActivityTest,HttpDeliveryTest,PartitionCoordinatorTest,SamplingTrialsTest,SamplingCompilationTest,PointSubscriptionIT,PointSubscriptionTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -X utf8 workbench-ui/tests/acceptance/pump-journey/compile.py
Push-Location workbench-ui
npm.cmd ci --offline --no-audit --no-fund
node --test --test-concurrency=2 tests/unit/*.test.mjs
node node_modules/@playwright/test/cli.js test pump-journey.spec.mjs assets.spec.mjs run-monitor.spec.mjs -g 'Worker 已提交|实际点失效|百泵补绑|压差独立时序|pressure 读图|首页关注|causes 四类|摘要直达'
$env:PUMP_JOURNEY_LINKED='1'
$env:PUMP_JOURNEY_EVIDENCE='../target/subscription-linked'
node node_modules/@playwright/test/cli.js test pump-journey.spec.mjs
Remove-Item Env:PUMP_JOURNEY_LINKED,Env:PUMP_JOURNEY_EVIDENCE
Pop-Location
~~~

Worker 输出在 `worker-service/target/point-subscriptions.json`。比较 events、cursors 和 trace 各步进度，随机尝试号会改变批摘要。资产测试消费归档 Worker 记录并核对视图。首次构建因路由类型不在公共编码器支持范围内失败，改用完整标识字段后重跑。临时独立测试与 Maven 重编译争用了类路径，作废该轮，后续以串行命令结果为准。
