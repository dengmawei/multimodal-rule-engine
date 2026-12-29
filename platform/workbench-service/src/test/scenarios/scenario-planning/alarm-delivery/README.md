# 告警事件 HTTP 目标与工作台原修订

## 基线与计划边界

- 独立合并 `d0553791459bc92d3ad2cfa1124aa769e69826d6` 的双亲依次是 `7b42160831263a624c9f3d4aa34682a79f96b25d`、`cc29f82c03dd6973ac7093c971d04aa5599df14e`。合并树 `02af4d7f1787f0142fcc9f2193e47640435a5d02` 与预合一致，无冲突。
- 原工作台仅接受六字段建图或功率专用目标。旧告警图在场景面板可保存目标意图，但原图没有交付责任。工作台与画布读回原先都会拒绝额外顶层字段，发布候选和试算都仅按双参构造告警计划。
- 显式选择仅增加 `alarmTarget` 的 `id` 与字符串 `bindingRevision`。服务端按空间、组、成员和 `AlarmPlan.deliveryContract()` 的十个字符串与四个时间字段复核 HTTP 目录，使用原资源解析器计算摘要。原图顶层 `alarmDelivery` 携带目标、版本和摘要，与场景的一项目标成对匹配。未选时省略旁路，参数模板不继承旧目标。
- 旁路固定在 `sustained-alarm.out`。四条交换包含到 `mapping.in` 的原边，`count.out` 仍是唯一审计终点。原图保持 PARTIAL。工作台可核验发布候选，候选不代表发布、运行或交付成功。
- 固定版本的 `AlarmAdmission` 和 `OperatorPlanAdmission` 均拒绝执行带目标的计划。隔离试算复核原修订和授权后返回 409 `ALARM_DELIVERY_RUNTIME_UNAVAILABLE`，不读取脚本、不提交或外发、不生成报告。画布保留目标并显示禁止原因。旧无旁路告警图仍按原图回放，验证触发、恢复、缺测与计数。

## 受控验证

`AlarmDeliveryIT` 使用独立测试目录、内存行、真实工作台控制器、五个算子发行件和 Chrome 页面。页面通过进程管道转交请求及响应，不生成资源摘要或改写编辑状态。测试配置只用于隔离目录和发布候选核验，未对生产配置或外部系统授予任何权限。

首轮 `AlarmDeliveryIT` 失败原文（脱敏）为 `drift alarm-delivery-local.mjs:115 output-targets-200 scenario-forms-200 plan-preview-200 plan-preview-200 saves-422`。首轮日志只记录到保存 HTTP 422，没有保存该响应体的诊断码。第 115 行等待页面显示 `GRAPH_CONFIGURATION_NOT_ADMITTED`，实际模板只渲染中文说明和定位。保留原等待上限和断言，增加告警分支的可追溯诊断码与操作提示，并将断言关联到点击后新增的保存、原图和原修订。首次报告单独保留于本地测试输出，未提交原日志。

- 第二轮已核 R7 建图后变更目录成员顺序，保存时绑定修订不变而摘要漂移。页面保留编辑标题和修订 1，本次新增保存返回 422 与 `GRAPH_CONFIGURATION_NOT_ADMITTED`，提示核对预检、`sustained-alarm.out` 和 `/alarmDelivery`，可重选目标。该诊断也可由其他配置问题引起。选 R8 后再次保存，失败位置为 `retarget alarm-delivery-local.mjs:153`，只记录到 `saves-200`，未证明修订 2 读回。
- 第三轮 `drift alarm-delivery-local.mjs:143 COMMITTED 1 PARTIAL` 停在 R7 显示后等待保存按钮可用。保存和 `revisions/1` 的 200 均属于首次保存，尚未点击漂移保存。分步记录区分路由接收、Java 转交、控制器响应、页面转发、浏览器收包及修订回读。第二、三轮均未记录到能直接确认会话退出原因的证据。
- 第四轮前检查发现页面夹具将本地空间复核也排在串行 Java 管道中，可能触发客户端复核超时并退出。将 `operator-access` 留在原鉴权处理器直接响应，建图、目录、预检和保存继续串行进入控制器。未更改权限值、生产鉴权、轮询、等待上限或业务断言。

第四轮 `AlarmDeliveryIT` 通过。首次保存 R1 仅有计数审计。重新建图时目录撤权返回 403 `ALARM_TARGET_UNAPPROVED`，版本变化返回 409 `ALARM_TARGET_VERSION_CHANGED`，重选前阻止提交。R7 摘要漂移时引用当前图号、原修订 1 和新保存号，断言当次恰好新增一个 422 回执，响应码与页面诊断码一致，标题未丢。按提示选 R8 后以另一保存号提交，结果为 `COMMITTED`、修订 2、`PARTIAL`。该次保存正文与指定修订原图和编辑器原文一致，重新打开当前图后核对旁路、四条交换、计数审计和单一目标。换组再返回，之前延迟返回的目录不会回填。

同一用例还检查旧修订留存、模板不带出外发、缺少配对或擅改连线拒绝、禁用单边输出面板、撤权与契约不符、去掉旁路的计划被拒绝、隔离报告为空和持有的包引用不变。候选计划能往返解码，指纹与移除旁路的负例不同。执行拒绝通过计划准入校验验证，没有提交正式运行。

### 验证结果

- 定向 Maven 结果按各自最后一份报告统计，共 31 项通过，无跳过。场景规划 18、隔离试算 3、无旁路告警试算 1、功率发布 2、功率终点 2、采样发布 3。受控页面 `PowerCanvasIT` 和 `AlarmDeliveryIT` 各 1 项，分别通过于第二轮和第四轮，非同一轮全部通过。
- 补充 422 提示与重选单测之前，早版前端定向通过 102 项，构建通过。该记录与下列最终版分开统计。

### 最终版前端复跑

在干净的 `099523ee901b5efe80bc9d5b332e1cbd87d78f29` 上使用 Node 24.14.1 串行执行。仅使用本地前端与模拟路由，本轮未启动后端或重跑 Maven。

- 清单中 17 个不同的单测文件共收集 103 项，通过 103 项，失败、取消、跳过和待办均为 0。新增用例核对重选只替换事件目标，错组、改包、误接到计数或旧目标错版均不得覆盖原编辑。
- `npm.cmd run build` 退出码为 0，`vue-tsc --noEmit` 和 Vite 构建通过。Vite 提示部分压缩后分块超过 500 kB，未调整构建配置或告警阈值。
- 单独运行完整 `scenario-authoring.spec.mjs`，未按名称筛选。Playwright 实收 `Running 16 tests using 1 worker` 和 `16 passed`，无重试或跳过。Chrome 使用本地回环地址，测试路由模拟工作台响应，未验证真实授权与持久化。

| 按原筛选范围核对通过项 | 换组清空且不写入 | 空白建图与预检 | 其他用例 | 合计 |
| --- | ---: | ---: | --- | ---: |
| METER、WINDOW、ALARM、POWER | 4 | 4 | 表底两支截止与提交撤权 1 项 | 9 |
| PRESSURE、REALTIME 及参数模板 | 2 | 2 | 原修订无权、修订不符、重新绑定后只保存新图 3 项 | 7 |

## 定向复跑

Java 17，已预热的 Maven 本地缓存，按锁文件安装的前端依赖、Node 24.12+、Chrome。工作台测试读取已有功率、告警、表底和窗口算子发行包并复核摘要。先在当前命令会话给 `$cache` 指定缓存根目录，从仓库根目录串行执行。

```powershell
Set-Location platform
$settings = (Resolve-Path -LiteralPath build-support/maven-central.settings.xml -ErrorAction Stop).Path
if (!$cache -or !(Test-Path -LiteralPath (Join-Path $cache 'org/springframework/boot'))) { throw '离线缓存不可用' }
foreach ($case in @('PowerPublicationIT,PowerTerminalTest,ScenarioPlanningTest,AlarmFormTrialIT,IsolatedTrialTest,SamplingPublicationTest', 'AlarmDeliveryIT,PowerCanvasIT')) {
  & mvn.cmd -B -ntp -o -gs $settings -s $settings "-Dmaven.repo.local=$cache" -pl workbench-service -am "-Dtest=$case" '-Dsurefire.failIfNoSpecifiedTests=false' test 2>&1 |
    ForEach-Object { if ($_.ToString() -match '^\[INFO\] (Tests run:|BUILD SUCCESS|BUILD FAILURE)') { $_.ToString() -replace ',? Time elapsed: [0-9.]+ s','' } }
  if ($LASTEXITCODE -ne 0) { throw '定向验证失败' }
}
```

仅复跑前端时，从仓库根目录执行以下命令。浏览器输出单独保存在本地忽略目录中。

```powershell
Set-Location platform/workbench-ui
node --test --test-concurrency=1 tests/unit/isolated-trial.test.mjs tests/unit/saved-trial.test.mjs tests/unit/alarm-script.test.mjs tests/unit/window-script.test.mjs tests/unit/trial-report.test.mjs tests/unit/alarm-delivery.test.mjs tests/unit/power-terminal.test.mjs tests/unit/energy-config.test.mjs tests/unit/energy-review.test.mjs tests/unit/graph-editor.test.mjs tests/unit/graph-temperature.test.mjs tests/unit/scenario-ports.test.mjs tests/unit/scenario-targets.test.mjs tests/unit/scenario.test.mjs tests/unit/window-scenario.test.mjs tests/unit/alarm-scenario.test.mjs tests/unit/meter-script.test.mjs
npm.cmd run build
node node_modules/@playwright/test/cli.js test scenario-authoring.spec.mjs --workers=1 --output=node_modules/.cache/verification-099523ee/browser
```

## 未覆盖项

未使用真实数据库、正式授权目录、Kafka、正式运行栈、代理或外部 HTTP 接收端。带目标告警图仍需执行层具备保留旁路的隔离能力后，才能开放整图试算。未验证真实持久化、实际交付、双模式十格及正式业务联验。未执行 C104 测试、负载、计时或性能工作，不冻结、不签收。
