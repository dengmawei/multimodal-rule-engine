# 工作台公共交互验收

[前端议题 #31](https://github.com/dengmawei/multimodal-rule-engine/issues/31) · [验证版本 758a95a](https://github.com/dengmawei/multimodal-rule-engine/commit/758a95a80ee48f616beab7e3441fc5d70e4db559) · 2026-12-20 北京时间

**公共组件已在空间规则和算子目录复用。** 两个工作台页面通过 Chrome 和 HTTP 样本验证。采集点到业务资产的往返使用独立浏览器样本，接入页与资产页的真实往返、代理和负责人评审待联调。

## 验证环境

以下用例使用同一构建，基线为 `b8bcc0d`。Windows 本机，Node 24.14.1，npm 11.11.0，Playwright 1.65.1，Chrome 159.0.8154.112，单进程顺序执行，未重试。进入 `platform/workbench-ui` 复跑。

| 命令 | 实测 |
| --- | --- |
| `npm run build` | vue-tsc 和 Vite 8.3.8 通过，50 个模块，入口 `index-Cz1zSJ6y.js` |
| `npm test` | 69 通过，0 失败，0 跳过。含 [6 项公共交互断言](../../workbench-ui/tests/unit/shared-interaction.test.mjs) |
| `npm run test:browser` | 27 通过，0 失败。含 [11 项公共组件用例](../../workbench-ui/tests/browser/shared-interaction.spec.mjs) 和 [工作台调用方对照](../../workbench-ui/tests/browser/workbench.spec.mjs) |

浏览器由 Vite 加载同版 Vue 源码和工作台样式。工作台页面用模拟空间 `space`、身份 `editor`，组件样本由测试注入数据、权限与结论。无真实账户、服务写入或部署动作。完整日志和 23 张脱敏截图在本机主工作区 `platform/evidence/shared-interactions/758a95a/`，复跑截图输出在 `test-results/`。

## 用例与结论

| 用例与样本 | 验收预期 | 实测与证据 |
| --- | --- | --- |
| FE02-A · 同名规则、采集点，模拟 403、503、延迟读取 | 空目录、无匹配、无权和读取失败可区分，重试有效，旧查询不能覆盖新查询 | 四种提示分别断言。失败后重读成功，旧请求后到未覆盖新结果。空间代次切换后清空查询，原修订改变时不自动选中新版。见 [规则筛选](rules.png) |
| FE02-B · D1 和 D2 同名 `temp`，周期固定，系数可编辑 | 键盘选择来源，修订改变时保留值并拦截无效引用，精度不足保留原文 | End 选中 D2，修订 7 换为 8 后仍显示原来源和 `temp`，校验被阻止。输入 `9007199254740993` 未舍入。手动修正后通过，只读会话不可编辑。见 [失效与精度](invalid.png) |
| FE02-C · P103 缺绑导致两处下游阻断，观测由正常切未知 | 先显示根因，再展开影响并定位。未知、0 和空值有不同文案 | 下游先到仍以缺绑为首项，展开后能定位 G1。未知时不再展示正常，确认帧为 0，最近观测为未提供。图单测还覆盖多级阻断、歧义与环。见 [诊断](diagnostics.png) |
| FE02-D · `bind-1001`，明确拒绝、超时、迟到回执 | 取消不发请求，同一意图只提交一次，关闭不撤销，查证使用原标识 | 每档取消后 0 次，双击后 1 次 POST。关窗重开后 1 次 GET，均为原 ID。迟到拒绝未覆盖已确认结论。明确拒绝单独提示原因，查证失败或标识不符仍待核实。见 [查证](unknown-390.png) |
| FE02-E · 工作台两处调用，D1 → cp1de → P101 样本 | 两处按身份选择，领域决定动作。资产选择可取消返回，能核对修订差异 | [空间规则](rules.png) 筛出同名的 rule-B 后打开修订 7，[算子目录](catalog.png) 按安装 ID 打开预览，撤权后目录不显示旧行。独立样本由调用方禁用 P102，选择 P101 修订 7，核对 R1 两成员和 R2 新增 P103、缺绑数 0 → 1。真实 FE04-D 与 FE05-B 待联调 |

### 视口对照

每档均查询“驱动端”，选中 cp1de 修订 `9007199254740993`。取消选择及确认查证后返回，校验筛选文本、原行焦点、选中状态和列表滚动位置，无页面横向溢出。390×844 另验键盘、诊断定位与只读限制。

| 视口 | 选择前滚动位置（px） | 取消返回 | 确认返回 |
| --- | ---: | ---: | ---: |
| 1920×1080 | 677 | 677 | 677 |
| [1440×900](asset-1440.png) | 729 | 729 | 729 |
| 1366×768 | 798 | 798 | 798 |
| 1024×768 | 798 | 798 | 798 |
| [390×844](asset-390.png) | 1220 | 1220 | [1220](return-390.png) |

## 调用约定

- [ObjectList](../../workbench-ui/src/shared/ObjectList.vue) 接受本地 `items` 与 `phase`，或 `read(query, scope)`。对象的 `id` 和 `revision` 均为字符串。传入会话、空间和来源对应的稳定 `scope`，换代时更新范围或卸载页面。调用方持有分页、可选条件和返回位置。`select(item, position)` 返回原行和位置，重挂时传回 `restore`。路由、整页滚动和对象再授权由宿主处理。
- [OperatorForm](../../workbench-ui/src/components/OperatorForm.vue) 在当前编辑会话内记录用户选定的来源。配置仍按算子声明传递标量。再次打开只有路径的既有配置时不猜测上游身份。
- [DiagnosticList](../../workbench-ui/src/shared/DiagnosticList.vue) 以 `id` 和 `rootId` 关联，`locate(target)` 原样交回定位目标。图页面只沿明确的上游阻断边关联唯一诊断。[RevisionDiff](../../workbench-ui/src/shared/RevisionDiff.vue) 仅展示调用方给出的修订和差异。
- 页面为每个意图创建并持有一个 [createCommand](../../workbench-ui/src/shared/command.js) 实例，固定请求身份和业务输入。传入 `submit`、`verify`、会话取消信号及所需等待时限。[确认窗口](../../workbench-ui/src/shared/CommandConfirmation.vue) 由 `allowSubmit`、`allowVerify` 控制入口。原操作的明确结论由服务适配器核对后返回 `{ requestId, phase, message }`，只有 `CONFIRMED` 或 `REJECTED` 能结束等待。查证接口报错不能作为原写入拒绝。前端防重范围为当前意图，跨会话幂等和回执归属仍由服务保证。

## 联调边界

该版本沿用工作台当前主题变量、会话和定位回调。基线尚未合入 [FE01](https://github.com/dengmawei/multimodal-rule-engine/issues/30) 新框架、[FE04](https://github.com/dengmawei/multimodal-rule-engine/issues/33) 采集目录与 [FE05](https://github.com/dengmawei/multimodal-rule-engine/issues/34) 绑定页。待三者接入后，由项目负责人复核真实 D1 → cp1de → P101 的筛选、错误反馈、确认和原位返回，再推广交互。

本轮分别覆盖 [#13](https://github.com/dengmawei/multimodal-rule-engine/issues/13) 的采集点选择、[#14](https://github.com/dengmawei/multimodal-rule-engine/issues/14) 的绑定意图与差异呈现、[#16](https://github.com/dengmawei/multimodal-rule-engine/issues/16) 的字段引用、[#26](https://github.com/dengmawei/multimodal-rule-engine/issues/26) 的未知和诊断展示。登记、实际绑定、规划和运行证据各自待业务验收。
