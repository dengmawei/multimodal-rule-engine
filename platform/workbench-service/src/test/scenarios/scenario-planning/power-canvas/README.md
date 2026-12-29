# 功率积分画布与修订回读

## 基线与首次失败

- 独立合并 `5a95c9834c582b9eed2315552ca9b06761047b19` 的双亲依次为 `d152f3e50187fb3188a7cac6909de6dc09cfbda7` 和固定的 `53b11f94a4f8cad2f8da9f360d195e2e5cbdd61a`。树 `83ad3e38187627e19e404de45df0b57cafd7407e` 与预合一致。无冲突。复查工作台的 GraphDocuments、GraphWorkbenchService、ScenarioForms、ScenarioPlanning、PowerOutput 与 WindowPublication，延用精确六字段建图及功率可选目标、按原图复核发布的约束。
- 原前端首轮三个功率用例均失败。工作台来源未被识别，读回无法验证终点与场景成对绑定，缺少保留原编辑重选终点的路径。追加错角色与预检目标错配反例后，四个用例中两个失败。两次失败均保留对应断言。
- 合并轮定向 Maven 首跑 19/20。功率终点、功率发布、窗口、告警、班日计量、场景服务与点试算通过。TemperatureTemplateIT 在第二组重选后失败，原脚本报 `second-save` 第 173 行，读取独立草稿后只记录到一次 plan-preview 200，没有第二次 saves 回执。原记录不能证明校验通过或保存成功，也无法区分未提交和已排队。保留原校验、重选与等待上限，补浏览器收到、转交、响应、完成返回四个阶段及可见状态。逐次关联新增保存、图、原修订、回执与试算，避免误认第一组结果。

- 抽取测试授权夹具后，第一次复跑编译暴露 PowerPublicationIT 后续拒绝用例仍需原 grant 和 source。改为复用类型化授权记录及其 source，未改拒绝断言。
- PowerCanvasIT 首跑停在 audit 阶段。保存 200，页面已经显示修订 1，指定修订 GET 200，随后出现 RESPONSE_INVALID，未进入新的预检。GraphPlanStorage.view 遗漏了内部字段 powerPublicationFingerprint，GraphApi.get 中 parseAnalysis 的精确字段校验将其拒绝。仅补服务端编辑视图的字段剔除。前端独立用例以同一合法场景和图验证当前及指定修订的读取，只添加该字段即被拒绝。发布回归核对持久层原指纹等于预检指纹，当前图及指定修订的编辑响应都没有该字段。

## 受控路径

- 空白画布经表单选择功率积分。默认周期 1800000、偏移 0、有效期 900000 毫秒，保留 POWER_MINUTE_REQUIRED。用户明确调整周期至 60000，非零偏移仍阻断，按测试授权将有效期调至 15000 并恢复零偏移。未选 HTTP 时只提交六字段。场景预检通过仍是 PARTIAL，不生成试算或发布证明。
- 只列出当前机组授权的完整积分事件 HTTP 目标。第七字段 powerTarget 只带 id、bindingRevision，工作台生成图中唯一 HTTP_RECEIPT 和资源摘要。回读、暂存和重选均核对功率来源至积分的唯一连线、终点、目标及修订。重选要求原成员绑定与精确包未变，保留未保存的节点、位置及标题。换组再切回也必须重新选择，迟到的目录不得回填。
- PowerCanvasIT 通过 Chrome、Vite 与 MockMvc 传递受控页面的工作台请求。目录在选择后撤权或换版时检查 403 POWER_TARGET_UNAPPROVED、409 POWER_TARGET_VERSION_CHANGED。已预检后再漂移，检查 422 GRAPH_CONFIGURATION_NOT_ADMITTED。重新读取目录，选择新绑定，提交后丢弃响应，经原请求查询结果，重开并比对 R1 审计和 R2 HTTP。页面不写编辑器原文，不自行生成摘要。

## 结果

| 检查 | 结果与范围 |
| --- | --- |
| TemperatureTemplateIT 单独复跑 | 1/1。保留第一轮失败。重选后 G2 独立图 R1 的新增保存返回 COMMITTED、VALID，整图试算的图和修订与本次保存相符。改名后的 R2 仍要求重新试算。第一轮失败未复现，原因未定。 |
| PowerCanvasIT 修复后 | 1/1。真实工作台的六字段审计图 R1、补选 HTTP、403/409/422、未保存编辑重选、丢回执查原请求、HTTP 图 R2 重开、旧目录延迟返回和换组清理全部通过。共三次保存 POST，含一次 422，无丢回执重发。 |
| 追加工作台回归 | 37/37，含两条功率发布路径、功率终点、场景规划、隔离试算、场景服务及点试算。窗口、告警、班日计量的发行包集成用例在第一轮通过，未在最后一轮重复执行。 |
| 前端 | 定向单测 76/76，vue-tsc 与 Vite 构建成功。受控场景浏览器 9/9，覆盖旧功率图的空白建图和换组入口，以及窗口、告警、班日计量。带来源的功率双终点路径由 PowerCanvasIT 分修订验证，每个修订只含一个终点。 |

## 定向复跑

Java 17、Node 24.12+、Chrome、锁文件对应依赖和已预热的离线 Maven 缓存。工作台测试使用既有窗口、告警、表计、均温、功率发行包，包安装时复核原摘要及验证入口。先将 $cache 指定为本地已预热目录，从仓库根目录串行执行。

```powershell
Set-Location platform
$settings = (Resolve-Path -LiteralPath build-support/maven-central.settings.xml -ErrorAction Stop).Path
if (!$cache -or !(Test-Path -LiteralPath (Join-Path $cache 'org/springframework/boot'))) { throw '离线缓存不可用' }
$cases = @(
  'PowerTerminalTest,PowerPublicationIT,ScenarioServiceTest,TemperatureTemplateIT,PointTrialsTest,WindowFormTrialIT#approvedArchiveAndScopedGrant,AlarmFormTrialIT,MeterFormTrialIT',
  'TemperatureTemplateIT',
  'PowerCanvasIT',
  'PowerPublicationIT,PowerTerminalTest,ScenarioPlanningTest,IsolatedTrialTest,ScenarioServiceTest,PointTrialsTest'
)
foreach ($case in $cases) {
  & mvn.cmd -B -ntp -o -gs $settings -s $settings "-Dmaven.repo.local=$cache" -pl workbench-service -am "-Dtest=$case" '-Dsurefire.failIfNoSpecifiedTests=false' test 2>&1 |
    ForEach-Object { if ($_.ToString() -match '^\[INFO\] (Tests run:|BUILD SUCCESS|BUILD FAILURE)') { $_.ToString() } }
  if ($LASTEXITCODE -ne 0) { throw '定向验证失败' }
}
Set-Location workbench-ui
node --test --test-concurrency=1 tests/unit/power-terminal.test.mjs tests/unit/energy-config.test.mjs tests/unit/energy-review.test.mjs tests/unit/graph-editor.test.mjs tests/unit/graph-temperature.test.mjs tests/unit/scenario-ports.test.mjs tests/unit/scenario-targets.test.mjs tests/unit/scenario.test.mjs tests/unit/window-scenario.test.mjs tests/unit/alarm-scenario.test.mjs tests/unit/meter-script.test.mjs
npm.cmd run build
node node_modules/@playwright/test/cli.js test scenario-authoring.spec.mjs --grep "POWER|METER|ALARM|WINDOW"
```

## 边界

测试使用受控授权、内存行和回环包规划，未验证真实数据库、生产目录、另一组成功送达、实际功率运行与外部 HTTP 业务接收或双模式十格。工作台未启动正式服务栈、代理、C104 联调、负载或性能工作，未冻结或签收。
