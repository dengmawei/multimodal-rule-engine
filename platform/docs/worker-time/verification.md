# Worker 受管时间与状态验证 · #149

2026-12-27，北京时间。仓库 `dengmawei/multimodal-rule-engine`，分支 `dengmawei/m3-c83-worker-time`。开工时工作区干净、远端无同名分支，HEAD、origin/main 和远端 main 均为 `5cfb89c441e9a19828a03d2159e99fea39421ca6`。开发中另读到 main `f1ad4c3158554f1afffe1630a29273bf9212116a`，未合并或修改主线。实现和样本提交 `c37148d29c2b004c53a777ecfffa0783ed565648`。本记录单独提交。集成提交、主线复测和关闭留给协调端。

## 版本与入口

两项直接前置的 GitHub 议题均已关闭，交付提交在启动基线的祖先中。

| 前置 | 证据与合入 | 本候选实际使用 |
| --- | --- | --- |
| #140 | [SDK 和旧包复测](../../plugin-verifier/ManagedVerification.md)，交付 `fdbc947f7a45fd061f1464828842822595e33de0`，合入 `f05d052f527fe799f65860e6b61eaa3cc96ed526` | 使用原 ManagedProfile.require、ManagedCallbacks、ManagedFrame 和 TimerAwareV2。事件和采样组均实际调用，校验声明、状态字节数、动作代次、端口契约与回调范围 |
| #144 | [共享入口联验](../shared-ingress/joint-verification.md)，交付 `1b407cdc8888a9abf565fcf37ee3d8c67e50a1d3`，合入即开工基线 | IngressRun 按 shared-ingress-v2 接管原报与控制标记，目标消费真实 BranchTimeline.Frame。核对设备、来源、解析修订、接管次序、分支、依赖、原文摘要、联合进度和截止 |

只改 worker-service。入口与旧版单状态所有者路径未变，未启用任何环境的新能力。无数据库、Nacos、SDK 或发行包变更。Windows 11 amd64、Temurin 17.0.19、Maven 3.9.10、平台 0.1.0-SNAPSHOT、RuntimeMessage v2、状态 public-value-json 1。测试使用 [ManagedTimeSamples](../../worker-service/src/test/java/io/gewu/platform/worker/ingress/ManagedTimeSamples.java) 的解析修订 2、虚拟毫秒和固定组合，普通预算为 4 分支、50 条、500000 字节、120000 毫秒跨度、64 个动作，每步 100 次回调和 100 条输出。上线预算须由已准入的冻结计划提供。

## 接线与边界

- [ManagedTimeHost](../../worker-service/src/main/java/io/gewu/platform/worker/host/ManagedTimeHost.java) 每个逻辑分区一个实例。绑定精确工厂、解析节点、输入契约与解码器、动作阶段、资源和窗口函数。Route.nodes 表示同一输入直接触达的节点，按计划顺序各执行一次。不能为同一节点和键注册第二条时效路由。算子间的边和换键转交由正式图装配实现。
- 有序严格分支仅在联合进度 W 到达时交错处理早于 W 的读数和到期动作。相等时先结算旧区间、失效，快照等同刻读数齐备。运行时钟可独立唤醒等待诊断，不能推动 W。有序及时分支按入口 CUTOFF 排空至业务窗尾，墙钟单独前进不替代截止证明。即时分支按已接收顺序处理，已决定边界之前的变化返回 LATE。迟到记录及违约诊断可据同一步的原帧和处置结果定位。
- [ManagedNode](../../worker-service/src/main/java/io/gewu/platform/worker/host/ManagedNode.java) 每节点一个实例，按 SDK Owner 持有每键候选。调度器的 processor(encode) 接续批内候选，编码方必须把原文、缓冲、进度、代次高水位、载荷、状态和输出责任纳入同一提交。失败丢弃整批，未知由 PartitionScheduler 保留原尝试。重放传原输入和时钟原文，禁止取当前时间重算原动作。
- startClock 使用调用者的共享时钟池，每分区最多排一个唤醒。按原快照和许可核对队尾，在计算线程再核对动作身份。会话换代前取消任务并停稳调度器，最后关闭宿主和资源。超出重排、动作或单步预算时失败停住，不发布部分进度。当前一次标记须能在预算内排空，未实现超大标记的跨提交分轮追赶。

## 预期和实测

固定输入及断言见 [ManagedTimeHostTest](../../worker-service/src/test/java/io/gewu/platform/worker/ingress/ManagedTimeHostTest.java) 和 [ManagedTimeHostIT](../../worker-service/src/test/java/io/gewu/platform/worker/ingress/ManagedTimeHostIT.java)。告警逻辑仅在测试探针中，未把业务公式写入宿主。

| 验收点与预期 | 本轮实际 |
| --- | --- |
| 进度由 40 跳到 90 秒，先检查 50 秒的降温 | 高温从 0 开始，降温取消 60 秒触发。输出 0，待处理动作和缓存均归零。重新装配后从 40 秒候选继续和从零回放均一致 |
| 恰在 60 秒降温，旧区间先结算 | 触发 60000、恢复 90000 毫秒，分别输出 1、0。仅有进度无新报文时 60 秒仍到期。恰好 W 处两次独立更新按序生效，快照在 W 越过后读到 79 |
| 同报分支的截止和乱序 | 及时分支 10000 截止得到 10、30。12000 收到 5000 的值 20，仅已封闭分支 LATE。严格分支得到 10、20、30，原接收时刻按处理顺序为 0、12000、9000。缓冲字节归零 |
| 多输入停滞和恢复 | A 的进度不能覆盖未初始化的 B。B 显式空闲后 60000 动作执行一次，恢复未倒退，B 在 50000 的迟到降温被登记 LATE |
| 节点与业务键隔离 | 两个节点分别走单事件和采样组，同名 latest，A、B 共 4 个 Owner。4 步同批得到 2/20、7/70、5/50、8/80，原快照为空 |
| 双域同槽及陈旧唤醒 | 时钟 55 只执行运行时钟 50 的动作，W 仍为 10。进度到 60 才执行事件动作。取消、重设、已消费的旧唤醒均不重入。排队期间新增 50 的动作可撤销 60 的动作 |
| 失败原子性 | 回调写状态并输出后抛错，旧 W 与动作仍在，原输入重试只输出一份。重复交接、重复所有者、缺能力、条数、字节、跨度、动作数、回调数与同刻循环登记均被拒绝 |
| 真实时钟，无后续输入 | 5 毫秒轮询，样本 1798358930823，计划 1798358930923，观测 1798358930926，差 3 毫秒。调度器提交 INPUT、TIMER 两步，下一位置保持 1，输出 27，活动动作 0。从原文重演得到相同输出、身份和状态。本次单样本不是延迟承诺 |
| 真实入口日志换代 | 独占 Kafka 4.1.2 事务日志，4 条受控报文和 4 个进度标记，写者 1 关闭后以 2 重开。下一输入位置 4，提交序号 8。逐步核对完整候选、原文缓冲、定时代次和输出相等。第一段无触发，第二段在 160000、190000 触发和恢复，最终 W 为 190000 |

本轮专项的标识摘录。日志尝试号以及真实时钟样本每次运行可变，同一原文回放必须相等。

```text
clock=action-35390be0734a35ff3de08dc857bc2e557f8b9281e8667d134e1270657a25403f
ingressHead=sha256:0f0f69ca76d0949bdbf5b391821d1a83267d64c7fd797ad2ed64b1e6206f0a7f
start=action-2aae8d7599219e1d6ef39ae9b52c28ddda4b972a103fbfe1a103e27265304150
recovery=action-1365168a28d8caa0ba2b2541e82012881150d8bcf5c64162465f1acbcda2da6f
```

## 复跑与失败记录

在 platform 下按顺序执行。使用本地已缓存的 Maven 依赖和新建的专用回环测试目录。专项的 test 类过滤仅允许不包含目标类的上游模块通过，仍逐一核对所列 12 个类实际运行。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
function Set-WorkerTimeTemp {
  $tmp = New-Item -ItemType Directory -Path (Join-Path "$PWD/worker-service/target" ("time-" + [guid]::NewGuid().ToString("N")))
  $env:TEMP = $tmp.FullName
  $env:TMP = $tmp.FullName
}
Set-WorkerTimeTemp
mvn.cmd -o -pl worker-service,workbench-service,operator-examples/field-calculation,operator-examples/member-aggregation -am verify -B -ntp

$libs = Join-Path $PWD 'target/managed-time/kafka-libs'
mvn.cmd -o -B -ntp -f build-support/local-integration/broker.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DoutputDirectory=$libs"
mvn.cmd -o -B -ntp -f build-support/local-integration/broker.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy '-Dartifact=org.slf4j:slf4j-jdk14:1.7.36' "-DoutputDirectory=$libs"
$env:GEWU_JOURNAL_KAFKA_LIBS = $libs
Set-WorkerTimeTemp
python -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -o -B -ntp -pl worker-service,workbench-service,operator-examples/field-calculation,operator-examples/member-aggregation -am '-Pfield-pipeline,member-pipeline' '-Dsampling.trial.joint' test '-Dtest=ManagedTimeHostIT,ManagedTimeHostTest,BranchTimelineTest,BranchIngressIT,ManagedCallbacksTest,ManagedFrameTest,PartitionSchedulerTest,FieldPipelineIT,JointOutputIT,MemberPipelineIT,SamplingTrialsTest,SamplingTrialJointIT' '-Dsurefire.failIfNoSpecifiedTests=false'
```

- 15:59:07 首轮定向 9 项通过。补充多来源和边界用例后，16:04:49 第一轮模块 verify 在测试编译失败。BranchTimeline 与 PartitionCommit 同时通配导入了 Action，ManagedTimeHostTest 第 194、198 行引用不明确。改为显式引入 Boundary、Permit，保留全部断言。
- 16:07:47 同范围重跑 14 模块 verify 通过，548 项，失败、错误、跳过均为 0。其中 Worker 138 项，含新增 13 项，工作台 177、字段计算 7、成员聚合 11。重建的结果输出 ZIP 为 `sha256:ad573b5d141fba337bdb6ba6fc2a281dd99fe977240ee5ddcc122bf9ff0683d5`。
- 16:12:45 联合专项 12 类 56 项通过，失败、错误、跳过均为 0，与上轮有重叠。SDK 3、校验器 6、Worker 35（分区调度 12、原入口 9、新宿主 14）、字段流水线与联合输出 3、成员聚合 3、工作台试算 6。原 BranchIngressIT 的独占 Kafka 来源、过滤、坏报、备份及换代断言通过。旧包联合输出在批量 1、4 下各 13 步，结果摘要均为 `sha256:1b0709eb4ba55d13da05525a374490b0a11392de65db29445e95b58e3bbe856d`。原流水线与试算仅用于既有功能回归。
- 网络与工具记录。GitHub 插件要求重新授权，使用 gh 核对议题。首次完整同名分支查询连接重置，重试成功后确认无冲突。代码提交期间 Git 提示 packed-refs.lock 已占用，未动共享锁，回读确认当前分支、父提交与工作区正常。

## 后续同候选复测

真实时钟测试使用本机时钟、分区计算和提交线程，日志为内存夹具。Kafka 专项持久化的是入口原报和控制交接，原报由测试直接提交，授权和进度证明为夹具。计算结果采用从零重演与内存候选对照，未验证正式计算快照、Redis 恢复、跨 Worker 迁移、外部授权、浏览器、代理或容量。未运行全仓 verify。

协调端仍需在同一候选接入 C84 状态编码与基点、C86 调度与交接、C87 组合准入和 C97 正式图装配。使用实际包复测原动作身份、截止标记、代次和结果责任，覆盖计时中换权、未决提交查证、旧包与新组合的隔离。当前仅提交独立宿主与样本，未写主线、未签收或关闭议题。
