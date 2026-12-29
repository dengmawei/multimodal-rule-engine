# 机组持续告警到计数的同修订隔离试算

基线 `84d04fcbf0042567a3a0ca8bdede9858735320e7`，实现 `66d04fd1c54b00646dad136f4b99bb9900a0a9d0`。证据仅涉及本地定向功能验证。

## 复现和处理

- 先以工作台建图和保存逻辑生成附带受信来源、具名判断、持续告警、事件映射和计数的图。修订 1 保存为 PARTIAL，持有五份包用途。原隔离计划入口在 TrialCatalog.current 返回 GRAPH_PLAN_NOT_VALID。首个红例名为 AlarmFormTrialTest，因依赖发行包和 SDK 规划子进程，最终归入 AlarmFormTrialIT。
- 实现期间发现计划摘要编码器不支持直接写入 GraphRef，报 unsupported DTO type。改用显式空间、图、修订、编译摘要、组、快照修订和摘要、隔离材料原文字节摘要。服务端保存的告警试算证明、发布证明及最终计划指纹用途分开。
- 沿用当前主体的调试授权、图读、场景复核、五包发现和解析回执、用途持有者、冻结成员绑定与可信进度校验。AlarmAdmission 独立编译原链，未接正式写入、外发或运行提交。原图、原修订及包引用在试算前后相同，重复请求只保留一份报告。
- 两个测试成员每泵读数有效 45 秒。首段高温过期，50 秒重新开始计时，80 秒和 170 秒逻辑重启。110 秒触发、200 秒恢复。小时窗在 3600000 毫秒输出 `groups=UNAVAILABLE/MISSING_OBJECT,recoveries=1/COMPLETE,transitions=2/COMPLETE,triggers=1/COMPLETE`。共保留两条告警、两条映射和一条计数原件。缺少泵级对象标识的去重项保留不可用状态。
- 少一泵进度时 WAITING。少一泵原报但进度完整时没有触发，与预期不符返回 FAILED。冒用成员、错误截止、未来进度、错快照、包用途丢失、旧修订、撤回来源及撤回进度许可均拒绝。更改目录脚本会改变计划指纹。
- 前端通过已保存图的隔离入口读取本地脚本，校验来源、连线、计数包和审计终端，提交体仅含计划、请求及样本、时钟、预期引用和隔离模式。页面测试覆盖告警和同窗空白建图、换组、保存、同修订请求及 409 缺材料提示。浏览器路由使用受控响应，未将其当作五包执行证据。

## 定向复跑

使用 Java 17、已预热的 Maven 本地缓存、全局与用户设置均显式指向同一个仓内文件。以下在仓库根执行，`$cache` 指向已核准的本地缓存根，未在仓内记录其私有路径。只输出测试汇总。

```powershell
Set-Location platform
$settings = (Resolve-Path -LiteralPath build-support/maven-central.settings.xml -ErrorAction Stop).Path
if (!$cache -or !(Test-Path -LiteralPath (Join-Path $cache 'org/springframework/boot'))) { throw '离线缓存不可用' }
$cases = @(
  'io.gewu.examples.alarm.AlarmArchiveTest,io.gewu.examples.eventcount.ArchiveTest,io.gewu.examples.conditions.ArchiveTest,io.gewu.examples.window.ArchiveTest',
  'AlarmFormTrialIT,IsolatedTrialTest,ScenarioPlanningTest,WindowFormTrialIT#approvedArchiveAndScopedGrant'
)
foreach ($case in $cases) {
  & mvn.cmd -B -ntp -o -gs $settings -s $settings "-Dmaven.repo.local=$cache" -pl workbench-service -am "-Dtest=$case" '-Dsurefire.failIfNoSpecifiedTests=false' test 2>&1 |
    ForEach-Object { if ($_.ToString() -match '^\[INFO\] (Tests run:|BUILD SUCCESS|BUILD FAILURE)') { $_.ToString() } }
  if ($LASTEXITCODE -ne 0) { throw '定向验证失败' }
}
Set-Location workbench-ui
node --test tests/unit/alarm-script.test.mjs tests/unit/window-script.test.mjs tests/unit/isolated-trial.test.mjs tests/unit/saved-trial.test.mjs tests/unit/trial-report.test.mjs tests/unit/alarm-scenario.test.mjs tests/unit/scenario-ports.test.mjs tests/unit/scenario.test.mjs
node node_modules/@playwright/test/cli.js test scenario-authoring.spec.mjs --grep "ALARM|WINDOW"
npm.cmd run build
```

## 验证边界

- 离线发行包相关测试 7 项通过。工作台定向验证 22 项通过（场景规划 18、隔离单测 2、五节点告警和已授权窗口各 1），无失败和跳过。前端单测 52 项、Chrome 受控页面 4 项、类型检查和生产构建通过。
- 服务侧使用受控目录、内存存储适配及回环包规划夹具，实际加载五个发行 ZIP。前端和后端分别验证。尚未验证真实身份及目录、数据库持久化、端到端浏览器接真实工作台、真实业务接收、双模式十格。前端当前投影使用标准 deviceId、timestamp、properties 布局。旧图只有发布证明时需重新预检保存。
- 未变更模板审阅、功率发布或计划，未启动正式栈、代理、C104 测试联调、性能或负载工作。原议题仍待联验，未冻结、未签收。
