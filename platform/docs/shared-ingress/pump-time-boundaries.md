# 双泵连续两窗与告警动作顺序 · #179

2026-12-29，基线 `3a288fb7`，隔离回归源码 `bc76bf8a`、`50261035`。本轮只核对源码、清单和独立预期，没有编译或运行 Java。表内温度、转换和到期都是待验证的断言。没有修改生产代码、图、接口、限额或许可。

## 原件和四个物理前缀

按 M3《五大业务场景联验与性能验收》第 63 至 66 行，对照 [原清单](../../build-support/local-integration/pump-samples/v2/two-minutes.json)、[原资产](../../build-support/local-integration/pump-samples/v2/assets.json) 和 [独立预期](../pump-samples/v2/two-minutes.csv)。三件工作区 SHA-256 与[上一轮来源映射](pump-source-mapping.md)逐项相同。静态脚本用 Python 标准库核对 57 行顺序、s1 至 s50、两种设备映射、位置连续性、采样秒与到达秒、温度变化和 CSV 的 held、alarm、75 秒 realtime 行。没有运行参考计算器。

每种模式单独读取原件。每五秒 P101 先于 P102。两泵在 [0,120) 秒各 24 报，末端两报归下一窗。表中 next 为已读物理位置的排他右端，控制动作不占业务报文位置。分区 0 从 1 开始，分区 2 从 801 开始。

| 已读报数及增量 | 本地 next | 外部 next | 清单动作及下一报 | 待核验的业务效果 |
| --- | --- | --- | --- | --- |
| 24，新增 24 | 25 | 825 | 第 25 至 27 行依次 progress、coverage、timer，再接 60 秒 s25、s26 | 先结 [0,60) 两个成员和 U01，均为 90 ℃。用 s24 在 55 秒的判断，于 60 秒触发一次 |
| 42，新增 18 | 43 | 843 | 第 46 行只有 timer，再接 105 秒 s43、s44 | s31、s32 在 75 秒依次出现 84.50 和 79.00 ℃，后者开始恢复计时。用 s42 在 100 秒的判断，于 105 秒恢复原告警。窗口继续持有原状态 |
| 48，新增 6 | 49 | 849 | 第 53、54 行依次 progress、coverage，再接 120 秒 s49、s50 | 结 [60,120) 两个成员和 U01，均为 81.75 ℃。两个窗各泵各 12 段，覆盖 60000 毫秒，不计末端报文 |
| 50，新增 2 | 51 | 851 | 第 57 行只有 135 秒 expire | 末报有效期 15 秒。告警应已失效、未开启且无剩余动作，不能再产生恢复。两条窗尾报文仍待下窗截止，不结第三窗 |

可从 platform 目录只读复核四个前缀。此处仅按清单累计原报，不推导设备进度。

```powershell
$rows = (Get-Content -Raw -Encoding UTF8 build-support/local-integration/pump-samples/v2/two-minutes.json | ConvertFrom-Json).actions
$n = 0
foreach ($row in $rows) {
    if ($row.PSObject.Properties['sample']) {
        $n++
        if ($row.id -ne "s$n" -or $row.local[1] -ne $n -or $row.external[1] -ne (800 + $n)) { throw 'position' }
    } else {
        [pscustomobject]@{order=$row.order; action=$row.action; at=$row.at; reports=$n; localNext=(1+$n); externalNext=(801+$n)}
    }
}
if ($n -ne 50) { throw 'count' }
Import-Csv -Encoding UTF8 docs/pump-samples/v2/two-minutes.csv |
    Where-Object { $_.metric -in 'held','alarm' -or ($_.metric -eq 'realtime' -and $_.at -eq '75') } |
    Select-Object at,object,metric,result,value,status
```

## 旧派发为何到不了第二窗

- `SamplingChannel.Storage` 只收 1 至 32。两个 Start 都要求正跨度且 nextOffset 减 startOffset 不超过 maxRecords。即使删去边界两报仍有 48。构造器回归 [PumpChannelLimitsTest](../../worker-service/src/test/java/io/gewu/platform/worker/host/PumpChannelLimitsTest.java) 保留 33、48、50 的拒绝用例，分别预期 INVALID_EVENT_CHANNEL 和 INVALID_ALARM_CHANNEL。构造参数只在测试内用，不下发。
- `EventDispatch.issue` 逐个移除成员，必须恰好覆盖所有成员一次，计划时间不得晚于签发检查时钟。`EventChannel.Start` 再核证明和成员唯一、位置有序、计划时间早于授权终点。额度内重复 P101 也应报 INVALID_CUTOFF_PROOF。`EventPump` 要求每个 throughMillis 等于原图首窗 endMillis，路由也固定首窗 begin、end。即使另起偏移读第二段，旧图仍不能签发第二窗，重启会破坏成员保持值、关联前沿和告警状态。
- `AlarmChannel.Start` 允许同成员严格递增的多个进度。它还要经过 `AlarmDispatch` 的来源签发者、原图与快照核验，以及 `requireSource` 的集群主题和成员设备校验。重复相同进度应报 INVALID_MARKER。`AlarmIngress` 逐设备核最后位置与精确前缀。`AlarmSource` 仅排出严格早于联合进度的读数。`ManagedTimeHost.confirmed` 在同刻事件交接前排到期动作，`EventPackages.binding` 指定 CLOSE_INTERVAL，`AlarmLifecycle` 对未结的同刻动作拒绝输入并报 ALARM_BOUNDARY_PENDING。

逻辑截止是业务区间右端。计划截止决定最早可插入时刻，控制侧签发时必须已有有效授权并达到计划时刻，实际接管时间可以更迟。不能将三者合并。进度标记的 through 是已获证的事件前沿，也不能由签发时间推算。原件的 progress 没有逐设备证明，105 和 135 秒更没有 progress 行。现场缺证时必须继续等待或拒绝，不能用 timer、expire、设备最后采样、当前时间或空轮询补证。

## 隔离源码覆盖范围

- [PumpTestTimeline](../../worker-service/src/test/java/io/gewu/platform/worker/ingress/PumpTestTimeline.java) 复用独立冻结的单点温度正文。每个物理位置只有一次 SharedIngress.Read 和 BranchTimeline.data。窗口与告警共享原报及初收，分别按成员和机组分支读取。固定测试表按两个设备分别给出模拟前沿，记录时刻分别在逻辑时刻后 2 和 3 毫秒。窗口计划在逻辑截止后 4 毫秒，实际记录在后 7 毫秒。所有差值均为虚拟时间。无真实签发、权限核验或持久提交。反例包括错前缀、未知设备、进度倒退、重放、提前截止和重复截止。
- [PumpTimeOperators](../../worker-service/src/test/java/io/gewu/platform/worker/host/PumpTimeOperators.java) 从原 ZIP 加载规划器、窗口来源、成员统计、同窗关联、机组来源、条件判断和持续告警。窗口与告警分别保留同一 ManagedTimeHost 工作集，按 ORDERED 队列经 apply、advance、drainTimers 调用 SDK 正式回调。关联使用真实成员输出和同一组键的 ManagedCallbacks。告警用测试解码适配器按序调用 TemperatureInput、GroupTemperatureSnapshot 及条件包，未走仅限已提交交接的 confirmed，未构造跨阶段 COMMITTED 证明。
- [SharedPumpTimeTest](../../worker-service/src/test/java/io/gewu/platform/worker/host/SharedPumpTimeTest.java) 按原顺序在接下一报前核验已有结果。第一台进度到达时须仍有全部待处理输入，第二台才能推进。核对成员结果的每段采样组和起止、下一窗动作代次、两台等权、首报 UNKNOWN、75 秒两个不同判断、同一告警的证据身份与生效时间、135 秒状态。窗口累计 24 报后封口，告警各次排空 24、18、6、2 报。宿主缓冲上限 32 与旧 Start 的总跨度限制分别核对。

## 后续续段边界，本轮未实施

现有 `InputProgress.ContinuousPolicy` 按每条 lane 从 1 开始的位置算固定段号。可复用原操作下按主体、依赖修订和来源代次核权的思路，以及已接纳、已结算、已释放三条独立前沿。已有 `TimeInputController` 的 GET segments 和 records 由 `MyBatisTimeInput.segments/replay` 分页回读，校验原位置连续、材料摘要、请求绑定和修订，已回收位置拒绝回放。它们不签发固定 Worker 命令，也不能把 DURABLE_ACCEPTED 当成分区已提交。lane 位置包含控制记录，固定段长与上表物理偏移、业务动作切点不能直接换算。

建议将续段限定在显式新版本中。保留旧图原字节、指纹、单次 START 和拒绝路径。每段物理跨度仍至多 32，上一段所有相关分区按原批查实提交后，下一段才可使用已提交前沿及原状态。原操作和命令、图修订与计划指纹、物理源及分区、固定会话和许可代次、成员绑定摘要、各设备证明与序号必须连续。窗口按冻结对齐基准和宽度验证下一次合法截止，按成员与窗口共同去重。告警逐设备核真实证明，不借用窗口截止。需要支持窗口中途保留未结状态及末端仅缓冲、无第三窗截止的段。前段未知只查原段，禁止重发、改号、跳段或将 GET 当作执行。没有新增签发接口或编排。

## 待放行的复跑

Java 17，独立 PowerShell，工作目录 platform。REPO 指向预热缓存。先定向归档，再运行两个 Worker 测试类，勿用本机默认设置。配置错误只报告类别，避免回显机器配置。

```powershell
$settings = (Resolve-Path -LiteralPath build-support/maven-central.settings.xml -ErrorAction Stop).Path
$repo = (Resolve-Path -LiteralPath $env:REPO -ErrorAction Stop).Path
$common = @('-B','-ntp','-o','-gs',$settings,'-s',$settings,"-Dmaven.repo.local=$repo",
    '-Dsurefire.failIfNoSpecifiedTests=false','-am','test')
mvn @common -pl 'operator-examples/field-calculation,operator-examples/window-aggregation,operator-examples/condition-routing,operator-examples/sustained-alarm' '-Dtest=io.gewu.examples.fields.ArchiveTest,io.gewu.examples.window.ArchiveTest,io.gewu.examples.conditions.ArchiveTest,io.gewu.examples.alarm.AlarmArchiveTest'
if ($LASTEXITCODE -ne 0) { throw 'archive build failed' }
mvn @common -pl worker-service '-Dtest=PumpChannelLimitsTest,SharedPumpTimeTest'
if ($LASTEXITCODE -ne 0) { throw 'worker tests failed' }
```

静态检查包括原件与 CSV 逐项对照、四个新增 Java 文件的括号配对和禁用调用检查、Git 空白检查。提交时 Git 提示已有共享 packed-refs.lock，未清锁，核对了提交及父提交。没有运行 Maven、JVM、Kafka、服务、浏览器、C104 或负载。编译、回调断言、正式签发、持久原批、跨阶段交接、告警后续映射计数、外部交付、恢复与同源五图均未验，不作验收依据。
