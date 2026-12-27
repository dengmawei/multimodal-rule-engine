# 同候选受管宿主联验 · #164

2026-12-27，北京时间，Windows 11 amd64、Temurin 17.0.19、Maven 3.9.10。原工作区干净，远端独立分支与本地同为 `a5e1083f411f40538459df5778c1a674650d5165`。按指定版本合入已核实 main `d5b4563157e7ffc23990092ab45d9fa36d0201e5`，合并提交 `9388f25b52656cf71f45f01d8ed631676375bc37`，实际树和预合树均为 `419c0362d37438c86857e51e4c5ab455c065c286`。联验代码 `32a0d8c7a462a9719ed3738b752ff9111668e4cf`，证据提交可用 `git log -1 --format=%H -- platform/operator-examples/meter-shift/verify/joint-results.txt` 核对。提交时 Git 提示 AUTO_MERGE 锁占用，未改锁，已核对提交及父节点。改动仅在 meter-shift 测试及证据目录。

**正式接线仍有阻塞。** 及时分支按信封发布时间判迟到。原样转交 08:06 接管的 08:00 实测派生区间及其封闭边界，二者均被已封到 08:05 的班报入口判为 LATE，算子未收到回调。若只转交下一笔会中断连续前缀。本轮完整 254 + 6 由测试夹具显式再发布后取得。正式图需提供经授权的派生转交和迟到依据路径，保留原件、原接管顺序与截止证明，避免多算或漏掉差额。未改生产宿主、计量算法、包或校验规则。

## 材料与执行方式

[宿主回放](JointReplay.java) · [来源与交接校验](ReportIngress.java) · [精确包规划](../src/test/java/io/gewu/examples/metershift/ReportArchiveTest.java) · [实测摘录](joint-results.txt) · [上次独立验证](README.md)

三份 1.0.0 原件均按 SHA-256 锁定。Maven 重建的三个包也与交付件一致。

| 精确原件 | SHA-256 |
|---|---|
| [表计差值](../../measurement-change/verify/gewu-meter-delta-1.0.0.zip) | `1f242461c7d93dbdbbdbcf945e6ab5ba99fa2250315f901aaa70f85b7ab06f27` |
| [功率积分](../../power-integral/verify/gewu-power-integral-1.0.0.zip) | `e42a1e8bdf24e1c5086a1aa5bdbc46b7eb8541f52c23b524b75edf49e05824d1` |
| [区间报告](gewu-interval-report-1.0.0.zip) | `8d12672e405b87320e2e2decd8783b1e35ac1f8f57585cbac17cfc7a517821af` |

- 实际规划子进程、精确 JAR 隔离加载、IngressRun、BranchTimeline、ManagedTimeHost。每个节点独立运行，节点间由夹具按原件交接。虚拟时钟、内存日志，测试授权及进度证明。来源为[泵样本 v2](../../../build-support/local-integration/pump-samples/v2)，按 assets.json 的 local、external 两套映射独立复跑，分区 0、2，首位置 1、801。原始实测身份、来源、物理设备、分区、位置随信封保留，联验范围 plant/workshop/1，点集 M01、P101，IMPORT，kWh，倍率已由来源处理。日历为相对时间 UTC 零点三班，line/3。
- STRICT + ORDERED 驱动差值及积分。表底在 W=T 时保留，W=T+1 实际输出 quantityInterval、coverageBoundary。验证左端、右端、覆盖边界、发布时间、节点、端口、键，转交引用两端事件身份和接管序号、触发动作、输出序号、原接管时间及样本顺序。班报与自然日各用 TIMELY + ORDERED 和 300000 ms 延迟，按有序截止标记排空到截止时刻。日报始终直接使用原始输出。
- 迟到样本中两端接管序号为 4、7。实测毫秒 28800000，原输出 28800001，截止 29100000，接管 29160000。先验证原样交接 LATE，无输出。测试夹具另以接管时刻为新信封发布时间，使用独立传输身份和原信封引用，保留原区间载荷及身份。首班定稿不动，后续班次排空时才产生差额记录。未验证 08:06 实时可查。其他三组直接使用原输出。
- 同一来源位置原文重读不生成新交接，换原文或改首次接收时刻返回 INGRESS_SOURCE_CONFLICT。篡改交接位置返回 MANAGED_READING_MISMATCH，重复处理同一交接返回 MANAGED_INGRESS_ORDER。原区间及边界各以两个不同传输位置投递。第一班定稿后从差值基准、班报下一动作、日报待排队原报的内存快照分别创建新宿主，逐步对比持续运行及重启实例的完整候选、动作与输出。末端报告分支缓冲及动作归零。

## 独立预期与结果

两种来源均与[手算 CSV](../../../docs/pump-samples/v2)一致。定向回归 62 项，Worker 13、班日报 25、表计 14、积分 10，失败、错误和跳过均为零。另跑 JointReplay 及原 WorkerReplay，进程均返回 0。

| 场景 | 实测 |
|---|---|
| 正常三班 | 86、114、60，完整日 260，无核对差额 |
| 缺交班读数 | 80、100、60，两班各覆盖 470/480 分钟，唯一 UNALLOCATED 20，日 260 |
| 迟到 | 原样班报入口 LATE。受控再发布后 80、114、60，AFTER_CUTOFF 6 只归第一班，日 260 |
| 换表缺终值 | UNKNOWN，MISSING_TERMINAL，数量为空，班日同一原段身份，全天未知 20 分钟，已确认 240，完整量为空 |
| 半小时独立核对 | 按同一来源、位置、样本、时刻比较 P101。主表 5 + 15 + 7.5 = 27.5，账本只取原表。功率有效 15 分钟的完整值为 27.5，有效 10 分钟时覆盖 1500000 ms，缺 300000 ms，确认 25，full 为空且原因 EXPIRED。功率终值直连汇总的实际规划结果为 INPUT_EVENT_INCOMPATIBLE，无节点 |
| 既有边界 | IntervalReportTest 11 项含 480 段、检修、1095 班、同版重复续段、容量和到期、跨午夜、零耗及无右端。旧回调及语义测试 13 项。原 WorkerReplay 复核 80、100、唯一 20、下一动作 1 和 RELIABLE_CUTOFF_REQUIRED |

## 复跑

从 `platform/` 执行 PowerShell。Worker 测试类路径只供独立探针，不把服务依赖打入算子。

```powershell
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
mvn -B -ntp -pl worker-service,operator-examples/measurement-change,operator-examples/power-integral,operator-examples/meter-shift -am test '-Dtest=ManagedTimeHostTest,ArchiveTest,PowerIntegralTest,AdjacentTest,IntervalReportTest,ReportArchiveTest,MeterOperatorCallbacksTest,MeterSemanticsTest' '-Dsurefire.failIfNoSpecifiedTests=false'
if ($LASTEXITCODE) { throw 'regression failed' }
Set-Location operator-examples/meter-shift
[xml]$suite = Get-Content -Raw -Encoding utf8 ../../worker-service/target/surefire-reports/TEST-io.gewu.platform.worker.ingress.ManagedTimeHostTest.xml
$cp = ($suite.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
if (!$cp) { throw 'Missing worker classpath' }
[IO.File]::WriteAllText("$PWD/target/worker.args", ('-cp "target/classes;target/test-classes;' + $cp.Replace('\','/') + '"'), [Text.UTF8Encoding]::new($false))
javac -encoding UTF-8 '@target/worker.args' -d target/test-classes verify/ReportClockCheck.java verify/JointReplay.java verify/WorkerReplay.java verify/ReportIngress.java
if ($LASTEXITCODE) { throw 'probe compilation failed' }
java '-Dfile.encoding=UTF-8' '@target/worker.args' io.gewu.examples.metershift.JointReplay
if ($LASTEXITCODE) { throw 'joint replay failed' }
java '-Dfile.encoding=UTF-8' '@target/worker.args' io.gewu.examples.metershift.WorkerReplay verify/gewu-interval-report-1.0.0.zip
if ($LASTEXITCODE) { throw 'worker replay failed' }
```

此次未测试正式拓扑发布、真实资产授权服务、Kafka/Redis 持久恢复、目标交付、浏览器、代理、吞吐或整仓回归。待协调端在正式图中核对上述迟到交接及原批恢复，完成主线合入和回归。
