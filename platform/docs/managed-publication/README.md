# 多目标发布和虚拟点接续 · [#170](https://github.com/dengmawei/multimodal-rule-engine/issues/170)

2026-12-27 北京时间。仓库 `dengmawei/multimodal-rule-engine`，工作区 `m3-c99-publication`，独立分支 `dengmawei/m3-c99-publication`。启动时工作区干净，远端无同名分支，HEAD、origin/main 和远端 main 均为 `d5b4563157e7ffc23990092ab45d9fa36d0201e5`。代码及测试 `5ccd4f8cce045f65ce187e3863f362244fa6a2dd`。用 `git log -1 --format=%H -- platform/docs/managed-publication` 回读证据提交。集成提交和合入后主线回归待协调端记录。17:56 回读 main 已到 `ec0535e50c125ee3e32141da2de9ec2cd08d7c29`，与本次基线在 worker-service 下没有差异，本分支保持原基线。

## 前置核对

四项议题均用 gh 回读 CLOSED，合入点逐一通过 `git merge-base --is-ancestor`。本次重新生成样本和跑专项，保留前置原记录。

| 前置 | 实现、证据、合入 | 本次使用 |
| --- | --- | --- |
| [检查点与恢复](../runtime-recovery/README.md) #150 | a77bf65、9ec4898、f1ad4c3 | 持有原基点和交付前缀，从 Kafka 按原帧恢复发布状态和下一动作。另跑 Redis 缺件、损坏、缺批和换代 |
| [分目标交付](../target-delivery/README.md) #151 | a35d4f7、db69917、fea59dd | 整批预留、逐绑定登记、原尝试 GET 与独立交付日志换代。另跑双 Kafka 和背压反例 |
| [准入与编译](../../package-service/src/test/scenarios/plan-admission/Verification.md) #153 | 23b5c92、f9291b1、6f41ac9、f59b15d、13ab954 | 复跑包准入和编译正反例。使用冻结逻辑分区的 handoff 和 requireFrame，压差配置、源契约、授权快照和进程许可由测试提供 |
| [同泵关联与均温](../../operator-examples/member-aggregation/verification/README.md) #159 | 5df6ed2、af9593c、6683972 | 复跑四个精确包。单条和最多四条合批回读的 13 步字节一致，SHA-256 与上游 pressure.txt 一致 |

## 实测对照

[逐笔回执、点投影和订阅收据](publication-receipts.txt) · [独立复核脚本](verify.py) · [构建与失败记录](checks.txt) · [受控样本](../../worker-service/src/test/java/io/gewu/platform/worker/commit/ManagedPublicationTest.java) · [回环联验](../../worker-service/src/test/java/io/gewu/platform/worker/commit/ManagedPublicationIT.java)

从 [JointOutputIT](../../operator-examples/field-calculation/src/test/java/io/gewu/platform/worker/host/JointOutputIT.java) 本轮真实 Kafka 已提交回读中取 P101。0 秒 0.70 MPa 只预热。位置 2、4、5、5、6、7 中重投 5 被去重，6 是新采样，7 两点同报。以回读的点正文还原五条受控 Emission，保留原位置、时间、单位和数值，使用独立测试运行范围、触发和目标。源包原调用与新宿主调用分两段执行。第二段 v2 计算、交付日志、点投影以及两个下游均使用独占 Kafka 主题。

| 检查 | 预期 | 实际 |
| --- | --- | --- |
| (0,10] 秒逐次 | 5 次 | 0.65、0.80、0.75、0.75、0.85 MPa |
| 变化 | 4 次 | 0.65、0.80、0.75、0.85 MPa |
| 周期 | 第 5、10 秒共 2 次 | 原 4、8 秒的 0.75、0.85，保留原输出身份。首值前无正文，恢复后下一动作为 15 秒 |
| 目标实效 | 11 个不同效果，丢回执只查原尝试 | HTTP 对端记录 11 PUT 和 1 个无正文 GET。变化首笔返回 204 后同键后继等待，其他两端完成 7 笔。交付日志第 2 代按同一次尝试查证，11 笔均只有一次发送且已确认，未决和积压为零 |
| 计算恢复 | 5 笔采样和 3 次时钟，原状态与待办一致 | Kafka 重读 8 帧，校验起始文件检查点、原交付锚和每帧状态摘要。通道下一位置 5，重触发 10 秒无新增 |
| 点投影 | 5 笔值，含同值新采样 | 1、3、4、6、8 秒逐值与逐次相同。未知提交证明和替换交接正文被拒。23 秒到期单列第 6 笔，换代回读 EXPIRED、无值 |
| 首次和接续 | 首次只读切点，恢复补缺口 | 新订阅在位置 4 初始化 0.75，只接管 5。D2 由 1 重开，先补到冻结头 4，再接 5，随后独立接管到期 6，新订阅仍为 5。撤权同时拒绝取页和收据 |
| 修订与换版 | 同值定稿可见，旧版不可倒写 | 过程修订 1、2 同值，变化仅发首次，周期读取修订 2，修订 3 定稿三端各一次，随后同刻 tick 无重复。旧修订、异文、重开定稿、跨版误恢复和跳过周期均拒绝。仅换逐次绑定，变化摘要和周期头保留 |
| 防环与授权 | 禁止自环、多跳环、重复写点、越权 | 自环和三点闭环被拒，无环链通过。复跑原控制面依赖检查、点准入、订阅中途撤权和保留缺口 |

独立脚本按固定输入重新计算结果、效果、原尝试和点事件身份，核对载荷摘要与两个消费者位置。内存替换 GET、恢复起点、点序号和计划时刻均被拒。结果包映射 3 项、压差和旧输出专项 17 项、最终联合专项 96 项分别通过，各组失败、错误和跳过均为 0。全仓 Maven verify 在 18:00:09 成功，27 个模块，按测试汇总行合计 1165 项，失败、错误和跳过均为 0。包含 Worker 166 项和工程约束 8 项。测试组有交集，计数分列。

## 宿主接线与边界

- [PublicationPanel](../../worker-service/src/main/java/io/gewu/platform/worker/publication/PublicationPanel.java) 每个受管源端口和业务键一份。按稳定面板和目标生成绑定节点。配置用 Selection 列表，fields 从目标字段名映到源字段名。目录、写点和上游依赖由受信宿主从已批准的发布取回。配置不授予写权。只有明确的标量和匹配单位通过。旧 result-output ZIP、单目标节点、集合配额、已有日志及状态格式不变。
- [ManagedPublication](../../worker-service/src/main/java/io/gewu/platform/worker/publication/ManagedPublication.java) 接收 ManagedTimeHost.Emission 和原端口序号。追加按原触发识别，窗口仅接收同键有序、不重叠的完整 UPSERT，要求 resultId、revision、stage、start、end、asOf 与原变更一致。默认 FINAL_ONLY，UPDATES_AND_FINAL 只筛选过程快照，定稿直接登记并清除周期缓存。无可用标量清空缓存、撤销有效点。点只收逐次标量，窗口只写定稿值。
- 宿主按源前缀去重，先按冻结计划对齐首个 tick，随后把 pendingActions 与算子待办一并持久化。状态装入分区工作集，交付原文按 payloadRef 保管。合批时统一计算下标和同触发各端口结果，按冻结路由登记点 handoffs。先 reserve，再提交原批，未决只查原引用。只有权威确认后安装状态并 scan。原绑定在途及未结交付仍归原日志。授权同源换版才调用 transfer，不能用新计划直接解旧状态。
- 将已提交证明和原点正文交给 pointStep，受信点分区连续接管，调用 preparePoints 并与点投影同批提交。PointStream.requireAcyclic 可核完整冻结边集，开流另核本地边。跨规则并发发布的全局防环、唯一生产者和实时授权仍由控制与资产侧负责。订阅的 receipt 证明下游日志接管，不证明后续业务执行。
- 已验证单机回环 Kafka、HTTP 和文件检查点。Redis 由独立 RuntimeRecoveryIT 实测。新路径的原文库、授权、CodecRef、时钟、存储配额和未决引用保管使用测试夹具，未模拟整机断电。未执行生产环境、真实控制面跨服务装配、主线合并、代理浏览器、长稳或多节点故障。尚需 FE24 和 C103 以同一候选联调配置、正式计划与资源权限、完整分区工作集和点交接持久保管，复查换版在途、全局防环、撤权及进程故障。议题保留待联合验收。

## 复跑

Windows 11 x64、Temurin 17.0.19、Maven 3.9.10、Python 3.11.9，离线缓存。Worker application.properties 的 Git blob 为 `9579db6a17f0d2ce7c7b545dd5bfcf534dc39936`。没有新增配置或数据库改动。Kafka 4.1.2 单节点单副本，kafka_2.13 JAR SHA-256 为 `965af2d9c19be0c169110eb18468a0bee24e24d14071a57c7f8a57bc4d3f990e`。Redis 5.0.14.1 测试 EXE SHA-256 为 `79cd623a9999d75e944e8d2509547ddeee67a2c6c7b88d11d1137eb57fec10a0`。随机主题、分区批尝试和收据边界摘要可能不同。

先按[日志准备](../partition-journal/worker/README.md#复跑)和[恢复环境](../runtime-recovery/README.md#复跑环境)创建 journal-lab 下的 libs 和 redis。进入 platform 执行，每步确认成功。每轮 Maven 用独立临时目录。

```powershell
$lab = "$PWD/worker-service/target/journal-lab"
$env:GEWU_JOURNAL_KAFKA_LIBS = "$lab/libs"
$env:GEWU_TEST_REDIS_SERVER = "$lab/redis/redis-server-5.0.14.1-windows-amd64.exe"
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$opts = @('-B','-ntp','-o','-Dmaven.repo.local=D:/repo')
function Set-PublicationTestDirectory {
  $env:TEMP = (New-Item -ItemType Directory -Path "$lab/tmp-$([guid]::NewGuid())").FullName
  $env:TMP = $env:TEMP
}
Set-PublicationTestDirectory
mvn.cmd @opts -pl operator-examples/result-output -am package '-Dtest=OutputMappingTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -X utf8 operator-examples/result-output/package-operator.py
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
Set-PublicationTestDirectory
mvn.cmd @opts -pl operator-examples/field-calculation -am -Pfield-pipeline test '-Dtest=FieldPipelineIT,JointOutputIT,FieldSemanticsTest,OutputBranchesIT' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 operator-examples/result-output/verify/joint/confirm.py
Set-PublicationTestDirectory
mvn.cmd @opts -pl worker-service,workbench-service,control-service,package-service -am test '-Dtest=ManagedPublicationTest,ManagedPublicationIT,PointStreamTest,PointStreamIT,PointSubscriptionTest,PointSubscriptionIT,RuntimeRecoveryTest,RuntimeRecoveryIT,DeliveryJournalTest,DeliveryJournalIT,TargetHttpTest,TargetDeliveryTest,TargetKafkaIT,OutputBranchesIT,ManagedTimeHostTest,OperatorPlanAdmissionTest,AdmissionServiceTest,PointDependencyGuardTest,PointTrialsTest,PointAdmissionServiceTest,PointAdmissionTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 docs/managed-publication/verify.py worker-service/target
python -B -X utf8 docs/managed-publication/verify.py
Set-PublicationTestDirectory
mvn.cmd @opts verify
```

失败记录保留在 checks.txt。首轮新联验漏传文件检查点的交付锚，重开拒绝 DELIVERY_ANCHOR_UNVERIFIED。修正为开日志时核实 base.delivery()。第二轮 Kafka 与 HTTP 已通过。两轮中的修订单测均从 5 秒跨过 10 秒直接处理 10001 毫秒输入，触发 OUTPUT_TIMER_GAP。保留该拒绝断言，按原时序消费 10 秒动作，再测重放和禁止重开。GitHub 插件要求重新认证，gh 读取 #159 一次 TLS 超时后成功。远端复核曾连接重置，重读成功。代码提交时出现共享 packed-refs.lock 占用提示，未动锁，已回读 HEAD、父提交和分支引用。
