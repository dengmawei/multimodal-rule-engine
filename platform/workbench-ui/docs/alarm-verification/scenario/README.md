# #157 持续告警与事件计数的场景草稿联验

2026-12-27 北京时间。仓库 dengmawei/multimodal-rule-engine，分支 `dengmawei/m3-fe22-alarm-editor`。本轮接入正式节点配置，保留[原独立样本及历史记录](../README.md)。当前结论限于预检、草稿和独立归档测试。

## 基线与配置

- 启动时分支干净，本地和远端交付均为 `c96da4b6cd7e2170e7630cfe31936a5cbad5301d`。固定 main 为 `84d72325f7fc3bacd380b3ab6f8ef49f317ab24d`。合并提交 `82c3c1693da1b76ebd1e0d5c357c1e7386b4efc4`，按上述顺序核对双亲。仅 GraphWorkspace.vue 文本冲突，兼保原样本、公共端口及专项插槽。接线与测试提交 `ab8ea1ddc4f1f46102a61337b67baccd57b1c6e5`，本目录另交。主线集成 SHA 待协调端记录。
- FE19 #147 `1b1ea0d`、C101 `999777e` 分别经 #217、#216 合入。使用 C89 `5381b35`、C92 `07f9f0c`、C93 及映射联验版 `b476d4c`。工作台生成的四个 1.0.0 包绑定、真实 ZIP 摘要、代次、窗口和编辑序号见[修订 2 回读](revision.json)。原 FE17、C77 版本见上一轮记录。
- Windows、Temurin 17.0.19+10、Python 3.11.9、Node 24.14.1、npm 11.11.0、Vue 3.5.46、Vite 8.3.8、Playwright 1.65.1、Chrome 159.0.8154.113、Nginx 1.31.10。package-lock.json SHA-256 为 `20E90D8D74AEF3DF363E4EB7BC7F76F4BC45AE93021801BE13504A387309AA6A`，graph/scenario-forms.json 为 `27D28F5F57EF80DA5A16AA285792E8AB6A2DCC3A6E321B0C075E7AACB89B734D`。未改部署配置、业务库或服务代码。

## 操作与边界

在规则编排的空白草稿选择“持续告警与计数”，选授权机组、温度角色和精确包，生成后点选四节点之一。[告警面板](../../../src/graph/alarm/AlarmSettings.vue) 通过 alarm 插槽接收当前选中项、修订和服务预检。按具名条件只读显示阈值。修改时长、恢复依据和定义版本，设置去重动作、保留时长及容量，点击“应用告警与计数并预检”，再保存草稿。applyBatch 同步三个节点 configJson。回读沿用原图，不把本地样本或目标回执写入运行状态。切换成明确为假时移除可选 recovery，其余字段仍按原协议检查。仅识别本场景的完整机组温度配置，其他谓词沿用包编辑器。

[代理脚本](../../../tests/acceptance/alarm-proxy.mjs) 经原有 [FE19 入口](../../../tests/acceptance/scenario-ports-proxy.mjs) 和独立回环 Nginx 加载生产 dist。临时 HTTP 桥调用 Spring MockMvc 中的 GraphWorkbenchController 和 IsolatedTrialController。工作台真实执行场景生成、两阶段 HTTP 规划、预检、保存前复核与读取。规划端为 ScenarioPlanningTest 的本地服务，加载实际归档规划器。身份、可见目录、资产、时钟许可、包安装、保存协调器和存储是受控夹具。未用固定业务响应替代预检及草稿保存。

| 预期 | 实测 |
| --- | --- |
| 不可见机组拒绝，旧修订不能覆盖 | 不可见组建图 403 GROUP_NOT_VISIBLE。保存后用 R1 预检返回 409 GRAPH_REVISION_CONFLICT |
| 断开完整变化必须定位，单边修复保留其他节点 | 删除首边得到 INVALID、SCENARIO_EDGE_MISSING，指向 sustained-alarm.in 的 /ports/in。定位后恢复 condition.out 并重新预检，编辑 3 通过 |
| 来源定义不一致应阻断 | 仅改预检副本映射版本，返回 BLOCKED、SCENARIO_PARAMETER_MISMATCH，定位 mapping /definitionVersion。见[诊断和零秒候选](checks.json) |
| 零秒、独立恢复、缺测和换版 | 编辑 4 两段 0，告警和映射版本 2，省略 recovery。编辑 5 改为 60/30 秒与独立 cool，两处版本 3。两次预检均通过。固定样本推演 0/120 和 110/200 秒，原包测试另核对第 40、150 秒的候选取消 |
| 保存回读保留显式映射和计数设置 | 200 返回 R2，图和编辑器与提交相等。[面板回读](panel.png) 保留映射、触发与恢复次数、对象去重范围及窗尾 7200000 毫秒。机组映射 objectId 为空，命中 DISTINCT 缺少对象时提示 MISSING_OBJECT，不从成员数推算泵数 |
| 完整链未获准试算或运行 | 四节点三条边均保留，PRECHECKED、PARTIAL，无冻结计划、无试算指纹，SCENARIO_TRIAL_CHAIN_UNSUPPORTED 定位 mapping.in。运行和调试入口未开放，隔离计划接口 409 GRAPH_PLAN_NOT_VALID |

## 复跑

从 platform 目录按顺序执行。需要已有 Maven 本地缓存、Chrome 与 Nginx 可执行文件。代理使用各自临时前缀和回环端口。证据目录参数相对 workbench-ui。

```powershell
mvn.cmd -o -B -ntp -pl workbench-service -am verify "-Dscenario.archives=true"
Set-Location workbench-ui
npm.cmd ci --offline --no-audit --no-fund
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- alarm.spec.mjs scenario-ports.spec.mjs graph-ports.spec.mjs graph-pressure.spec.mjs graph-temperature.spec.mjs rule-trial.spec.mjs scenarios.spec.mjs --output=test-results/fe22-browser
Set-Location ..
$env:ALARM_PROXY_EVIDENCE='docs/alarm-verification/scenario'
mvn.cmd -o -B -ntp -pl workbench-service -am test "-Dscenario.archives=true" "-Dtest=ScenarioPortsBrowserFixture" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dscenario.nginx=D:/work/nginx-1.31.10/nginx.exe"
mvn.cmd -o -B -ntp -pl worker-service,package-service -am test "-Dtest=ManagedTimeHostTest,ManagedPackageServiceTest" "-Dsurefire.failIfNoSpecifiedTests=false"
python -B -X utf8 operator-examples/event-count/src/test/probes/run.py --alarm
python -B -X utf8 operator-examples/event-count/src/test/probes/run.py
```

- 本轮沿用同锁文件依赖。类型检查与生产构建通过，Vite 提示主块 587.96 kB 超过 500 kB。Node 279 项全部通过。Chrome 固定响应 47 项全部通过，包括只读无 POST、旧链接不装载、定位返回、断线、撤销、可信时间拒绝、旧规则和模板。未运行全部浏览器套件。
- 定向 Maven verify 汇总 545 项通过，包含工作台 197 项。真实代理夹具六场景均通过，另跑受管时间及包服务测试 17 项通过。以上均无跳过。
- 首次代理运行告警用例在第二次修改后未提示换版，发现插槽复用旧基准。改为依赖当前图重新读取并按节点、修订、解析回执重建，保留原断言。复跑通过。首次截图被滚动侧栏裁切，调整截图视口并追加错版映射拒绝复测，六例再次通过。共享 packed-refs.lock 曾提示已存在，未操作锁，核对提交和父引用。

## 归档计算与尚未覆盖的条件

[两次本地探针原始输出](archives.txt) 来自上述两个 Python 入口调用的 Java 探针。四个归档摘要与浏览器 R2 一致。探针采用各包示例配置和独立冻结计划，告警交接采用相对时间窗，未把浏览器草稿送入运行宿主。

- 四包链经原件准入，直接将告警接入计数返回 INPUT_EVENT_INCOMPATIBLE，错来源返回 NODE_REJECTED /sourceNodeId。实际 TRIGGERED 生效 110、RECOVERED 生效 200，同一实例、两个事件。重开和两份重放后输入 4、重复 2、唯一 2，触发和恢复各 1。机组保留 objectId=null，对象数为空且 MISSING_OBJECT。来源、依据和时间篡改均被拒绝。
- 泵级独立样本的 local 和 external 两个入口均核对重开、重放、迟到和回收。首小时 6 份、5 个唯一事件、触发 3 次、恢复 2 次、2 台，次小时触发 1 次、恢复 3 次、1 台。两小时直接去重后触发 4 次、恢复 5 次、2 台。对象超限两次均保留 E4 待处理，不产生终值。
- C103 仍需接真实身份与撤权、在线宿主、安装目录与授权快照、持有和持久化，并复测同一修订的准入、恢复、真实目标交付与主线。未接真实 MySQL、Nacos、外部消息系统或长期在线 Worker。未使用 PARTIAL 签发运行或试算许可，未做独占压测。议题保留给协调端继续联调。
