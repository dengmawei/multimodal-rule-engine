# 保留 HTTP 目标的机组告警隔离试算

## 验证边界

以 `c1c52d6e0bdfd6a2bbaf41acac16b0e5ae942c52` 为基线。前一版的[告警目标与工作台证据](README.md)记录了该版的试算拒绝与执行拒绝。这里仅改变带目标告警图的隔离试算。正式准入仍拒绝，未改动控制面、Worker、AlarmChannel 和发布执行契约。

共享模块独立提交 `bd10a4e6f1cd3081a2fa6b88714b7188724221ed`。在该提交上，`AlarmDeliveryPlanTest` 6 项、`OperatorPlanAdmissionTest` 10 项、`ExecutionRoundTest` 16 项、`PowerTerminalTest` 2 项、`PowerPublicationIT` 2 项与 `AlarmFormTrialIT` 1 项均通过，共 37 项。覆盖旧图规范原文和计划指纹、替换或摘除目标、正式两处编译、手工构造正式结果、冷读及缓存的 Worker 准备材料拒绝与通用准入既有样本。此处未实际提交运行、预留或发起派发。

- `AlarmAdmission.compileIsolated` 只接收按完整原文复核且有旁路的五节点告警计划。共享的源、逐节点可信进度、包证明、契约、分区和容量校验产出内部材料。只读结果 `IsolatedAlarm` 的构造器私有，和正式 `Compiled` 仅共享封闭视图的空间、原图计划、逻辑分区、指纹和预览。没有可切换到正式执行的开关。
- 工作台先确认主体的调试及读取授权、当前修订、原图 PARTIAL、保存时的专用试算证明和目录资源，再重建原图和五个包的回执并核对原引用。带目标脚本的 `targetRevision` 必须匹配原图，`graphDigest` 覆盖目标号、版本和目录资源摘要。旧无旁路图沿用原入口与原指纹域。
- 只读准入域 `isolated-alarm-admission-v1` 绑定保留旁路的计划、节点证据和分区。页面使用的 `isolated-alarm-delivery-trial-v1` 另绑定空间、图号、修订、只读准入指纹、成员快照和完整目录原文摘要。审阅比较也绑定本次试算指纹。原请求重复提交及结果读取对带目标报告重新复核授权与证据，不重跑回调。
- `AlarmTrialReplay` 仍只创建本次试算的算子、帧和本地分区。原告警事件在隔离内存中进入 mapping，count.out 保持审计。没有正式提交器、交付任务或业务 HTTP 发送器。浏览器使用本地测试通道访问工作台控制器，不连接真实目标。

## 工作台与受控页面

- 先补充 `tests/unit/alarm-script.test.mjs` 的带旁路反例。首轮 4 项中 3 项通过、1 项失败，合法输入命中 `TRIAL_MATERIAL_MISMATCH`。原实现直接拒绝存在 `alarmDelivery` 的图。保留该轮原始输出于本地忽略目录。改为核对原图旁路、预检目标、组、成员和编辑序号后，该文件 4 项通过。脚本额外声明目标依然拒绝。
- `AlarmDeliveryIT` 在工作台接线后首次执行通过，1 项，无跳过。Chrome 从空白图开始，使用工作台 MockMvc 控制器、内存行、受控目录和五个算子发行包。R1 为原审计图。原 R7 目标目录漂移保存 422 后重选 R8，R2 保留 HTTP 旁路，且到 mapping 的交换及 count.out 审计不变。两版均从页面核验同修订专用计划、读取脚本、提交引用并读回结果。
- 两次回放分别生成独立命名空间和指纹。原报有效期 45 秒，第一次高温中断，第二段在 110000 毫秒触发、200000 毫秒恢复，3600000 毫秒计数触发 1、恢复 1、转换 2。去重对象缺标识显示不可用。两次均得到 5 条事件记录，隔离报告共 2 份，草稿与持包引用未被试算修改。
- R2 复用原脚本边界断言。少一个成员的进度时等待，缺测不触发，冒用另一成员原报、错误截止与未来进度均拒绝。控制器核验的试算保留完整目标且与发布候选的图一致，二者的准入及试算证明独立。删除或替换旁路被 `GRAPH_PLAN_TOPOLOGY_MISMATCH` 拦截，正式准入和手工包装仍返回 `ALARM_DELIVERY_RUNTIME_UNAVAILABLE`。
- 申请旧修订计划返回 `GRAPH_REVISION_CONFLICT`。材料目标错版返回 `TRIAL_TARGET_MISMATCH`，同名脚本正文替换后重复提交和报告读取均返回 `TRIAL_PLAN_MISMATCH`。同版本目录摘要漂移或撤权后同号重试或回读返回 `SCENARIO_TRIAL_PLAN_CHANGED`，报告数未增加。

## 工作台接线后的独立回归

工作台提交 `070ea9b72d6705dc26241848af80df61b5dcf0d5`。在干净的该提交上串行完成以下验证，未沿用前版 103 项单测和 16 项场景页面的结果。

| 验证 | 本轮实收 | 覆盖范围 |
| --- | --- | --- |
| 工作台定向 | 7 项通过，无失败、错误或跳过 | `IsolatedTrialTest` 3 项、`AlarmFormTrialIT` 1 项、`PowerCanvasIT` 1 项、`TrialReplayIT` 指定 2 项。核对原告警回放、功率页面、试算权限、原报告查证及脚本变更后的审阅。 |
| 前端 17 文件 | 104 项通过，失败、取消、跳过、待办均为 0 | 含带目标告警试算的新反例。前述脚本文件的 4 项已包含在 104 项内。 |
| 类型检查及构建 | `npm.cmd run build` 退出码 0 | `vue-tsc --noEmit` 和 Vite 均通过。保留部分分块压缩后超过 500 kB 的提示，未调整阈值。 |
| 完整 `scenario-authoring.spec.mjs` | `Running 16 tests using 1 worker`，`16 passed` | 单进程、无筛选、无重试。原筛选 9 项包括表底撤权及四类场景换组、空白建图。其余 7 项包括压力与实时均温换组、空白建图，以及模板无权、修订不符、重绑只保存新图。 |

上述 7 项工作台回归和前述 `AlarmDeliveryIT` 分轮执行。场景文件使用本地模拟路由，与通过控制器和五个发行包的告警页面单独记录。

## 定向复跑

Java 17，已预热的 Maven 本地缓存，按锁文件安装的前端依赖、Node 24.12+、Chrome。工作台测试读取已有功率、告警、表底和窗口算子发行包并复核摘要。先在当前命令会话给 `$cache` 指定缓存根目录，从仓库根目录串行执行。

```powershell
Set-Location platform
$settings = (Resolve-Path -LiteralPath build-support/maven-central.settings.xml -ErrorAction Stop).Path
if (!$cache -or !(Test-Path -LiteralPath (Join-Path $cache 'org/springframework/boot'))) { throw '离线缓存不可用' }
foreach ($case in @('AlarmDeliveryPlanTest,OperatorPlanAdmissionTest,ExecutionRoundTest,PowerTerminalTest,PowerPublicationIT,AlarmFormTrialIT', 'AlarmDeliveryIT', 'IsolatedTrialTest,AlarmFormTrialIT,PowerCanvasIT,TrialReplayIT#strictHttpAndOriginalEvidence+reviewRequiresUnchangedScriptForTitleOnlyRevision')) {
  & mvn.cmd -B -ntp -o -gs $settings -s $settings "-Dmaven.repo.local=$cache" -pl workbench-service -am "-Dtest=$case" '-Dsurefire.failIfNoSpecifiedTests=false' test 2>&1 |
    ForEach-Object { if ($_.ToString() -match '^\[INFO\] (Tests run:|BUILD SUCCESS|BUILD FAILURE)') { $_.ToString() -replace ',? Time elapsed: [0-9.]+ s','' } }
  if ($LASTEXITCODE -ne 0) { throw '定向验证失败' }
}
Set-Location workbench-ui
node --test --test-concurrency=1 tests/unit/isolated-trial.test.mjs tests/unit/saved-trial.test.mjs tests/unit/alarm-script.test.mjs tests/unit/window-script.test.mjs tests/unit/trial-report.test.mjs tests/unit/alarm-delivery.test.mjs tests/unit/power-terminal.test.mjs tests/unit/energy-config.test.mjs tests/unit/energy-review.test.mjs tests/unit/graph-editor.test.mjs tests/unit/graph-temperature.test.mjs tests/unit/scenario-ports.test.mjs tests/unit/scenario-targets.test.mjs tests/unit/scenario.test.mjs tests/unit/window-scenario.test.mjs tests/unit/alarm-scenario.test.mjs tests/unit/meter-script.test.mjs
npm.cmd run build
node node_modules/@playwright/test/cli.js test scenario-authoring.spec.mjs --workers=1 --output=node_modules/.cache/isolated-alarm-ui/browser
```

## 实际边界

本轮只使用本地离线测试环境。未启动正式服务、代理、数据库、Kafka 或外部 HTTP 接收端。生产持久化、真实目录、双模式十格、正式业务交付及联验仍待验证。未开展 C104 测试联调、负载、计时或性能优化，不冻结、不签收。
