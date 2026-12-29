# 场景建图与参数模板换组功能回归

2026-12-29，#178 独立前端子任务。开始时 `HEAD`、`origin/main` 与远端 main 均为 `7d4535ee67ec6365f5b6e6f0b8ef880f1322f9ef`，工作区干净。代码和测试提交为 `e57b7b8fb91e0aeed2831922a6b65bec106b5c8d`，分支为 `dengmawei/m3-c106-business-review`。

## 复现和修复结果

在规则编排中创建空白规则，点击“选择场景”，选业务场景、机组与输入，再点击“生成并预检”。原规则 R7 和新规则 R0 分别表示测试中两张独立的图。

| 操作 | 修复前的失败记录 | 修复后的受控观察 |
| --- | --- | --- |
| 计量、告警建图返回工作台来源 | 初次定向单测 15 项中 3 项失败。两种建图均在 `checkGenerated` 报 `RESPONSE_INVALID`，计量面板也无法取得范围。窗口对照通过 | 计量保留 source → delta 和班报、日报各自的审计终端，告警保留 source → condition 及映射、计数和 count 终端。来源禁止改包和移除。缺边、错端口、终端缺失或重复、非来源错包均拒绝 |
| 计量点码改为 missing | 首轮页面 4 项中 3 项失败。缺绑时没有显示字段路径，另两项是换组残留和告警不进入预检。窗口对照通过 | 即使返回候选图，仍停在表单并显示缺绑提示与 `/members/P1/points/reading`。无错误图保存。改回 reading 后预检通过 |
| 在已保存规则中打开“换组或重建”，把 U01 改为 U02 | reading 点码仍为 reading | 六种表单均清空点码，表计另清范围与版本，压差和实时均温另清授权快照。不提交时画布仍为 U01。此入口会替换当前画布，需要保留原图时使用下行入口 |
| 在另一张空图选择计量及“参数模板”中的原规则 R7 | 补测的两条页面路径均因没有参数模板选项而失败 | 只引用原图 ID 与 R7，目标图期望修订为 R0。拒读或回读 R8 均不可生成。原组 U02 不可直接套用，换成 U01 后必须重填点码和范围。页面保留受控回包的非默认班次等待 120000 毫秒。新图保存至 R1，目标为空，未向原图发写请求 |
| 回包选择与节点配置不一致 | 增补单测首次报 `Missing expected rejection` | 拒绝旧计量范围、日历版本、采样组快照、结果面板或非空目标引用 |
| 同窗均温保存后进入隔离试算 | 基线窗口对照可达核验入口 | 页面按新图 R1 请求计划，收到受控 409 `TRIAL_MATERIAL_MISSING`，展示原因且没有提交试算。独立试算组件另测报告、反例、旧修订、撤权、结果未知 |

## 复跑

Windows，Node 24.14.1，npm 11.11.0，Chrome 159.0.8154.113，Playwright 1.65.1。锁文件 Git 对象为 `a5da520d00e3ee8d5e021271904f5ea4c9d24ed8`。在 `platform/workbench-ui` 下执行以下命令。

```powershell
npm.cmd ci --no-audit --no-fund
npm.cmd run build
node --test tests/unit/scenario-ports.test.mjs tests/unit/alarm-scenario.test.mjs tests/unit/energy-config.test.mjs tests/unit/window-scenario.test.mjs tests/unit/graph-editor.test.mjs tests/unit/scenario-targets.test.mjs tests/unit/scenario.test.mjs tests/unit/saved-trial.test.mjs tests/unit/isolated-trial.test.mjs tests/unit/window-script.test.mjs
node node_modules/@playwright/test/cli.js test scenario-authoring.spec.mjs scenario-ports.spec.mjs scenarios.spec.mjs energy-node.spec.mjs alarm.spec.mjs isolated-trial.spec.mjs
```

构建与类型检查通过，Vite 有分块大于 500 kB 的提示。定向单测 66 项通过，受控 Chrome 42 项通过，沿用仓库的单 worker、无重试和原时限。

[页面用例](../../browser/scenario-authoring.spec.mjs)通过工作台界面操作。[响应夹具](../../fixtures/scenario-form.mjs)读取仓库内工作台服务的场景表单、预检样本与窗口来源样本，按 `ScenarioForms.build` 的结构模拟来源、边和终端。Playwright 拦截公开 HTTP 请求，Vite 仅供本地页面使用。样本中的绑定、目录、非默认参数和回执是受控输入。未验证真实包解析、服务端参数继承、持久化、真实授权或输出。未以手写业务请求、改库或内部调用替代操作。

## 后续联验边界

以下根据基线服务代码和接口约束列出复测路径，尚未对真实服务发送请求。令 G 为 `/api/workbench/spaces/{space}/graphs/{graph}`。

- 新图使用 `POST G/scenario-forms` 的原图修订引用，随后按新图 `POST G/plan-preview`。需实际核对第二组授权、机组与日历、重选结果目标、缺绑定位及两组状态隔离。前端仅验证表单和请求边界，未验证手工逐端口连线全流程。
- 预检的 `PRECHECKED` 对应 `PARTIAL` 且无执行计划。保存后从隔离试算核验 `GET G/revisions/{revision}/isolated-trial-plan`。基线 `TrialCatalog.current` 对普通场景 PARTIAL 无有效隔离计划时拒绝 `GRAPH_PLAN_NOT_VALID`，完整窗口另需专用指纹、受信来源及同修订材料。计量和告警的发布指纹不能用于该入口，完整告警计数链还会提示 `SCENARIO_TRIAL_CHAIN_UNSUPPORTED`。未取得五场景真实整图试算结果。
- 发布到正式模板目录仍走“另存为模板草稿”。`GET G/revisions/{revision}/scenario-template-review` 对应的 `ScenarioService.basis` 要求 VALID 和同修订通过的试算，缺少依据会拒绝 `TEMPLATE_TRIAL_REQUIRED`，且当前提取器为 `TemperatureTemplate`。场景 PARTIAL 不满足该门槛。新入口仅按已保存修订复用场景参数，未发布模板，也不授予运行资格。

压差、实时均温、同窗均温、持续告警与计数、班次与自然日计量的独立和混合模式共十格均待联验。功率积分作为电量的另一分支做页面回归。未启动正式服务、代理或 C104 联调及性能测试。C105 候选、业务人员操作与录像、发布启动、真实业务接收及对账、集成提交和签收均待后续核实。
