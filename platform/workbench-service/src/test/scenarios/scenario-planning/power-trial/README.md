# 功率分钟图的隔离试算

## 原有边界与接线

基线 `79166392` 能对功率图保存、预检和核验发布。画布的隔离入口未包含 POWER，带来源的 PARTIAL 原图只保存功率发布指纹，既有隔离目录也没有两节点的功率回放。旧图须按原业务参数重新保存取得专用依据。未改半小时默认周期、预检门槛、发布契约、权限模型或其他服务。

- 保存时单独绑定空间、图、修订和当前预检投影。当前图和指定修订的编辑响应均隐藏内部依据。查计划和新请求提交均需独立调试授权，核对当前主体、原图、唯一终点、成员快照、来源、进度许可、包版本和原引用。目录原文及修订参与试算计划指纹。
- 复用工作台隔离目录，按授权主体和原图修订预置两份原包及匹配脚本。脚本的原报包含同一设备的四个物理点，设备与功率角色取自多角色快照。审计图目录目标版本为 `0`，HTTP 图沿用原绑定版本并校验终点及摘要。页面只提交已核计划、脚本引用与隔离模式。
- 回放按设备独立排序、推进可信进度和触发有效期及分钟动作。来源与积分使用两份发行包，原计划保留 HTTP_RECEIPT 或 DISCARD_AUDITED，末端只向本次内存收集器输出。宿主不创建交付端、运行提交器或正式来源，不申请运行写权。

## 定向用例

PowerCanvasIT 从空白画布经原表单把半小时显式改为一分钟、零偏移、有效期 15000 毫秒。审计图 R1 保存，HTTP 图经目标撤权、换版、重新选择、保存丢回执与原号查证后重开 R2。两次都在画布核验隔离计划、加载配套脚本、提交、按请求号查输出。测试用例用回环包规划服务、Chrome、Vite 和工作台 MockMvc，授权目录、持久层与试算材料为隔离夹具。

| 受控输入 | 预期输出 |
| --- | --- |
| P101 在第 0、15、30、45 秒各报 60 kW | 覆盖 60000 毫秒，GOOD，确认量和完整量均为 1 kWh |
| P102 仅首报 60 kW | 覆盖 15000 毫秒，缺测 45000 毫秒，UNKNOWN，确认量 0.25 kWh，完整量不可用，原因 EXPIRED |

脚本含中段进度和算子重启。反例覆盖进度未齐、迟到、重复或越界进度、以截止代进度、错误设备和成员、时间或快照不符、原包引用失效、旧版与撤权。检查原图、原包引用、报告命名空间与修改后失效。

## 实测结果与失败保留

- 首轮 `IsolatedTrialTest` 3/3。`PowerCanvasIT` 0/1，脱敏原始失败为 `trial-1 200   power-canvas-local.mjs:142 plan-preview-200 isolated-trial-plan-200 isolated-trial-plan-200 isolated-trials-200 output-200`。行 142 是 R1 报告及请求断言后的“换组或重建”。`CommandConfirmation` 使用模态对话框，提交后仍需用户关闭。脚本补点“关闭”并核对对话框消失，原断言、超时与授权均未变。首次报告单独留在本地测试输出目录，不提交原日志。
- 单独复跑 `PowerCanvasIT` 1/1。R1、R2 均为 PARTIAL，各一份通过的报告，各两条实际输出与上表一致。两份报告的隔离命名空间不同。R2 计划仍含 HTTP 目标 energy 版本 8，R1 旧报告已过期，即使提供目标复核也要求重试算。R2 本地修改偏移后结果清空、核验按钮禁用，无第三次试算。撤销目标后提交新请求被拒绝，报告数保持 2。
- 隔离边界按接线和原件状态核对。回放只装配来源、积分和本地回调，终点仅参与验证，无业务 HTTP 发送和正式运行提交调用。两次试算前后均检查原修订快照及受保护包引用不变。这里未对实际网络或生产库进行旁路观测。
- 工作台追加回归 25/25。PowerTerminalTest 2、ScenarioPlanningTest 18、AlarmFormTrialIT 1、MeterFormTrialIT 1、PowerPublicationIT 2、WindowFormTrialIT 指定用例 1。
- 前端定向单测 100/100，构建通过，受控场景浏览器 9/9。带工作台来源、原图保存和试算的双修订链由 PowerCanvasIT 验证。

## 定向复跑

Java 17，已预热的 Maven 本地缓存，按锁文件安装的前端依赖、Node 24.12+、Chrome。工作台测试读取已有功率、告警、表底和窗口算子发行包并复核摘要。先在当前命令会话给 `$cache` 指定缓存根目录，从仓库根目录串行执行。

```powershell
Set-Location platform
$settings = (Resolve-Path -LiteralPath build-support/maven-central.settings.xml -ErrorAction Stop).Path
if (!$cache -or !(Test-Path -LiteralPath (Join-Path $cache 'org/springframework/boot'))) { throw '离线缓存不可用' }
foreach ($case in @('PowerCanvasIT,IsolatedTrialTest', 'PowerPublicationIT,PowerTerminalTest,ScenarioPlanningTest,AlarmFormTrialIT,MeterFormTrialIT,WindowFormTrialIT#approvedArchiveAndScopedGrant')) {
  & mvn.cmd -B -ntp -o -gs $settings -s $settings "-Dmaven.repo.local=$cache" -pl workbench-service -am "-Dtest=$case" '-Dsurefire.failIfNoSpecifiedTests=false' test 2>&1 |
    ForEach-Object { if ($_.ToString() -match '^\[INFO\] (Tests run:|BUILD SUCCESS|BUILD FAILURE)') { $_.ToString() -replace ',? Time elapsed: [0-9.]+ s','' } }
  if ($LASTEXITCODE -ne 0) { throw '定向验证失败' }
}
Set-Location workbench-ui
node --test --test-concurrency=1 tests/unit/isolated-trial.test.mjs tests/unit/saved-trial.test.mjs tests/unit/alarm-script.test.mjs tests/unit/window-script.test.mjs tests/unit/trial-report.test.mjs tests/unit/power-terminal.test.mjs tests/unit/energy-config.test.mjs tests/unit/energy-review.test.mjs tests/unit/graph-editor.test.mjs tests/unit/graph-temperature.test.mjs tests/unit/scenario-ports.test.mjs tests/unit/scenario-targets.test.mjs tests/unit/scenario.test.mjs tests/unit/window-scenario.test.mjs tests/unit/alarm-scenario.test.mjs tests/unit/meter-script.test.mjs
npm.cmd run build
node node_modules/@playwright/test/cli.js test scenario-authoring.spec.mjs --grep "POWER|METER|ALARM|WINDOW"
```

## 未覆盖项

本次仅涉及已预置隔离目录的分钟功率图。未启动真实数据库、Kafka、正式运行、代理或外部 HTTP 接收端。两份试算的原图、包引用保持不变，结果写入隔离证据夹具。未验证真实授权目录、持久化、跨进程恢复、实际外部交付、双模式十格及正式联验。未执行 C104 测试、负载、计时或性能工作，不冻结、不签收。
