# #156 窗口面板同图联验

2026-12-27，分支 `dengmawei/m3-fe21-window-editor`。原独立组件和固定响应见[首轮记录](README.md)。本轮使用真实工作台控制器、HTTP 归档规划和受控事务端口。**当前场景仍为 PARTIAL，不能试算或运行。** 正式身份、在线宿主、生产持久化和主线签收仍待核对。

## 候选与操作

- 开工时本地、跟踪分支及 origin 原分支同为 `d5f25fb598fc5ae12ffc7e33807df91cb8a9b8eb`，工作区干净。固定 origin/main `84d72325f7fc3bacd380b3ab6f8ef49f317ab24d`。按上述顺序核对合并 `e6ed8da44dd10755a250a374003be09b8e24f91c` 的两父，无文本冲突，原窗口面板保留。Git 提示共享 packed-refs 锁占用，未清锁。
- 使用 FE19 #147（84d7232）公共插槽、C101 #172（0060fc7）[表单及预检](../../../../workbench-service/scenario-planning.md)、C91 #160（9ab5eff）[原包与统计规则](../../../../operator-examples/window-aggregation/README.md)。代码 `dccad1819c3acc6df494fd67f9cc83be38a0290d`，本轮证据提交见 `git log -1 -- tests/review/window-panel/integration.md`。后续集成与主线 SHA 由协调端记录。
- 在工作台建图选择同窗均温，完成机组与点位预检后选中 window 或 equal，打开「配置窗口与同窗关联」。导入[按时输入](../../../../build-support/local-integration/pump-samples/v2/unit-temperature-on-time.json)或[迟到输入](../../../../build-support/local-integration/pump-samples/v2/unit-temperature-late-reading.json)。文件只在浏览器内演算，不向控制器发送。示例中的 D1、D2 和有效期 15 秒仅用于核对口径。正式图按授权绑定获取成员，HELD 使用来源逐条提供的原 validUntil。
- [窗口面板](../../../src/graph/window/ScenarioWindow.vue)只在 WINDOW 两个业务节点挂接。统计法、周期、门槛和刷新一次 applyBatch 修改两份配置。成员数或比例仅写 equal，时间策略由公共场景表单核准。来源、拓扑、终端和编辑历史由原工作台持有。没有修改其他面板、试算入口或服务生产代码。

## 代理实测

[R2 按样本 30 ℃](proxy/SAMPLES.png) · [R2 完整分支 28 ℃](proxy/HELD.png) · [同一配置对照及时截止 26 ℃](proxy/timely.png) · [390 像素首屏](proxy/mobile.png)

[代理断言](../../acceptance/window-scenario-proxy.mjs)从同一候选分别启动两个独立的空白 R1。两例先在 10 秒窗输入按时样本，HELD 28 ℃，改 SAMPLES 30 ℃。切回 HELD，迟到样本在截止标记后接管，D1 只保留 10×9 + 30×1，均值 12 ℃，与 D2 的 40 ℃ 等权得 26 ℃。等可信进度的样本分支第 12 秒仍等待，第 13 秒纳入 20 ℃ 的 4 秒，D1 为 16 ℃，等权得 28 ℃。样本切换未产生参数差量。

| 验证项 | 预期和实际 |
| --- | --- |
| 错窗与修复 | 从画布高级 JSON 仅把 equal 的窗尾改为 20000，控制器返回 BLOCKED、INVALID，WINDOW_MISMATCH 指向 equal 的 /window，归档规划器同时拒绝 WINDOW_INPUT_MISMATCH。点击定位选中 equal，撤销后恢复 PRECHECKED，编辑序号 3 |
| 按样本平均 | 两节点同时保存 SAMPLES、TIMELY、5000 毫秒刷新，equal 最低两台。R2 编辑 4 回读图、编辑状态与发送内容一致，按时和迟到文件均为 30 ℃ |
| 按时长加权 | 先经公共表单核准 STRICT，双节点 EVENT_TIME。覆盖 75%，每 5000 毫秒刷新，全员参与。R2 编辑 5 回读两节点 HELD、STRICT，按时与迟到均为 28 ℃，迟到样本对照及时截止为 26 ℃ |
| 权限与旧版本 | 受控只读身份读取 R1 仍为空图，提交保存与预检均被控制器拒绝 403 GRAPH_WRITE_FORBIDDEN。原写入者使用 R1 再预检返回 409 GRAPH_REVISION_CONFLICT |
| 准入与影响 | 真实预检返回 PRECHECKED 和 PARTIAL，缺来源警告定位 window.in、/nodes/source，plan 为空，无试算指纹。UI 无运行或调试按钮，R2 隔离计划返回 409 GRAPH_PLAN_NOT_VALID。未补造来源、裁剪图或开放运行 |

本机 Nginx 在独立临时前缀和随机回环端口提供 dist，代理工作台请求到测试 HTTP 桥，通过 Spring MockMvc 调用 GraphWorkbenchController、IsolatedTrialController。HttpPackagePlanningClient 在另一个回环端口执行发现与解析，规划器由实际 ZIP 加载。Nginx 固定提供测试登录投影、包目录、描述符、空图目录。身份、资产、安装证明、时间许可、图存储和保存协调器使用[受控夹具](../../../../workbench-service/src/test/java/io/gewu/platform/workbench/graph/application/ScenarioPlanningTest.java)。403 在测试授权端口拒绝后由控制器返回。未验证真实身份、MySQL、Nacos、正式包目录、跨进程撤权及在线交接。

## 环境和复跑

Windows 11，Temurin 17.0.19、Maven 3.9.10、Node 24.14.1、npm 11.11.0、Vue 3.5.46、Vite 8.3.8、Playwright 1.65.1、Chrome 159.0.8154.113、Nginx 1.31.10。沿用工作台锁文件与原配置。以下为本轮 SHA-256。

| 文件 | 摘要 |
| --- | --- |
| window-statistics-1.0.0.zip | 8d74d42ff3a7e6dd03e865bf19fb45dfddc34574b164de87880e92aaa2cfbe6c |
| same-window-1.0.0.zip | 318d9a873108ef08a4d326b44090852996655e0bd38a2d6e8c01d20856244e01 |
| workbench-service/src/main/resources/graph/scenario-forms.json | 27d28f5f57ef80da5a16aa285792e8ab6a2dcc3a6e321b0c075e7aacb89b734d |
| workbench-ui/package-lock.json | 20e90d8d74aef3df363e4eb7bc7f76f4bc45ae93021801be13504a387309aa6a |

在 platform 执行，使用本机隔离环境和缓存，首次运行前按锁文件安装前端依赖。检查指定测试类和数量，不能仅凭反应堆成功判定。

```powershell
mvn.cmd -o -B -ntp -pl workbench-service -am verify "-Dscenario.archives=true"
Set-Location workbench-ui
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- scenario-ports.spec.mjs graph-ports.spec.mjs window-panel.spec.mjs window-evidence.spec.mjs graph-temperature.spec.mjs graph-pressure.spec.mjs rule-trial.spec.mjs scenarios.spec.mjs --output=test-results/window-final
Set-Location ..
$env:WINDOW_PROXY_EVIDENCE='test-results/window-proxy'
mvn.cmd -o -B -ntp -pl workbench-service -am test "-Dscenario.archives=true" "-Dtest=ScenarioPortsBrowserFixture,ScenarioPlanningTest,HttpPackagePlanningClientTest,IsolatedTrialTest,ScenarioTrialMaterialIT,TrialReplayIT" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dscenario.nginx=D:/work/nginx-1.31.10/nginx.exe"
mvn.cmd -o -B -ntp -pl operator-examples/window-aggregation -am -Pwindow-pipeline test "-Dtest=WindowPipelineIT,ArchiveTest,WindowTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```

## 复测与待办

首轮 UI 类型检查失败，修正失败投影的字段形状、样本数组和插槽参数类型后构建通过。首次代理专项 2/2，但侧栏过窄，截图被滚动容器裁切。改为由原节点打开窗口对话框，补测窄屏。生产包保留 Vite 分块警告，主脚本 600.97 kB。单测 281/281，含[场景专项](../../unit/window-scenario.test.mjs) 5 项。带归档的 workbench-service 依赖链 verify 通过，服务模块 197 项。

最终归档专项 41/41，无失败或跳过。ScenarioPlanningTest 18 项、ScenarioPortsBrowserFixture 8 项（原六场景与窗口两种配置）、HttpPackagePlanningClientTest 5 项、IsolatedTrialTest 2 项、ScenarioTrialMaterialIT 2 项、TrialReplayIT 6 项。后两类仅作材料与既有回放回归。两次代理专项的候选预检摘要如下，不能用作执行计划指纹。

```text
PASS WINDOW SAMPLES 159.0.8154.113 R2 4 sha256:6cce90c3facac0d3ceac9d2f8dc9d679f9b161480f62e56b94b37ff02e89c7fb PARTIAL TIMELY WINDOW_MISMATCH equal /window, 403 write, 409 stale, 409 trial
PASS WINDOW HELD 159.0.8154.113 R2 5 sha256:31dd352f9709d84b356532f9cd5f655eda81af8b147140bd1b05b07b85e46a42 PARTIAL STRICT WINDOW_MISMATCH equal /window, 403 write, 409 stale, 409 trial
```

Chrome 固定响应与组件回归按上述八个测试文件运行，单进程零重试，57/57 通过，耗时 5.9 分钟。覆盖旧图、撤销、返回定位、缺可信进度、授权与撤权，未合并统计为全量 Chrome。

C91 [精确包回放摘录](proxy/window-pipeline.txt) 对应 ArchiveTest 1、WindowPipelineIT 1 和 WindowTest 9，11/11 通过。两包静态验证通过，16 组按时与迟到、本地与外部、两种统计法与两种截止组合均相符。独立回放采用现有 C91 测试输入、分支时间线和 ManagedTimeHost，测试显式将成员结果交给组键。该轮不消费上述 R2 图，不能据此认定在线阶段交接或 R2 试算通过。

待 C103 使用正式主体、获准来源、同版本资源和分区材料，在同候选重跑上述步骤，核对带来源的三个节点、审计终端、真实撤权及旧修订读回。FE25 与宿主另验同图试算，正式运行和主线回归未签收。
