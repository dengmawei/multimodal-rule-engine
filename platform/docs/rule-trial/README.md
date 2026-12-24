# F2 同草稿编辑与隔离试算核对记录 · #64

后续[真实修订、代理与双版本试算联验](joint/README.md)补充了本页固定样本的验证范围。

2026-12-23，工作区 m2-fe07-ui-trials。起始分支与远端 main 同为 `22392b0`，开发期间合入 FE04 后，在没有重叠文件的 `da1e181400fcbde38a43867f8f4430781d85d2db` 上复测代码 `45d47df7bb8e1bd270d1bfe7c32dadf40f461932`。本记录覆盖前端独立交付和已有 Java 契约单测，F2 两种部署的真实联合验收待办。

## 复现

Windows，Node 24.14.1，npm 11.11.0，Chrome 159.0.8154.113，Playwright 1.65.1，Java 17，Maven 3.9.10。以下从仓库根目录在 PowerShell 执行。新用例使用本地 Vite 独立动态端口、独立浏览器上下文和 `trial-only-` 前缀的示例图。请求由 Playwright 匹配当前站点后拦截，无外部业务库、桶或生产数据。

```powershell
Set-Location platform/workbench-ui
npm.cmd ci --offline --no-audit --no-fund
npm.cmd test
npm.cmd run build
$env:RULE_TRIAL_EVIDENCE='../docs/rule-trial'
npm.cmd run test:browser -- rule-trial debug-workspace graph-pressure graph-temperature scenarios
Set-Location ..
mvn.cmd -o -pl workbench-service -am '-Dtest=PointTrialsTest,DebugReportsTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

| 本地复测 | 结果 |
| --- | --- |
| 前端单测 | 151 项全部通过，无跳过。含 [5 项试算模型用例](../../workbench-ui/tests/unit/trial-report.test.mjs) |
| 类型检查与生产构建 | 通过。Vite 主包 504.08 kB，gzip 170.61 kB，保留超过 500 kB 的体积提示 |
| Chrome 固定接口 | 27 项全部通过，包括 [3 项新增用例](../../workbench-ui/tests/browser/rule-trial.spec.mjs)、画布、隔离调试和模板回归 |
| Java 离线专项 | workbench-service 的 PointTrialsTest 4 项、DebugReportsTest 3 项全部通过，无跳过。覆盖按节点截止、过期、状态隔离、样本权限和断言完整性。依赖模块无指定测试类。未执行全量 Maven verify |

GitHub HTTPS 校验期间曾出现连接重置和 443 暂不可达，重试后通过 ls-remote 核实 main 基线。网络失败未计入业务用例。

## 固定样本与异常路径

| 步骤 | 核对结论及截图 |
| --- | --- |
| 打开「机组实时均温（固定样本）」修订 7，展开业务配置 | [已保存修订](form-saved.png) 显示两台泵、15 秒有效期、触发、端口与目标。表单可定位画布节点，通用配置沿用包编辑器。 |
| 整图隔离试算 | [逐条报告](temperature-report.png) 先等待补齐，再拟输出 25、30、35 ℃。将第三项预期改成 31，旧报告立即消失，重跑显示预期不符。选均值节点仅展示截止范围，不能代替整图。换成未绑定目标时拒绝报告。 |
| 表单改为 12 秒，再从画布改为 9 秒 | [修改后的表单](form-changed.png) 服务修订仍为 7，本地序号为 2。重新预览可见 9 秒，连线不变，旧报告失效，撤销回 12 秒也不沿用。整条用例只出现 5 次 point-trial 和计划预览，未发出保存、建点、发布、启动或对外交付请求。 |
| 查回固定会话，服务标记 PASSED 且截断 | [截断降级](debug-truncated.png) 显示证据不足。重新读取完整回执才向当前整图交接摘要。没有自动读取原始输入。 |
| 390 × 844 输入不完整预期 | 少于报文条数时本地拒绝，留空仅观察，改样本后清除原结论。表单和对话框宽度未溢出，明细表内部允许水平滚动。 |
| 压差 P101 设计样例 (0,10] | 单测用人工固定的每次、变化、周期 5/4/2 次数，仅核对回执和覆盖。零预期且证据完整可核对，证据不全时零次不能推定无输出，已超出预期下界可判不符。无 C69 引擎实测。 |

## 接口与合并边界

沿用基线的 [GraphApi](../../workbench-ui/src/api/graph-api.js)、[DebugApi](../../workbench-ui/src/api/debug-api.js)，HTTP 结构无变更。跨页只在内存中保留本次修订的报告摘要。

- [form-model.js](../../workbench-ui/src/graph/form-model.js) 固定 `base={space,graphId,revision,localRevision}` 和 `field-change={base,nodeId,packageDigest,catalogGeneration,configJson,parameter,value}`。当前快捷字段是成员有效期，基准、节点、原包、代次或原配置变化就拒绝。GraphWorkspace 共用 FE05 的 GraphEditor、原应用配置事件、撤销和预览。共享文件合并时保留 RuleForm 入口、调试计划指纹核对和 WorkspacePages 的 editor 传递。没有修改 FE09 输出面板。
- 计划取当前 `plan-preview` 的规范节点、阶段与连线，首因沿用画布诊断。均温 `point-trial` 使用保存修订、计划指纹、截止节点和逐行报文。核对原输入位置、成员最近值、时效、快照和目标修订。指定节点、无预期、证据不全和整图不符分开展示。
- `debug-sessions/{id}/report` 沿用原会话身份校验。核对执行、业务、采集、截断、限制、明细、计数及持久化证据。当前页新建会话还核对提交的断言次序和范围。历史查回只能核对服务列出的断言。旧协议部分计数允许为空，此时保守显示证据不足。原输入仍由独立授权接口读取。
- [另存条件](../../workbench-ui/src/graph/trial-report.js) 只核对同修订校验、整图样本和计划节点覆盖。FE06 的「另存为独立规则」仍是创建规则实例。模板创作尚缺角色和开放参数映射、脱敏、重建校验及授权写入接口，页面列出保留和移除项，创建模板草稿按钮禁用。

## 待联验

C46 需提供同草稿角色、范围、参数来源及影响明细，验证百泵 198 绑定和分母 60/40。C66 需核对通用多节点多目标的实际编译、稳定字段身份和阶段覆盖。C69 需复核授权取样、未绑定点模拟、执行至指定节点、逐对象时间范围、短时双版本、真实 5/4/2 及正常和失败试算前后的正式状态、写权与外发计数。现有浏览器拦截只能证明客户端请求范围。正式写入隔离、真实模板另存、两种部署和代理均未签收。
