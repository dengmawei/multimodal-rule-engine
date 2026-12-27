# #147 公共场景表单与工作台联验

2026-12-27，`dengmawei/m3-fe19-graph-ports`。本轮从本地及 origin 同名分支的干净提交 `c618aa983cfda02bbf0d09577f14311e8defe6cb` 继续。[原始验证](README.md)保留 FE17、C74 和最初的 main 基线。

| 环节 | 版本与用途 |
| --- | --- |
| 首轮 C101 | `5f0067c22cca9d38f4ce822e625c2dacf515e358`，含 C87 `f59b15d08d60564bcc05c5eb1f68f37aded12b5a` 及 C98 `99672843d3920fe8ccb47d18b35fcb81b2dc9ea6`。使用隔离试算计划读取、原包规划和场景表单。合并 `033683ebe0ac425402fdeb48675f67b3676183f2` |
| 预检、保存、浏览器夹具 | `5750cfb1062cd0a54fa1459628eca40d27b75b08`。首轮带归档 verify 成功，工作台服务 193 项通过。单独重跑原场景 14 项及代理 6 项通过 |
| C101 受信来源 | 从干净的上述代码合入 `b7e585c0baaefcf58d1683393a55d24f7cd13ac0`，得到 `f79b97d62c345600fe01d1c0d135c91c0b14645a`。合并了 ScenarioPlanningTest 中同一保存夹具的冲突，保留来源缺席、无隐藏指纹、两包、无冻结计划与 409 断言。未改服务生产代码 |
| 交付代码 | `aa392fba344a6fffdb1c6f2010070c55a6cff38a`。证据提交为本报告所在提交。主线集成、部署候选及主线回归由协调端后续记录 |

## 样本、环境和结果

按[场景工作台协议](../../../../workbench-service/scenario-planning.md)及[六份原始样本](../../../../workbench-service/src/test/scenarios/scenario-planning/)核对。`tests/unit/scenario-ports.test.mjs` 直接读取每份 request、edit、scenario 和 analysisState。代理复跑用本机 ZIP 的真实摘要、当前可用代次及本轮受控机组快照。建图请求只带授权目录精确包和选点意图。快照摘要按实际授权目录提供，前端不生成权限、快照或来源回执。

Windows 11，Java 17.0.19，Maven 3.9.10，Node 24.14.1，npm 11.11.0，Vue 3.5.46，vue-tsc 3.3.14，Vite 8.3.8，Playwright 1.65.1，Chrome 159.0.8154.113，Nginx 1.31.10。package-lock.json SHA-256 为 `20E90D8D74AEF3DF363E4EB7BC7F76F4BC45AE93021801BE13504A387309AA6A`，服务 graph/scenario-forms.json 为 `27D28F5F57EF80DA5A16AA285792E8AB6A2DCC3A6E321B0C075E7AACB89B734D`。没有修改 Nacos、系统代理配置或共享服务。

- UI 构建通过，保留 Vite 大于 500 kB 的分块警告。Node 单测 265 项通过，含本轮 11 项。错序、错组、错误指纹、迟到响应、伪装计划和回读不符均拒绝。原文高精度数值串不经浮点转换。
- Chrome 固定响应 43 项通过，覆盖图读权限、完整策略候选被拒、上下游失效和撤销、旧图、定位返回、压差与温度、模板、试算。角色无图写权限时不发送预检。只有及时策略证明时，完整策略候选返回 TRUSTED_PROGRESS_REQUIRED，保留原序号和两个 TIMELY 配置。
- 新候选定向 Maven 39 项通过，失败、错误、跳过均为 0。ScenarioPlanningTest 18，ScenarioPortsBrowserFixture 6，HttpPackagePlanningClientTest 5，IsolatedTrialTest 2，ScenarioTrialMaterialIT 2，TrialReplayIT 6。旧试算回放只作兼容回归，未将旧来源用于新表单。
- Chrome 真实代理六例均通过，计入上述 39 项。独立回环 Nginx 提供构建后的 dist 并代理工作台请求，测试 HTTP 桥调用 Spring MockMvc 的真实 GraphWorkbenchController 与 IsolatedTrialController。实际执行表单、预检、规划客户端两阶段 HTTP、归档内算子规划器和保存前重检。每例在新临时目录独立运行。图目录、访问身份、包目录与描述符、资产及时间授权、安装回执、持久化协调器和存储为受控夹具。未连生产网关、真实身份服务、MySQL、Nacos 或正式包服务。

| 场景 | 预期和代理实测 |
| --- | --- |
| PRESSURE | 入口时效改为 12000 ms，出口保留 15000 ms。两角色分别回读一致 |
| REALTIME | 成员时效修改为 12000 ms，编辑序号 2，重检并回读一致 |
| WINDOW | 选中 equal 核对上游 window 输出字段。按当前绑定核准可信进度后同时切换两节点为 STRICT，回读 EVENT_TIME。来源缺席提示 SCENARIO_TRIAL_SOURCE_REQUIRED，定位 window.in 和 /nodes/source。仅两节点、无终端、无试算指纹 |
| ALARM | 完整保留条件、持续告警、映射和计数，SCENARIO_TRIAL_CHAIN_UNSUPPORTED 定位 mapping.in，未裁减成三节点 |
| METER | 两个报告节点使用同一包，继承日历。班次等待改为 12000 ms，自然日保持 0。按不同包引用核对保存 |
| POWER | 积分时效改为 12000 ms，重检并按提交内容回读 |

共同结果为 PRECHECKED、PARTIAL 且 plan 为空。界面显示执行材料缺项，不显示运行或调试本修订。保存从 R1 到 R2，按 R2 核对图、编辑状态、选点和编辑序号，再取本次预检。用 R1 再预览得到 409 GRAPH_REVISION_CONFLICT，按 R2 读取隔离计划得到 409 GRAPH_PLAN_NOT_VALID。[脱敏结果摘录](scenario-results.txt)与[代理脚本](../../acceptance/scenario-ports-proxy.mjs)可对照请求和断言。

## 公共插槽与接线

GraphWorkspace 的 window、alarm、energy、outputs 插槽共享 node、base、graph、scope、analysis、scenario、proof、sources、time、writable、apply、applyBatch、locate。base 含空间、图、修订和本地序号。scope 是保存意图，scenario 仅来自当前预检。调用方只读这些对象，用 `apply({参数名:值})` 修改选中节点，或用 `applyBatch({window:{policy:'STRICT'},equal:{policy:'STRICT'}})` 一次提交多节点配置差量。切换节点、草稿或分析后旧回调失效。完整策略必须先通过候选原文预检，正式应用后再次分析。trial 仅在场景有可用计划时开放，不向 PARTIAL 提供试算入口。专项面板实现及宿主挂接仍归各后续任务。

工作台附加来源时保留 source.out → window.in 和 equal.out 的 DISCARD_AUDITED 终端，来源由服务端管理。单测仅验证传输形状。此次未接 C103 的批准来源、真实授权与 Bundle，未证明新场景可试算或可运行。后续需按同一主体、图与保存修订重跑来源核准、分区、目录漂移、隔离报告和失权，再由协调端安排集成回归。

## 复跑与失败记录

在 platform 目录的 PowerShell 运行。准备实际算子 ZIP 后再启动浏览器夹具。将最后一行 Nginx 可执行文件路径替换为本机安装路径，夹具只使用临时前缀。

```powershell
mvn.cmd -o -B -ntp -pl workbench-service -am verify "-Dscenario.archives=true"
Set-Location workbench-ui
npm.cmd ci --offline --no-audit --no-fund
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- scenario-ports.spec.mjs graph-ports.spec.mjs graph-pressure.spec.mjs graph-temperature.spec.mjs rule-trial.spec.mjs scenarios.spec.mjs --output=test-results/ports-all
Set-Location ..
mvn.cmd -o -B -ntp -pl workbench-service -am test "-Dscenario.archives=true" "-Dtest=ScenarioPlanningTest,ScenarioPortsBrowserFixture,IsolatedTrialTest,TrialReplayIT,ScenarioTrialMaterialIT,HttpPackagePlanningClientTest" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dscenario.nginx=D:/work/nginx-1.31.10/nginx.exe"
```

- 首轮类型检查发现包列表缺少 Vue 类型，旧端口测试缺编辑字段。补足类型并使无场景的旧协议保持原行为。首轮代理失败包含选择器未找到、规范化后指纹不符及表计按节点数误算包数导致 503。修正定位、规范序列化和独立包列表比对后通过。
- 新增修改时效后，四个代理用例收到 200 但指纹核对失败，首次定向结果 35/39。服务端将 12000 规范为 1.2E+4。客户端保持数值串原文并按同规则处理数字词元，复跑 39/39。
- 固定拒选用例曾返回旧编辑序号，前端按协议拒绝为 RESPONSE_INVALID。修正夹具返回候选序号后再核对具体拒绝原因。上述失败均保留校验与断言。
