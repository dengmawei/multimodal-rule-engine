# #167 同窗画布与隔离试算

2026-12-27，北京时间。受控的工作台与归档规划联验，不代表现场签收。原分支 `dengmawei/m3-fe25-trial-explanation`。原交付、合并和代码提交如下。

| 项目 | Git |
|---|---|
| 干净起点，与远端分支相同 | `70fc35e9c045375da597770d9109b4f775b15a4e` |
| 固定第二父，含 #214 C98、#216 C101、#217 FE19 | `84d72325f7fc3bacd380b3ab6f8ef49f317ab24d` |
| 两父按以上顺序，预合树与落地树相同 | `7636eb7095a96059a2d5969e11df02213e0f7230`，树 `e59ae2a22e840ec70ef38d872ddc11d8cabea870` |
| 代码、单测和联验程序 | `f977845223451bc3e34b7e70ecb817a8d015dbd8` |

证据提交用仓库根目录的 `git log -1 --format=%H -- platform/workbench-ui/tests/review/isolated-trial/canvas` 回读。尚无本次主线集成提交。

## 画布行为与验证范围

同窗场景在“隔离试算”视图中核验保存修订。预检、保存、隔离授权和正式运行分别判定。没有修改正式计划条件、场景策略、窗口插槽或后端。试算专用计划由服务端从本次保存图再审，展示字段、能力和上下游。字段定位使用画布端口，运行时以冻结成员为来源键，保留不同的业务测点编号。

[控制器联验](../../../acceptance/isolated-trial/CanvasTrialIT.java) 通过独立回环 HTTP 网关把随机测试凭据映射给 WindowFormTrialIT 的受控身份。GraphWorkbenchController 和 IsolatedTrialController 经 Spring MockMvc 分派。WindowTrialPackages 使用真实 ZIP、HTTP 发现与解析、独立规划进程。图的创建、CAS、意图和包引用由工作台服务及存储适配器执行。底层行、事务、报告存储、调试授权和来源使用上游测试夹具。Nginx 仅固定运行时引导、管理权限、算子目录及描述、空图列表，其他工作台请求代理给网关。[Chrome 程序](../../../acceptance/isolated-trial/canvas.mjs) 使用构建后的完整工作台，无拦截替换。

浏览器创建新图 R0，选择 U01、生成、预检、保存至 R1，逐项核对回读的图和编辑状态。服务端保存为 PARTIAL，普通计划为空，浏览器没有正式运行或调试入口。旧 R0 隔离计划返回 409 GRAPH_REVISION_CONFLICT。表中每种策略有独立的图、指纹和目录，复跑仅在同一策略和同一 R1 内比较。

| 路径 | 预期 | 实测与证据 |
|---|---|---|
| [缺来源](missing/result.json) | 允许保留草稿，禁止隔离执行 | 仅两个节点。409 GRAPH_PLAN_NOT_VALID，按钮定位到 window.in，零试算提交，[零报告](missing/isolation.json) |
| [及时](timely/result.json) · [脚本](timely/script.json) · [页面](timely/panel.png) | 10 秒已收截止，晚到不改写 | 两次 26 ℃，9 秒重启，12 秒接管的 5 秒读数为 LATE。第一次与第二次报告号、命名空间不同 |
| [完整](strict/result.json) · [脚本](strict/script.json) · [页面](strict/panel.png) | 受控 VERIFIED_MARKER 授权，两个来源分别推进 | 两次 28 ℃，9 秒重启，13 秒分别推进至 10 秒，无 LATE |
| 本地修改和撤权 | 不沿用旧输出 | 切换页签仍可 GET 原号及输出，逐字段相等。改名立即移除表格和核验资格。独立页面重开原保存稿复跑。收回调试权限后原号与计划均 403，面板清除 |
| [及时隔离](timely/isolation.json) · [完整隔离](strict/isolation.json) | 独立计划不授权正式运行 | GraphRunPreparation.forRun 拒绝 GRAPH_PLAN_NOT_VALID。图快照、保存意图、3 份引用和绑定目录前后一致。每图两个 POST 仅带隔离计划、请求及脚本引用，查证不新增报告 |

试算文件只含本次隔离 plan 引用和 `GraphDocuments.write(TrialReplay.Script)` 的原文 `scriptJson`。由受控夹具从本次已提交原件、实际归档回执和脚本生成。文件不授予权限，网页不上传事件、分区或目标，加载时重验隔离计划。脚本编辑后须精确匹配配套步骤才可准备提交。服务端按主体和引用从只读目录取原件。页面在回读时核验脚本原文 SHA-256、预期、步骤轨迹和实际输出。文件中的本地读数在回读前仅作输入参考。仓库样本绑定当轮图号，重建后须使用新生成的相应文件。

## 独立回放和隔离对照

另用[既有独立宿主](../../../acceptance/isolated-trial/README.md) 在本候选复跑 BrowserJournalIT。受控 Tomcat MVC、Nginx 和 Chrome，未走画布建图。按[原始 CSV](../../../../../docs/pump-samples/v2/) 核对 [26 ℃](independent/timely.json)、[28 ℃](independent/strict.json)、[告警中断](independent/alarm.json) 各两次。告警 40、150 秒缺测中断，50.001、170.001 秒重开，110 秒触发、200 秒恢复。每次原号回读相等。推进模拟图头后 stale 为真，旧计划 409，撤权后 403。直连匿名 401、授权 200，代理错误身份 403。

[Kafka 非空状态和两个本地接收端](independent/journal.json) 的试算前、试算后与换写者重开后三份快照相等。提交号 1，下一位置 22，状态 10/40，点及下游均 25，A、B 原各 1 请求和 1 效果，增量均为零。此探针包围独立回放。画布路径单独核对请求边界、草稿、目录和引用，未把该探针当作现场正式服务零写证据。

## 配置、复跑与失败记录

- Windows 10.0.26300，Temurin 17.0.19，Maven 3.9.10，Node 24.14.1，Vue 3.5.46，Vite 8.3.8，Playwright 1.65.1，Chrome 159.0.8154.113。独立回放另用 Kafka 4.1.2、Tomcat 11.0.27。Nginx 1.31.10 的 exe SHA-256 为 `920033401799d9e6abff5689aab0861f3ec25e5ef2b3e7a2a7e702d2d75f2391`。仅本机回环和每轮私有目录。
- 工作台配置版本用 Git blob 定位。Nacos 模板 `68a8c7ad8a6edb09ee75c1fed6af214dda0eb26c`，application.properties `020707b374a4b5e4fe2319b3b7f2ccc9778590ab`，V008 `4f7c4fee5cd0c0c6c5132196d6dc22533c05648b`，UI 锁文件 `a5da520d00e3ee8d5e021271904f5ea4c9d24ed8`。未变更 Nacos、部署开关或数据库。两个窗口包的摘要和测试来源摘要见各图的 graph.nodes。
- Vue 类型检查和构建通过，Vite 保留大块警告。前端单测 279/279。Chrome 固定响应先 40/40，扩展后 68/68，单 worker。服务端 IsolatedTrialTest 2、ScenarioTrialMaterialIT 2、TrialReplayIT 6、WindowFormTrialIT 1 均通过。独立 BrowserJournalIT 1/1。最终画布 CanvasTrialIT 同轮 3/3 通过，耗时 656.2 秒，无跳过项。

在仓库根目录使用 PowerShell。需要已装 UI 依赖、Chrome、本机批准的 Nginx 路径和 Maven 离线依赖。独立回放另用[此前步骤](../../../acceptance/isolated-trial/README.md)的独立目录、Kafka 依赖和 joint.ps1，四包摘要逐一核对。本轮两个演练归档均来自上述合并树，服务端无生产改动。canvas.ps1 在临时副本只将上游测试 Host、bundle 两个辅助成员改成包可见，完整保留原断言。

~~~powershell
$lab = Join-Path $env:TEMP ('canvas-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $lab -ErrorAction Stop
$ui = (Resolve-Path platform/workbench-ui).Path
git archive --format=tar -o "$lab/source.tar" HEAD platform ':!platform/docs' ':!platform/evidence' ':!platform/workbench-ui'
git archive --format=tar -o "$lab/samples.tar" HEAD platform/docs/pump-samples
Push-Location $lab
tar -xf source.tar
tar -xf samples.tar
Set-Location platform -ErrorAction Stop
mvn.cmd -B -ntp -o -pl workbench-service -am test '-Dscenario.archives=true' '-Dtest=WindowFormTrialIT,ArchiveTest,AlarmArchiveTest,ScenarioTrialMaterialIT,TrialReplayIT,IsolatedTrialTest' '-Dsurefire.failIfNoSpecifiedTests=false'
if ($LASTEXITCODE) { throw 'Upstream failed' }
Pop-Location
Push-Location $ui
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- scenario-ports.spec.mjs graph-ports.spec.mjs isolated-trial.spec.mjs rule-trial.spec.mjs window-evidence.spec.mjs scenarios.spec.mjs workspace.spec.mjs workspace-review.spec.mjs graph-temperature.spec.mjs --output="$lab/chrome"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tests/acceptance/isolated-trial/canvas.ps1 -Lab $lab -Nginx $env:NGINX_EXE
if ($LASTEXITCODE) { throw 'Canvas failed' }
# 使用脚本输出的 canvas-<uuid> 目录作为首个命令的可选参数，可核对新一轮样本。无参复查本次归档。
node tests/acceptance/isolated-trial/verify-canvas.mjs
node tests/acceptance/isolated-trial/verify.mjs tests/review/isolated-trial/canvas/independent
Pop-Location
~~~

[失败原始摘录](failures.json)。首次归档漏掉 hourly-events.csv，event-count ArchiveTest 报 NoSuchFile，补入同一提交的 pump-samples 后重跑。初次 PowerShell 脚本报 InvokeMethodOnNull，改为兼容 Windows PowerShell 的纯 ASCII 脚本。首次画布三组中两组在第二次计划请求期间触发 5000 ms 的页面断言超时，改为等待该请求并断言 200。下一轮及时策略重开页面时恰遇串行网关处理前页自动预检，Nginx 记录 GET 499，新页 85000 ms 未见预检，整轮失败。现逐次断言编辑预检 200 后再开新页面。拒绝路径区分 409 顶层错误码和 403 错误信封。保留上述失败，不把超时计作通过。共享 Git 锁提示未作清理。

## 联调缺项

- C103 的实际身份、在线宿主、真实来源审批和站点部署尚未验证。不可把 `test.window-reading` 或本机 VERIFIED_MARKER 当成现场来源证明。当前目录与浏览器脚本由测试夹具配套产生，现场仍需受控分发同一主体及图修订的脚本原件。正式环境 MySQL、Nacos、服务发现、目标接收及真实审计链均未覆盖。
- FE19 四节点告警计数场景仍受上游限制。110/200 秒来自独立三节点告警链。窗口专用编辑插槽由 FE21 负责。未将试算结果用于正式发布或启动。
- 同一候选接入 C103 后，用真实授权和无权身份复跑保存、同版查证、撤权、换版与材料错版，比较正式状态、审计、发送和目标接收计数。主线集成、主线复验和议题关闭留给协调端。
