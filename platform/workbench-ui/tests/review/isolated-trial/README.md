# 计划解释与隔离试算 · #167

2026-12-27 第 4 批独立准备。已验证 Vue 面板、脚本、隔离命令与固定响应。第 5 批正式接线、真实代理和隔离核对仍待联调。尚无集成或 main 提交。

| 核对项 | 本次使用的版本与证据 |
|---|---|
| 候选 | 仓库 dengmawei/multimodal-rule-engine，工作区 m3-fe25-trial-explanation，分支 `dengmawei/m3-fe25-trial-explanation`。启动时干净，HEAD 等于 origin main `04a4e203aac0efa2c2653b6aafc88e77526b0617`，无同名远端分支。代码与测试 `fb8d9cb7301c10c281041019025341f8d48f77f7`。在仓库根执行 `git log -1 --format=%H -- platform/workbench-ui/tests/review/isolated-trial` 可查证据提交。 |
| FE17 #139 | main 合入 `23372c6`，证据 `6d5f2ee` [三页实机评审](../window/README.md)。复用 RuleViews、CommandConfirmation、createCommand、秒数格式和 v2 解包，未改公共画布和旧同步试算。 |
| C87 #153 | main 合入 `13ab954`，证据 `f59b15d` [准入联验](../../../../package-service/src/test/scenarios/plan-admission/Verification.md)。单测直接消费 [计划原件](../../../../execution-plan/src/test/resources/operator-admission/v1/preview.json) 的精确摘要、资源和能力。该计量计划与温度演练分开。 |
| 固定响应 | [工作台 v2](../../../../contract-json/src/test/resources/workbench/README.md) 2.0.0 `9d3b5a9`。读取 preview、plan、trial、report、trial-unknown、trial-lookup 和四个窗口帧。使用 [输入](../../../../build-support/local-integration/pump-samples/v2/) `21902e8` 及 [独立 CSV](../../../../docs/pump-samples/v2/) `72953a4`。窗口只核对 U01 held 业务输出，剔除 send 和 lookup。告警使用独立固定投影，计划、实际行、报告号和摘要为测试替身。 |
| 环境 | Windows 10.0.26300，Node 24.14.1，npm 11.11.0，Vue 3.5.46，Vite 8.3.8，Playwright 1.65.1，Chrome 159.0.8154.113 无头模式，单进程零重试。package-lock.json SHA-256 为 `20e90d8d74aef3df363e4eb7bc7f76f4bc45ae93021801be13504a387309aa6a`，Vite 和 Playwright 配置沿用基线。无 Nacos、部署或数据库改动。 |

## 固定响应结果

[窗口截图](window.png) · [窗口两次请求与页面结果](window.json) · [告警窄屏截图](alarm-mobile.png) · [告警两次请求与页面结果](alarm-mobile.json)

| 操作与预期 | 实际观察 |
|---|---|
| demo / temperature 修订 8。0 秒两泵 10、40 ℃，9 秒首泵 30 ℃，推进至 10 秒。第 12 秒接管第 5 秒的 20 ℃，第 13 秒单独推进 source-1 至 10 秒。 | Chrome 逐步录入，10 秒及时定稿 26 ℃，完整分支 10、12 秒等待，13 秒定稿 28 ℃。回看第 5 步仍为 12 秒、无可信进度，当前值为第 9 秒的 30 ℃。两次提交同修订、同脚本、不同请求号。 |
| demo / alarm 修订 8。第 40、150 秒缺测取消两次计时，额外在第 105 秒插入重启。 | 固定样本复跑两次，50 秒重新计时、110 秒 E1 触发，170 秒重新计时、200 秒 E2 恢复。独立 CSV 八行对齐。仅证明重启动作在脚本内的位置与展示，未执行 Worker 恢复。 |
| 点击 D1 返回窗口端口，切回后保持位置和报告。改脚本或计算参数使旧证据失效。 | 记录 window / D1 并恢复第 5 步。撤回进度后旧表移除，脚本不匹配不提交。修改本地序号后原报告失效。布局、选择和观察不改候选时不失效。1366×768 浅色与 390×844 深色无整页横向溢出。 |
| 失败、等待、零、无记录与结果未知分别判断。 | 202 后禁改、禁重发，仅原号空正文 GET。实际 0 ℃ 与预期 26 ℃ 明示差异。服务 passed=false 即使逐行一致仍显示失败。单测拒绝重复行，对缺行、多行、错包、错修订、错样本、串输出和查无记录分别核对。 |
| 无授权、未保存、错修订、错指纹、403、退出或换空间不得复用。 | 入口无权或候选不合格时无试算请求。403 清除表格、脚本与确认框，已退出会话不接收旧响应。回退时钟或单来源进度、未知来源、正式动作及夹带目标均拒绝。 |
| 试算禁止向正式目标写入。 | 两份脱敏 JSON 记录 Chrome 拦截的 POST，仅 v2 TRIAL / ISOLATED，无正式目标、发布、启动或发送。只验证本面板的请求范围。不能据此判定后端已隔离。 |

## 复跑

从仓库根目录启动。自动用例在回环地址加载 [测试宿主](../../fixtures/TrialHost.vue)，只在 Playwright 页面内供给 [固定投影](../../fixtures/trial-sources.mjs) 并拦截 API。请求号每次重新生成。独立入口未挂入生产包。

~~~powershell
Set-Location platform/workbench-ui
npm.cmd ci --no-audit --no-fund
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- --grep-invert 'isolated-trial.spec.mjs'
$env:TRIAL_EVIDENCE='tests/review/isolated-trial'
npm.cmd run test:browser -- isolated-trial.spec.mjs --output=test-results/trial
~~~

- 构建及 vue-tsc 通过，主包 536.96 kB，保留默认 500 kB 提示。产物检索未发现测试脚本 ID。单测 254/254，其中试算专项 8/8。专项 Chrome 最终 9/9。
- 首次类型检查发现 v-for 索引联合类型，已显式转数字。首轮专项 Chrome 0/4，测试拦截范围误含前端 API 模块，收窄到同源 /api/。第二轮 3/4，零值选择器也匹配 10 ℃ 等输入，改用实际输出单元格全值断言。补充禁用和服务失败路径后复测。首份 JSON 的序号和时间连写，改成独立字段并重新采集。
- 既有 Chrome 199/199 通过，耗时 10.8 分钟，覆盖旧规则试算、插件画布、窗口观测、权限、跨空间与返回。该组在新增用例写入前按原配置启动，复跑命令用文件名排除新增专项。两组均需运行。

## 同一候选接线与复测

1. FE19 #147 未合入。只读核对其准备提交 `c618aa983cfda02bbf0d09577f14311e8defe6cb` 的 GraphWorkspace trial 插槽。由公共画布在同一图、同一身份的宿主中持有 createTrialSession，离开身份时中止 signal，撤权时清除宿主数据。传入 `session.update({base,analysis,saved,authorized,preview,plan,sources})`，在编辑、读回、失权及返回时同步重验。将 IsolatedTrial 的 locate 事件传给原节点定位函数。切页签保留会话，换图或换空间重新创建。图读写权与试算授权独立。
2. C101 #172 需提供本次预览的 draft、plan 和授权可信来源。用当前 base 的 space、graphId、revision、localRevision 对齐 v2 的图身份和 editSequence，核实 analysis.plan.planFingerprint。真实变更复用按服务端差异决定，纯布局说明与目标复核须单独复测，本组件不判定发布资格。
3. C98 #169 在基线未注册 isolated-trials 或 trial-requests。只有启用 v2 时注入 trialTransport(client) 的 submit、lookup。另需按实际服务适配 resolve(plan, steps, signal) 和 outputs(report, signal)。前者回读相同计划、完整顺序、sampleVersion、clockScriptId、expectationId、expected，后者按原 reportId 和 actualOutputId 回读 rows。两者为前端适配约定，未自拟 HTTP 路径，禁止回退固定数据或旧同步接口。当前输入限数值与缺测，相对时间按毫秒；多字段及超限拒绝需在真实协议下复测。
4. 同一候选经授权代理执行上表两组输入、重启、乱序、迟到、超限、旧修订、断网查证、返回和撤权，逐项记录实际报告与请求身份。运行前后对照正式状态、输入提交位置、虚拟点值、外部效果及生产回执，核查隔离命名空间与输出。当前无真实接口、代理或持久化证据，未执行主线写入。由协调端在 #167 补集成和主线 SHA、环境配置版本及复测结果，再交 C104。
