# 算子目录、端口和分支时间 · #147

2026-12-27，独立准备验证。仓库 `dengmawei/multimodal-rule-engine`，分支 `dengmawei/m3-fe19-graph-ports`。启动时工作区干净，HEAD、origin/main 与远端 main 均为 `23372c691475908e012140a6644aca483d7f4f7e`，远端同名分支不存在。仅交付工作台代码、用例与脱敏证据。#147 仍待第 5 批联调，尚无集成提交、候选部署版本或主线回归结果。

## 依赖与数据

- FE17 #139 已关闭，合入 #189。使用 `6d5f2ee686eede3f083c108f3309a9770185142d` 所在版本的 RuleViews、原 GraphWorkspace、空间权限和按修订定位。业务配置显式切换控制 RuleForm 的展开状态，模板原有入口保留。画布、表单和新面板共用 GraphEditor 的本地序号、保存基准、撤销及预览。
- C74 #136 已关闭，合入 #187（`bd615e588decdce776e8d1981d8c94adc9c8ed19`）。[运行向量 v2](../../../../contract-json/src/test/resources/runtime/v2/unit-temperature-late-reading.json) 来自 `9e3e5bead381f782f3693360fcdb278b6b2bd5fd`。沿用 SAMPLE、FIRST_RECEIPT 和 TIMELY、STRICT。可信能力为 VERIFIED_MARKER 或 BOUNDED_DISORDER。NONE、能力缺失与已具备能力但尚未到窗尾要分开。运行时钟负责截止和等待上限，不能替代进度。
- [工作台 2.0.0](../../../../contract-json/src/test/resources/workbench/README.md) 提供 v2/window.json 的图、测点、端口与字段，以及 v1/draft.json、v1/save.json 的兼容原文。[固定响应](../../fixtures/graph-ports.mjs) 显式构造图分析扩展，取 U01 两泵，窗口 10000 ms、有效期 15000 ms。运行向量只供核对时间语义，未用它授予工作台访问权。固定数据不进入生产包。
- Windows 11 专业版，Node 24.14.1，npm 11.11.0，Vue 3.5.46，vue-tsc 3.3.14，Vite 8.3.8，Playwright 1.65.1，Chrome 159.0.8154.113。package-lock.json 的 SHA-256 为 `2AEC655A4482FF2CD2421D462121B4B70A1F951ECC37FD90352350413EC68807`。沿用仓库 playwright.config.mjs，Chrome 无头、单 worker、0 重试。未改运行配置、数据库或外部服务。

## 复跑

在 `platform/workbench-ui` 使用 PowerShell。截图变量指向本机独立证据目录，避免覆盖已归档材料。

~~~powershell
npm.cmd ci --no-audit --no-fund
npm.cmd run build
npm.cmd test
$env:GRAPH_PORTS_EVIDENCE='test-results/graph-ports-evidence'
npm.cmd run test:browser -- graph-ports.spec.mjs --output=test-results/ports
npm.cmd run test:browser -- graph-pressure.spec.mjs graph-temperature.spec.mjs rule-trial.spec.mjs scenarios.spec.mjs window-evidence.spec.mjs workspace.spec.mjs
npm.cmd run test:browser
~~~

## 实测对照

代码和测试提交 `2d148eb94d04485229c24112f668a568ad654796`。证据提交由 `git log -1 --format=%H -- tests/review/graph-ports` 回读。交付前查询远端 main 一次连接重置，重读为 `888911ac3c5c64b27b13b48f67d3eb2b4fb34644`。GitHub compare 显示较开工基线前进 16 个提交，未改 workbench-ui。未合并或修改主线。

| 预期 | 实测 | 证据 |
| --- | --- | --- |
| 构建与类型检查通过 | 成功，主脚本 553.36 kB，保留 Vite 超过 500 kB 的提示 | npm.cmd run build |
| 单测覆盖新旧协议及错误路径 | 233/233 通过，含新增 8 项。旧标题编辑的五字段请求逐项等于 v1/save.json，保留未知高精度小数。重复角色、未知进度、错代次、缺边、上限越界均拒绝 | [单测](../../unit/graph-ports.test.mjs) |
| 业务配置与画布同修订，切换取时需重核能力 | 即时切延迟 1500 ms 后改完整 3000 ms，本地 0→2，图修订仍为 8。首次接收无证明时完整选项禁用。只提交一次保存，回读修订 9 的三条原边、窗口长度、有效期及时间配置，重开原节点仍为 3000 ms，旧修订 8 链接拒绝安装 | [回读截图](strict.png) |
| 取消测点立刻作废旧解析，保持原引用和连线便于修复 | 刻意挂起预览时窗口与输出均显示待重检，三条边仍在。响应后 D2 的禁用锚点与虚线可见，D1 保留 ℃。原完整策略未降级，应用禁用，定位聚焦 D2 输入。撤销后恢复完整能力 | [修复截图](repair.png) |
| 只读不能编辑，缺一路证明不能选完整 | 390×844 下只读无 POST，来源和下游均能返回定位，无整页横向溢出。编排用户保留即时选择，严格选项禁用，手写 STRICT 被拒并恢复原文，未发请求 | [浏览器用例](../../browser/graph-ports.spec.mjs) |
| 代理脚本自检应能区分身份、基准和能力 | 固定响应中只读三次 GET，编辑者在两次图读取之间额外发一次预览。错修订和错误能力预期触发断言。未访问真实代理 | [脚本](../../acceptance/graph-ports-readback.mjs) |

**保留失败与复测范围**

- 开发过程中启动既有全量 Chrome 190 项，186 通过，4 失败。graph-temperature 第 138 行缺绑定位错误聚焦端口，已恢复旧节点焦点。rule-trial 第 252、302、317 行的批量操作等待“业务配置”按钮超时。原因是对模板默认视图自动展开了旧表单，已改为显式切换业务视图才展开。既有断言、超时和重试均未调整。
- 新增用例早期一次 2/3，P102 标签同时匹配端口和勾选项，已按复选框角色定位。一次通过 npm 转发带竖线的筛选表达式被 Windows 命令行截断，未执行用例，随后直接使用 Playwright CLI 复跑。
- 修复后的选定 Chrome 回归 63/63 通过（5.3 分钟），包含上述四项、旧算子随包页、误接与撤销、模板、授权、跨页返回、FE17 窗口证据和新表单。筛选命令为上文第二条浏览器命令追加 `graph-ports.spec.mjs`。最后调整缺失测点锚点后单独复跑新增 4/4 通过（32.7 秒），截图来自此轮。未在最终提交上一次性执行 194 项，不合并统计成全量通过。

## 接线范围

当前 HTTP 请求仍使用图接口的五个原字段。下述为**待 C87 和 C101 对齐的可选分析投影**，仅固定响应提供，不是已注册的服务承诺。真实服务未声明时不自动开启新控件，也不发送新顶层字段。没有从观测结果、目录版本、编辑器状态或插件推测进度。

| 位置 | 用途 |
| --- | --- |
| analysis.nodes[].pointOptions | 对 asset.input 提供 snapshot 与已授权 roles，每项为 id、label、unit。明确应用后按原包写入 snapshot 及 roles 的 id、unit。原边按身份保留，缺失端口显示禁用锚点。 |
| analysis.nodes[].ports[] | 可选 displayName 用于显示。现有 fields、guidance.requirements、checks 用于字段、单位和兼容判断。引用保留原节点、包、代次、方向、端口和字段声明。 |
| analysis.nodes[].branchTime | maxWaitMillis 与 timeSources。每种 timeSource 下的 inputs 按 edgeId 给出 progressSource，服务需按实际依赖、冻结来源和授权核对。缺边、重复声明、错代次及错误上游均不能补足完整性。 |
| 节点 configJson.branchTime | timeSource、policy、waitMillis。毫秒为十进制字符串。及时策略 0 表示到点，正数表示有限延迟。完整策略须有正数等待上限，超时仍未确认，不推算进度或成员覆盖。 |
| GraphWorkspace 插槽 | window、alarm、energy 共用业务和画布入口，outputs 用结果视图。传递 node、base、proof、sources、time、writable、apply、locate。专项组件在本地暂存，通过 apply 提交当前节点配置差量，过期提交拒绝。trial 接收 base、analysis、saved、selected、locate。现有输出和试算入口继续可用。 |

## 真实接口与代理复验

#153 与 #172 在开工时均开放，未见对应交付分支。未提供同候选服务、代理地址、授权空间、测试用户与真实测点快照。本机无已运行的 Nginx，仓库示例路径未发现可直接复用的 nginx.exe。没有发起真实保存、发布或启动。真实代理、鉴权和持久化、计划准入、五个专项实现及其联合验收均未验证。

1. 由集成方提供同候选 C87/C101，确认签收版本、授权测点角色和时间投影，按正式契约调整适配与固定响应。记录 UI、服务、Nacos 配置版本、包摘要和快照。真实权限先用编排者和只读用户分别登录，按同空间图、修订和节点返回，另测撤权与过期修订。
2. 在隔离图依次改选测点和单位、断开并接回输入，核对计划诊断与端口定位，再比较即时、有限延迟和完整策略。逐次保存、按原请求查证并重新打开，核实配置及边。取消任一路可信证明后须拒绝改选完整，保留旧配置和修复入口。以既有算子重复一轮。
3. [回读程序](../../acceptance/graph-ports-readback.mjs) 使用原 WorkbenchApi 与 GraphApi。将仓库外受控 JSON 通过标准输入交给 `node tests/acceptance/graph-ports-readback.mjs`，字段为 origin、base、bearer、expected。expected 含 space、graphId、revision、nodeId、actorId、graphWrite、branchTime、strictAvailable、inputs，inputs 为独立预期的 from、to、progress 列表。只读账户执行权限和两次 GET，编排者中间增加一次 plan-preview。程序核对账号、保存内容、来源能力与修订不漂移，不执行保存。实际服务契约变化须同步用例。错误退出、连接失败、缺材料均不能签收。
4. 保持 #147 开放。与 FE21～FE25、C104 在同一候选补齐，集成、回读 main 与关闭由协调端进行。
