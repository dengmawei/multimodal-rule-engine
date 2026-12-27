# 班报日报交付与跨期恢复复测 · #164

2026-12-27 北京时间。仓库 dengmawei/multimodal-rule-engine，工作区 m3-c95-shift-report，分支 `dengmawei/m3-c95-shift-report`。开工时工作区干净，无同名远端分支，远端 main 与 HEAD 均为 `04a4e203aac0efa2c2653b6aafc88e77526b0617`。代码、测试与跨期样本提交 `d033e1aa4ca6fbecb86eb65ad0f74db939d19637`。证据提交可在根目录执行 `git log -1 --format=%H -- platform/operator-examples/meter-shift/verify/results.txt` 核查。复测时远端 main 已至 `9ab5eff90dbcf04e519a948e8b879f738616951b`，#205、#206 对本模块、表计差值、契约、SDK、计划和 Worker 无改动。未合并主线，集成提交及主线回归待协调端补录。

## 前置与版本

四项均由 GitHub CLI 核实 CLOSED，逐项 `git merge-base --is-ancestor` 检查下表合并提交，返回 0。

| 前置 | 交付 / 基线中合并 | 消费证据 |
|---|---|---|
| #143 | 88ef23ab1486cd41017b3721cff2ef10e7b77a11 / 888911ac3c5c64b27b13b48f67d3eb2b4fb34644 | MeteringResourcesTest 及 [v1 原版日历和续段](../../../contract-json/src/test/resources/metering-calendar/v1) 经 ReadScope 和 MeteringResourceJsonCodec 读取 |
| #149 | a89bb319b6bbf08bd067d3643effbbcadc562b04 / 0483a429c5294bcb56c6c62f6918910b8d8aba51 | ManagedTimeHostTest、真实 IngressRun、ManagedTimeHost 与跨期快照重放 |
| #153 | f59b15d08d60564bcc05c5eb1f68f37aded12b5a / 13ab954433bf46e39108482af34e28ecc2b0dfc1 | OperatorPlanAdmissionTest、ManagedPackageServiceTest、静态包检查及新节点 ManagedRules 可靠截止正反例 |
| #154 | 35e3aba6ac5cb81c54ff2391e9be95af33a23dc6 / e6b45cb798e964ff460758597b44d1eb481ca64a | [已交付的表计差值 ZIP](../../measurement-change/verify/gewu-meter-delta-1.0.0.zip) SHA-256 `1f242461c7d93dbdbbdbcf945e6ab5ba99fa2250315f901aaa70f85b7ab06f27`，隔离执行直连两种视图 |

Windows 11 amd64，Temurin 17.0.19+10，Maven 3.9.10，Python 3.11.9，平台 0.1.0-SNAPSHOT。包清单 1.1-candidate，SDK 和前端桥主版本 1，public-value-json 1。无服务配置、数据库、旧包、前端应用改动。新包[区间报告 1.0.0](gewu-interval-report-1.0.0.zip) 35320 字节，ZIP SHA-256 `8d12672e405b87320e2e2decd8783b1e35ac1f8f57585cbac17cfc7a517821af`，内部 JAR SHA-256 `2a75465035593b304b211d47449656a2d640e1a45adde3d432d48bb158b20023`。[配置及资源接线](../README.md)。

## 预期和实得

[测试输出摘录](results.txt) · [核对汇总 CSV](reconciliation.csv) · [四组上游读数](../../../build-support/local-integration/pump-samples/v2) · [独立手算表](../../../docs/pump-samples/v2) · [精确包回放](../src/test/java/io/gewu/examples/metershift/ReportArchiveTest.java) · [容量及反例](../src/test/java/io/gewu/examples/metershift/IntervalReportTest.java)

精确包用真实子 JVM 发现和解析，隔离加载同一份内部 JAR。相对时间以 UTC 1970-01-01 起算，M01，plant/workshop/1，IMPORT / kWh，SOURCE 已处理倍率 10，DECLARED_NO_WRAP，最大间隔 86400000 ms。line 第 3 版为测试构造的三班表，TIMELY 延迟 300000 ms。按样本动作顺序送达，每笔差值到期后将两类原事件分别送入 SHIFT 和 NATURAL_DAY。在首个定稿和每个区间、边界间重建算子，公有值与动作载荷编解码后重复投递。CSV 空格位表示没有该项或完整量不可用。

| 独立预期 | 实得 |
|---|---|
| 实测 1006 时三班 86、114、60，全天 260 | 四个完整值相符，无差额 |
| 缺交班，合计 240 加唯一 20 | 80、100、60，首两班均 470/480 分钟。08:05 原班缺右端，08:10 的依据反查两班。另测 08:15 截止，两份十分钟缺口引用同一笔。日报完整 260 |
| 换表缺旧终值，20 分钟未知 | 班报 80、100、60。UNKNOWN 数量空，MISSING_TERMINAL，直接日已确认 240、完整量空，无未分配金额 |
| 08:06 接管，08:05 已定稿 | 80、114、60 合计 254，单列原班 AFTER_CUTOFF 6，直接日 260。若延至 08:15 或已在截止前接管仅计算排队至 08:06，首班 86 |
| 480 段含检修，年度 900 + 195 班 | 每分钟 0.125 共 60 完整，恢复后只持有游标和在算合计。两段各重复提供，同版交界恢复和重投后 1095 个不同定稿身份，每班 1，末端无待处理动作。缺段、错序、到期越界拒绝 |
| 容量、乱序和身份失败 | 第 49 个缺口 REPORT_GAP_LIMIT，保留原 48 引用且仍可结算缺右端。跨 18 班 REPORT_SPAN_LIMIT，候选未安装。单位、域、原身份篡改、同身份冲突、父子重叠、交叉、无依据覆盖、未收到匹配边界的定稿均拒绝 |
| 真实零、不可用、日历例外 | 单向整段零横跨三班均为完整零。无右端时两金额均空，后续确认不改定稿。上海时区跨午夜的 20 在自然日未分配，在夜班和生产日归属，夜班 40、生产日 75。整日替换按 13/11 小时，未排班 3 单列并计入全日 |
| 不支持组合 | 旧能力拼接返回 MANAGED_COMBINATION_MISSING 且无节点。净方向、过程或周期结果契约、非 TIMELY、版本不符和计划快照变更拒绝。编译器时钟规则缺可靠截止返回 RELIABLE_CUTOFF_REQUIRED |

[真实宿主回放](WorkerReplay.java) 使用交付 ZIP 及子进程节点，经过[受控来源](ReportIngress.java)、真实 IngressRun 和 ManagedTimeHost。模拟区间正文经字符串测点传输，ORDERED + TIMELY 按截止动作排空。08:05 截止，08:06 执行定稿为 80。将第一班后的内存快照转交另一实例，逐步比对两实例的状态、动作和输出。跨界整段 20 只发一次，二班 100、覆盖 470/480，剩余一个三班动作。使用[时钟规则](ReportClockCheck.java)复核该精确节点。此路径覆盖宿主执行与内存恢复，四组完整业务对照走隔离 SDK 回调。

## 复跑

在 `platform/` 目录运行 PowerShell。三轮分别 57、39、184 项，均无失败、错误、跳过，存在重复覆盖。最后一轮包括本模块 25 项，其中旧包回归 13 项。

```powershell
mvn -B -ntp -pl worker-service,asset-service,operator-examples/measurement-change -am test '-Dtest=ManagedTimeHostTest,OperatorPlanAdmissionTest,*Metering*Test,*Calendar*Test,ArchiveTest,AdjacentTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn -B -ntp -pl package-service -am test '-Dtest=StaticPackageValidatorTest,ManagedPackageServiceTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn -B -ntp -pl operator-examples/meter-shift -am verify
python -B -X utf8 operator-examples/meter-shift/package-operators.py
Push-Location plugin-verifier
java -cp "target/runtime/*;target/runtime/lib/*" src/test/resources/compatibility/LegacyRuntimeProbe.java
Pop-Location
Set-Location operator-examples/meter-shift
Get-FileHash target/packages/gewu-interval-report-1.0.0.zip,verify/gewu-interval-report-1.0.0.zip
function Write-ProbeClasspath($report, $out, $prefix) {
  [xml]$suite = Get-Content -Raw -Encoding utf8 $report
  $cp = ($suite.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
  if (!$cp) { throw 'Missing test classpath' }
  [IO.File]::WriteAllText("$PWD/target/$out.args", ('-cp "' + $prefix + $cp.Replace('\','/') + '"'), [Text.UTF8Encoding]::new($false))
}
Write-ProbeClasspath ../../package-service/target/surefire-reports/TEST-io.gewu.platform.packages.validation.StaticPackageValidatorTest.xml package ''
$files = (Get-ChildItem target/packages/*.zip).FullName
java '-Dfile.encoding=UTF-8' '@target/package.args' ../measurement-change/verify/CheckPackages.java @files ../measurement-change/verify/gewu-meter-delta-1.0.0.zip
Write-ProbeClasspath ../../worker-service/target/surefire-reports/TEST-io.gewu.platform.worker.ingress.ManagedTimeHostTest.xml worker 'target/classes;target/test-classes;'
javac -encoding UTF-8 '@target/worker.args' -d target/test-classes verify/ReportClockCheck.java verify/WorkerReplay.java verify/ReportIngress.java
java '-Dfile.encoding=UTF-8' '@target/worker.args' io.gewu.examples.metershift.WorkerReplay verify/gewu-interval-report-1.0.0.zip
```

七包静态检查通过，旧 interval-aggregate 0.1.0 重建摘要 `cd92ac4f0a06dd56c0812717a6b0648a3c0950bb03635f98417c65ff7597a3f7`。另用旧 periodic-asset 原件 `369f271c604584cfd0a9d7c8c090ec802253d880cdb35bf47e0fc9746b3c4478` 验证本次运行目录 SDK 摘要 `58a1a3a471fe44d866cfedb801285dacbff615eca8f7c55ae31f42f333e39b3f`，ENTRY_OK 构造 2，损坏副本 JAR_INTEGRITY 与错误 SDK 的 SDK_BINDING 均构造 0，加载器关闭、无残留线程。

**失败记录。** 最初 GitHub 插件需重新认证，Git HTTPS 两次连接重置，随后 CLI 和 ls-remote 成功。测试初编译缺少规划进程 IOException 处理，改在构造器显式声明。首轮子进程因工厂宽泛返回类型报 MANAGED_CALLBACK_REQUIRED，改为具体受管类型后原校验通过。代码提交时共享 packed-refs 锁出现占用提示，未操作锁文件，已复核本分支 SHA 与父提交。

**联调边界。** 本次未跑整仓 verify、数据库、Kafka、Redis、浏览器、代理或性能。未执行新包安装发布及完整图签收。资产端需按授权快照提供日历包装及范围正文，整年容量为本地受管回调测试，未验证年度资源跨服务传输和运行中追加未预载段。联调需在同一候选接通表计到两种视图的真实派生区间、期初点集、接管顺序和迟到依据，复核分区预算及受权换代后原批查证、持久化恢复和目标交付。FE23 按 periodIds 关联期后证据，C101/C102 复跑四组样本、分支截止和目标去重。原议题待协调端联调与主线回归。
