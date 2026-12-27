# #167 窗口编辑、结果输出与隔离试算合并复测

2026-12-27，北京时间。工作区 `m3-fe25-trial-explanation`，分支 `dengmawei/m3-fe25-trial-explanation`。本轮只消解画布接线重叠并扩展验证，未修改工作台服务、正式运行门槛或独立试算协议。

| 核对项 | 结果 |
|---|---|
| 干净原交付，与远端同名分支相同 | `c90f9d886b62a29ad65904f7a59a742b8af8c710` |
| 启动时的远端 main，含窗口、告警、计量和输出 | `52455eb61bc7785549722b791fc5f32591bf68d9` |
| 合并提交，以上顺序为两父 | `17550e223a265504359e650a47024ad8ec18d957`，树 `a1fa3938e3ad47cd90bdd9eb3a1ccbc1e36c2053` |
| 联验程序 | `b01e8ef1fdb95336dd5c4fe29e3722ea605aa4cd` |

`git merge-tree` 预检与实际均为两文件三处重叠。对第二父，WorkspacePages.vue 只增试算提示一行，GraphWorkspace.vue 只增异步加载与面板三行。保留结果输出提示、ScenarioWindow、AlarmSettings、AlarmPanel、EnergyNode、EnergyReview、ScenarioOutputs、CanvasOutputs 以及原插槽。Git 曾提示共享 packed-refs.lock 已存在，未触碰该锁。证据提交可从仓库根用 `git log -1 --format=%H -- platform/workbench-ui/tests/review/isolated-trial/panels` 回读。本次尚未集成至主线。

## 受控联验

[联验入口](../../../acceptance/isolated-trial/canvas.ps1) 新增可选 `-Panels`。保留无参数的原校验分支、[历史报告与失败记录](../canvas/README.md)。本轮用扩展模式运行三组，测试程序在[隔离夹具](../../../acceptance/isolated-trial/CanvasTrialIT.java)中搭建回环 HTTP，经独立 Nginx 为 Chrome 提供 Vue 构建产物。运行时引导、管理权限、包目录摘要、空列表使用固定数据。其余工作台请求由真实 GraphWorkbenchController 和 IsolatedTrialController 经 MockMvc 分派。场景与保存走工作台原服务、MyBatis 适配器和内存行，算子使用实际 ZIP、两阶段归档规划 HTTP 及独立规划进程。报告库、事务、身份、来源、目标目录、时间能力均受控。窗口来源使用 `test.window-reading`，正式来源未接入。

[浏览器用例](../../../acceptance/isolated-trial/canvas.mjs) 从空白图 R0 建图。正向场景在 equal 节点打开 FE21 面板，把每泵最低覆盖 100% 改为 75%，应用后核对窗口统计和同窗关联两个原始节点。保存回读的图及编辑状态与提交内容相等。每种策略独立建一张图，每张图的两次试算均绑定该图同一 R1、同一脚本摘要与计划，报告号、请求号、隔离命名空间分别独立。两种策略不共用图号或计划指纹。下列截图来自真实页面，JSON 记录图、控制器请求、回执、轨迹与实际值。

| 核验点 | 预期和实际 |
|---|---|
| [缺来源](missing/result.json) | 原两节点保存为 PARTIAL，专用计划 409 GRAPH_PLAN_NOT_VALID，点错误回到 window.in。没有生成报告或试算请求 |
| [及时](timely/result.json) · [配置](timely/window.png) · [试算](timely/panel.png) · [输出](timely/output.png) | 编辑序号 2，无目标，9 秒重启，10 秒按已收截止。12 秒接管的 5 秒读数判迟到，两次均 26 ℃ |
| [完整](strict/result.json) · [配置](strict/window.png) · [试算](strict/panel.png) · [输出](strict/output.png) | 核对可信进度后启用 STRICT，在 FE24 选择 equal/out，映射 mean 到 window-mean R3 的 DECIMAL:42:18 ℃ 字段，编辑序号 4。9 秒重启，13 秒两路进度覆盖 10 秒，无迟到判定，两次均 28 ℃ |
| [版本与权限](proxy-plans.json) | 全部 R0 再查 409 GRAPH_REVISION_CONFLICT。正向图首次缺调试授权 403 ACCESS_DENIED，报告库为空。独立授权后专用计划通过。完整策略目录改成 R4，R1 上保留的 R3 引用重审返回 409 SCENARIO_TRIAL_PLAN_CHANGED。撤权后原号和计划均 403，清空表格 |
| 切换与失效 | 每次从试算到结果输出再返回，原报告 ID 和结果不变。切到编排画布再返回，GET 原号及输出与首份报告逐字段一致。仅改标题即失效，表格移除，未保存时无法核验。第二个独立页面从保存稿重新预检，不继承本地改动 |
| 普通计划与写入边界 | 两张图普通计划均为空，未出现运行或调试入口，GraphRunPreparation.forRun 拒绝 GRAPH_PLAN_NOT_VALID。保存快照、意图、三个包引用和测点绑定目录前后一致，见[及时](timely/isolation.json)与[完整](strict/isolation.json)对照。仅完整用例显式轮换发布目标目录，未修改测点绑定目录 |

**带输出配置的准入范围**　受测版本支持带发布意图的三节点同窗图。只读目标目录给出同组及精确字段，未配接收地址、写授权或发送器。端点仍为 DISCARD_AUDITED，未增加正式输出算子或交付路径。FE24 的“不可试算或运行”提示容易被理解为整张图都不能试算。本轮保留该面板原文，实测发布意图不授予运行或试算权限，独立授权的隔离计划可以模拟输出。未验证绑定真实正式接收端的图。

**请求证据**　[缺来源](missing/proxy-writes.json)、[及时](timely/proxy-writes.json)、[完整](strict/proxy-writes.json)保留 Nginx 全量非 GET 的路径、方法和状态。与浏览器请求逐条相等，除建图、生成、预检、保存外，每张获准图仅两次 ISOLATED 提交。两次原号查证均无重提。页面只发送版本引用，读取输出后按本次[及时脚本](timely/script.json)、[完整脚本](strict/script.json)的原文 SHA-256 再核实。新图不得复用旧文件。

**独立回放与正式协议探针**　另在同一候选的独立 Tomcat、Nginx 与 Chrome 运行 BrowserJournalIT。[及时](independent/timely.json)、[完整](independent/strict.json)和[计时中断](independent/alarm.json)各运行两次，分别输出 26 ℃、28 ℃，以及 110 秒触发和 200 秒恢复。图头推进后旧报告 stale，撤权后调用被拒。[Kafka 本地非空状态](independent/journal.json)在回放前、后及换写者重开后完全一致。两个本地接收端各维持一份请求和效果，未新增。该探针包围独立回放，画布用例另以请求清单、保存状态与引用数判定，均未接入生产目标。

**保留的失败**　[第一轮摘录](failure.json)中，完整策略应用发布目标后同时发起重预检和目录重读。串行测试网关先处理约 22 秒的规划，第二次目录请求在 15 秒时取消，Nginx 记录 499，页面显示 RESULT_UNKNOWN，字段断言失败。调整仅限测试网关，独立处理目录 GET，内存图与报告仍串行。新断言要求目录重读 200，原网络时限和业务断言未放宽。

## 回归与复跑

Windows 10.0.26300，Temurin 17.0.19，Maven 3.9.10，Node 24.14.1，Vue 3.5.46，Vite 8.3.8，Playwright 1.65.1，Chrome 159.0.8154.113，Nginx 1.31.10，独立演练使用 Tomcat 11.0.27、Kafka 4.1.2。工作台 Nacos 模板、application.properties、V008 沿用[上轮记录](../canvas/README.md)的版本。未启用线上开关。

- Vue 类型检查和构建通过，Vite 有大块警告。单测 334/334。Chrome 单 worker 固定响应及本地组件回归 93/93，另有输出组件 5/5。后者使用私有临时副本，原 58659 改为动态端口，URL 取实际监听地址，断言不变。其余测试直接用本工作区。
- 三个算子归档测试通过。工作台 IsolatedTrialTest 2、ScenarioTrialMaterialIT 2、TrialReplayIT 6、WindowFormTrialIT 1 均通过。独立 BrowserJournalIT 1/1。CanvasTrialIT 扩展模式最终 3/3 通过，无跳过，耗时 730.6 秒。原始代理日志、整理后的样本、独立回放证据和此前不带参数的旧样本均通过校验。
- 在仓库根按[归档说明](../../../acceptance/isolated-trial/README.md)准备私有 C 盘临时目录及 Kafka 依赖。使用同一提交的两份独立服务归档，四个算子包由第一份生成并拷至第二份对应目录，joint.ps1 核对四包摘要。以下命令在第一份的 platform 下开始，`$lab` 为其根目录，`$ui` 指本工作区 platform/workbench-ui，`$journal` 为第二份根目录，`$env:NGINX_EXE` 为本机批准的程序。canvas.ps1 仅在临时归档调整 WindowFormTrialIT 两个辅助成员的包内可见性。

~~~powershell
mvn.cmd -o -B -ntp -pl operator-examples/window-aggregation,operator-examples/condition-routing,operator-examples/sustained-alarm -am test '-Dtest=ArchiveTest,AlarmArchiveTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl workbench-service -am test '-Dscenario.archives=true' '-Dtest=WindowFormTrialIT,ScenarioTrialMaterialIT,TrialReplayIT,IsolatedTrialTest' '-Dsurefire.failIfNoSpecifiedTests=false'
Set-Location $ui
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- alarm.spec.mjs energy-node.spec.mjs energy-review.spec.mjs metering.spec.mjs window-panel.spec.mjs scenario-ports.spec.mjs graph-ports.spec.mjs isolated-trial.spec.mjs rule-trial.spec.mjs window-evidence.spec.mjs scenarios.spec.mjs workspace.spec.mjs workspace-review.spec.mjs graph-temperature.spec.mjs --output="$lab/chrome1"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tests/acceptance/isolated-trial/canvas.ps1 -Lab $lab -Nginx $env:NGINX_EXE -Panels
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tests/acceptance/isolated-trial/joint.ps1 -Lab $journal -Nginx $env:NGINX_EXE
# 核对本次归档。复跑时可将参数换成 canvas.ps1 打印的目录和 $journal。
node tests/acceptance/isolated-trial/verify-canvas.mjs tests/review/isolated-trial/panels --panels
node tests/acceptance/isolated-trial/verify.mjs tests/review/isolated-trial/panels/independent
~~~

## 现场缺项

真实身份、在线宿主、生产来源审批、目标实际写权、MySQL 持久化与现场审计尚待 C103 和集成环境验证。脚本由本轮夹具从保存原件与审批目录产生，重建图需使用新文件。未证明正式发布、真实交付或四节点告警计数图的独立试算。主线集成、复验和议题处理由协调端负责。
