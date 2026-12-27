# 表计原批到班报、日报的授权交接 · #164

2026-12-27，Windows 11 amd64，Temurin 17.0.19，Maven 3.9.10。本地定向回归 67 项全部通过，失败、错误、跳过均为零。JointReplay 与 WorkerReplay 均返回 0。[实测摘录](derived-results.txt)保留了双来源原件身份、接管序号、查证、核对结果和拒绝项。

**适用范围**　C97 的受管派生边在内存日志上可完整转交两条逾期原件。控制端的目录回执、授权、截止证明、测点映射和可靠时刻是本地夹具。使用实际的隔离规划进程、精确算子包、准入编译、分区计划、IngressRun、ManagedTimeHost、ManagedExchange、DerivedInbox 和 PartitionJournal。仅验证进程内换实例、保留原批和查证重放。未验证正式控制端签发和撤销、在线拓扑装配、跨进程或 Kafka 持久恢复、消费结果落库与交付、浏览器、性能及主线回归。正式环境仍需在同一候选上用真实授权、可靠截止和存储重复故障及结果核对。

## 版本与材料

- 分支 `dengmawei/m3-c95-shift-report` 启动时干净，本地与远端均为 `050d80c19883228aed14e9df0be8f122f804a351`。固定合入 `0225c06b3f44b68fa2259b068a1dd662b65cb161`，双亲合并提交 `0e82f4a4bceca2d6e9d79c28342fc48e63630052`，树与预合结果均为 `49a65b4a80debf916f293d66ea49a824e740664d`。联验代码 `07777214a52ded3f167b96973a220c55e7bdbee8`。在仓库根目录用 `git log -1 --format=%H -- platform/operator-examples/meter-shift/verify/derived-results.txt` 核对证据提交。
- [三包精确 SHA-256](joint.md)保持不变。本次逐个比对 verify 原件与 Maven 重建 ZIP，一致。C88、C94、班日报生产代码均未改。保留[旧实测](joint-results.txt)和[旧结论](joint.md)，历史夹具可在 `050d80c` 查阅。当前 JointReplay 已移除夹具改时再发布。
- [独立输入](../../../build-support/local-integration/pump-samples/v2)、[业务预期](../../../docs/pump-samples/v2)及[四组核对表](reconciliation.csv)沿用原版。local 与 external 分别从分区 0 位置 1 和分区 2 位置 801 起跑，共用 M01 业务键，每组独立重建日志。计量范围 plant/workshop/1，IMPORT，kWh，来源已计倍率。line/3，UTC 零点三班，班报与自然日截止延迟均为 300000 ms。
- [ReportAdmission](ReportAdmission.java) 用精确规划节点及测点源夹具调用 OperatorPlanAdmission.compile。生产者在 stage/p0，消费者在 SHIFT/p0 与 NATURAL_DAY/p0。分支均为 TIMELY，生产者按 STRICT 验证 W=T 保留、W=T+1 输出。准入指纹、生产配置指纹见摘录。

## 验证路径和结果

[ReportExchange](ReportExchange.java) 依据 [DerivedInboxTest](../../../worker-service/src/test/java/io/gewu/platform/worker/ingress/DerivedInboxTest.java) 实现夹具。两条 Grant 各绑定编译所得指纹、边、分区、表计包摘要、配置指纹与 FIRST_TAKEOVER。每个计算步保留真实输入帧，在产生输出的同一步用 send(Emission, ordinal) 将表计 out 的区间和边界按序写入 downstream，班报占 0、1，日报占 2、3。两个专用 inboxStart 分别换权、核验前缀和证明、advance 与 seal。Binding 直接使用对应 inbox。输入前缀重放用于重建表计状态，消费侧重放核对快照与结果，复查时不追加业务输出。

[JointReplay](JointReplay.java) 逐项对照独立 CSV。首班封闭后重建表计宿主、班报和仍有排队原报的日报。比较表计已提交前缀和重启后每步输出，核对班日报前缀状态、结果、首班定稿及末尾缓冲与动作归零。另用原始入口不同位置重复传递原件，核对连续前缀下结果相同。

| 样本 | 两来源实测，与预期一致 |
|---|---|
| 正常 | 86、114、60，日 260，无差额 |
| 缺交班读数 | 80、100、60，前两班各 470/480 分钟，唯一未分配 20，240 + 20 = 260 |
| 换表无终值 | 20 分钟未知，班日同一原区间，MISSING_TERMINAL，日已知 240，完整量为空 |
| 迟到 | 80、114、60，首班 470/480 分钟，唯一 AFTER_CUTOFF 6 反查原区间且仅归第一班，254 + 6 = 260，日报独立结算 260 |
| 半小时 | P101 主表 27.5，积分独立确认 27.5。有效期缩至 10 分钟时缺 5 分钟，确认 25，full 为空。积分终值直连仍拒绝 INPUT_EVENT_INCOMPATIBLE |
| 定向回归 | Worker 18、班日报模块 25、表计模块 14、积分模块 10。含 480 段、1095 班、检修、超限、同版续段、旧回调、可靠截止缺失拒绝 |

### 迟到和失联反例

1. 来源实测接管序号 4、7。班报 08:05 已封闭。原始信封时间均为 08:00:00.001，原样走普通入口两次均为 LATE，无回调输出。普通入口不授予来源声明权。
2. 授权边实际读生产批 9。班报接管序号 4、5，首次接管均为 08:06，引用同一 08:05 封闭证明。逐条核验原始输出全值、消息位置和身份。由 Worker 创建派生信封，保留原件引用、区间载荷和表计节点、端口。日报使用同两件原始输出，尚无日截止。08:06 当下首班已定稿且未改动，下一次有序排空时产生差额。
3. 第一件接管日志追加后人为丢失回执。旧实例继续推进得到 DERIVED_QUERY_REQUIRED。换代打开日志，原尝试 lookup 为 COMMITTED，查回原批，第二件按顺序接管。两件后再次重启，核对证据完整相同，重复 advance 为空，原位置重复应用返回 MANAGED_INGRESS_ORDER。
4. 以真实报告输出调用表计边得到 DERIVED_PRODUCER_MISMATCH，错误包和目标、旧持权者、跨边授权、未签发截止均被拒绝。交换两份真实帧或用另一边的原文替换当前帧内容得到 DERIVED_FRAME_CONFLICT。上游 DerivedInboxTest 另验原始伪冒、原批篡改和已证未提交重试。

### 调试记录

初次合并受工作区 AUTO_MERGE.lock 阻塞。逐件核对中断写出的 10 个文件与指定提交一致后，用 Git resolve 策略正常合并，未改锁。提交时仍有锁提示，已回查提交与树。初版夹具将整份计划交给指纹编码器，因 DTO 类型不受支持而失败，改用受支持的节点、边和终端字段。首次编译遗漏 StageInbox 导入，已补齐。首次失联重放对冻结实例误期望 SecurityException，实际先返回 DERIVED_QUERY_REQUIRED。现分别断言冻结实例的查证要求和换权后旧许可的 SecurityException，两项均通过。

## 复跑

在 `platform/` 下执行 PowerShell。按上述类名与数量复核 Surefire 报告。上游无指定测试的模块允许空匹配，四个目标模块均须实际执行。独立探针只借用 Worker 测试类路径。

```powershell
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
mvn -B -ntp -pl worker-service,operator-examples/measurement-change,operator-examples/power-integral,operator-examples/meter-shift -am test '-Dtest=DerivedInboxTest,ManagedTimeHostTest,ArchiveTest,PowerIntegralTest,AdjacentTest,IntervalReportTest,ReportArchiveTest,MeterOperatorCallbacksTest,MeterSemanticsTest' '-Dsurefire.failIfNoSpecifiedTests=false'
if ($LASTEXITCODE) { throw 'regression failed' }
Set-Location operator-examples/meter-shift
[xml]$suite = Get-Content -Raw -Encoding utf8 ../../worker-service/target/surefire-reports/TEST-io.gewu.platform.worker.ingress.ManagedTimeHostTest.xml
$cp = ($suite.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
if (!$cp) { throw 'Missing worker classpath' }
[IO.File]::WriteAllText("$PWD/target/worker.args", ('-cp "target/classes;target/test-classes;' + $cp.Replace('\','/') + '"'), [Text.UTF8Encoding]::new($false))
javac -encoding UTF-8 '@target/worker.args' -d target/test-classes verify/ReportExchange.java verify/ReportAdmission.java verify/ReportClockCheck.java verify/JointReplay.java verify/WorkerReplay.java verify/ReportIngress.java
if ($LASTEXITCODE) { throw 'probe compilation failed' }
java '-Dfile.encoding=UTF-8' '@target/worker.args' io.gewu.examples.metershift.JointReplay
if ($LASTEXITCODE) { throw 'joint replay failed' }
java '-Dfile.encoding=UTF-8' '@target/worker.args' io.gewu.examples.metershift.WorkerReplay verify/gewu-interval-report-1.0.0.zip
if ($LASTEXITCODE) { throw 'worker replay failed' }
```
