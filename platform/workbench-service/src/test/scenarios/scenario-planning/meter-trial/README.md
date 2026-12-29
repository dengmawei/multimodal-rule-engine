# 表底差值到班次和自然日的同修订隔离试算

## 合并与复现

- 起点 `7311667c1aed54e524fb805ca20c172274b2a450`。独立合并 `6b99669ffa117f0d521829e5dfdf0f855fd58f4a` 的第二亲本为固定的 `79cc013331992b95acccd415e8c93a37d1d7c160`。唯一文本冲突为 WindowTrialPackages，分别保留窗口安装、告警工厂及功率目录入口。逐项对照 GraphWorkbenchService、ScenarioPlanning、ScenarioPlanningTest 的自动合并，保留功率准入及告警重审。未发现未合并项或新增冲突标记。
- 初次编译发现 C107 将 Checked.snapshot 扩展为 BindingSnapshot，告警包仍假设为 AssetBindingSnapshot。单独修复 `09c6d72c9f03299587de47ca33991dbbca53912a` 在告警链拒绝非单角色快照。窗口、告警、功率发布和相关工作台定向测试共 23 项通过。合并提交须连同兼容修复使用。
- 表计红例先通过工作台建图、保存四节点、两个审计终端及三份包引用。原隔离接口复现 GRAPH_PLAN_NOT_VALID，前端脚本投影复现 TRIAL_MATERIAL_MISMATCH。接线期间发现 Worker 私有时间工具不能在工作台引用，改用公开的 TimestampValue 构造毫秒时刻。功能实现 `ed21cc93a3a8245c560c009bf144e207127a1caf`。
- 首次推送合并提交未成功，远端仍为原基线。正常重试后回读一致。Git 提交出现共享锁告警，未处理锁或修改共享配置。

## 受控结果

- 三个发行 ZIP 包含 counter-source、meter-delta 及 interval-report。报告包加载为两份独立节点，各自按冻结日历启动动作。图、授权、来源、计量范围、日历、逐包发现和解析、原持有用途及时间能力均参与复核。原图保持 PARTIAL，试算计划、发布证明与试算保存证明分开。没有正式写点、运行提交或外发入口。
- 合成测点 P101.reading，每半小时 1 kWh，UTC 两班一日。正午截止并逻辑重启，日末先截止日报再截止第二班。实际按序为早班 24、自然日 48、晚班 24 kWh，原号回查仍仅一份试算报告。试算前后原修订与已持有的三份包用途不变。
- 缺少最后读数时早班保持 24，晚班和日报分别只确认已知量 23 和 47，总量不可用。可信非零原段跨正午时，两班都保留未分配证据且各有已知量 23.5，日报仍独立确认 48。另验超间隔缺测、单支未结推进墙钟仍 WAITING、跳期或错支截止、来源冒用、旧修订、快照及两份资源摘要不符、撤销可靠截止和来源许可的拒绝路径。
- 末轮定向工作台回归 24 项通过（场景规划 18、隔离单测 2、告警、表计、功率发布、窗口各 1）。随后追加仅有发布证明时拒绝进入试算或三节点回退的用例，单独复跑 IsolatedTrialTest 全部 3 项通过。两轮合计 25 个不同工作台用例，无跳过。未跟进固定 C107 提交之后的改动，未修改 POWER 目标或通用终端校验。
- 前端定向单测 54 项、Chrome 受控页面 7 项、类型检查和构建通过。页面覆盖空白建图、换组、同修订核验、缺材料拒绝、脚本加载和提交时撤权。请求体只带计划、命令身份和三个目录版本引用，未上传原报。受控路由没有伪造成功报告。

## 复跑

从仓库根进入 platform。Java 17，`$cache` 指向已预热且获准的本地 Maven 缓存。全部 Maven 调用均离线并将全局及用户设置显式指向仓内同一文件。为避免环境报错泄露，仅输出测试汇总。先生成各场景发行包，再跑工作台定向用例。

```powershell
Set-Location platform
$settings = (Resolve-Path -LiteralPath build-support/maven-central.settings.xml -ErrorAction Stop).Path
if (!$cache -or !(Test-Path -LiteralPath (Join-Path $cache 'org/springframework/boot'))) { throw '离线缓存不可用' }
$cases = @(
  'io.gewu.examples.alarm.AlarmArchiveTest,io.gewu.examples.eventcount.ArchiveTest,io.gewu.examples.conditions.ArchiveTest,io.gewu.examples.window.ArchiveTest,io.gewu.examples.power.ArchiveTest,io.gewu.examples.metershift.ReportArchiveTest,io.gewu.examples.change.ArchiveTest,io.gewu.examples.change.CounterSourceTest',
  'MeterFormTrialIT,AlarmFormTrialIT,IsolatedTrialTest,ScenarioPlanningTest,PowerPublicationIT,WindowFormTrialIT#approvedArchiveAndScopedGrant'
)
foreach ($case in $cases) {
  & mvn.cmd -B -ntp -o -gs $settings -s $settings "-Dmaven.repo.local=$cache" -pl workbench-service -am "-Dtest=$case" '-Dsurefire.failIfNoSpecifiedTests=false' test 2>&1 |
    ForEach-Object { if ($_.ToString() -match '^\[INFO\] (Tests run:|BUILD SUCCESS|BUILD FAILURE)') { $_.ToString() } }
  if ($LASTEXITCODE -ne 0) { throw '定向验证失败' }
}
Set-Location workbench-ui
node --test tests/unit/alarm-script.test.mjs tests/unit/window-script.test.mjs tests/unit/isolated-trial.test.mjs tests/unit/saved-trial.test.mjs tests/unit/trial-report.test.mjs tests/unit/alarm-scenario.test.mjs tests/unit/scenario-ports.test.mjs tests/unit/scenario.test.mjs tests/unit/meter-script.test.mjs
node node_modules/@playwright/test/cli.js test scenario-authoring.spec.mjs --grep "ALARM|WINDOW|METER"
npm.cmd run build
```

## 边界

工作台使用受控授权、回环包规划夹具、内存行与模拟报告存储，加载实际发行包。页面使用受控接口响应，原报投影采用标准 deviceId、timestamp、properties 布局。旧发布证明不能单独用于试算，需重新核验并保存。没有首段差值时不补造覆盖边界，无法消费尚未登记的截止。尚未覆盖跨时区或夏令时日历、多点实际接收、真实持久化、页面直连真实后端、真实业务接收与双模式十格。模板审阅条件不变。未启动正式服务栈、代理、C104 联调、负载或性能工作，未冻结或签收。
