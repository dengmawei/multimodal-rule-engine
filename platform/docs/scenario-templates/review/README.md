# 场景模板与独立草稿 · F2 接续验证

2026-12-23 北京时间，工作区 `m2-fe06`，议题 [#57](https://github.com/dengmawei/multimodal-rule-engine/issues/57)。[上一轮记录](../README.md)和截图保持原样。工作区原提交 `032e836` 已由 `274c9af` 合入。本轮从已核对的 `origin/main`（`c5131a65a83bdff7f8e0b684ff5ea8feddb9d396`）快进起步，代码与测试见 [42ecf69](https://github.com/dengmawei/multimodal-rule-engine/commit/42ecf696ed87f2ff4d5fa2dd3a0239afc35f1d71)。执行期间新增的主线提交 `22392b0` 未改变工作台前端。

**本轮只验前端和固定 HTTP 样本。** 实际运行了 Vue、同源客户端、Chrome 和构建产物。工作台服务在本轮基线没有场景模板控制器。目录、权限、图、试算结论、停用和写入回执均来自[回环样本](../../../workbench-ui/tests/acceptance/scenario-review.mjs)，按进程使用独占动态端口和内存数据 `plant-a / pump.temperature.* / draft-*`，未写共享服务。生产页面没有样本回退。

## 业务对照与异常

| 操作 | 结果 |
| --- | --- |
| [选历史 R1](revision.png)并[打开实例](draft.png) | 同名模板按 ID 区分。R1 读数有效期为 15 000 ms，R2 为 30 000 ms。未覆盖时套用仅传名称、请求 ID、模板 ID 和修订。副本另存只传已保存的图与修订引用，分别改名保存后两图独立。 |
| [覆盖有效期](override.png) | R1 填 60 001 越界，发送 0 次。切换 R2 清除旧值，选择 20 000 ms 后读回节点配置为 20000。向内存原图加入模拟授权、旧快照与运行字段后复制，副本只继承开放值，编辑状态为空。缺失、错参和多余授权字段的回执均被单测拒绝。 |
| [停用查证](disable-receipt.png)与[套用竞争](disabled.png) | 查阅 R1 时取消不写，确认只按当前 R2 提交一次。模拟响应丢失后按原请求查得停用，R1 仍可见，R2 也不能新建。套用时被停用返回 409，无新增图。构建产物中重登后能读到停用后编辑的原图修订 1、来源 R1。 |
| [创建结果未知](unknown.png) | 504 后切页再查，拒绝错版回执和错来源图。一次创建、两次查证。目录 404 给出服务提示，503 支持重试，403 撤掉声明。375 × 800 只读窗口无横向溢出。 |
| [另存为模板草稿](template-review.png) | 此处使用预置校验和试算结果。未通过校验时按钮禁用，审阅 404、覆盖不足时没有提交入口。整图通过后预览声明和移除项。一次写入模拟 504，关闭再打开仍可查，错误报告 ID 不解除待确认。正确回执显示草稿 R0，未发布，原图数量不变。编辑后旧报告不可用。 |

## 样本接口增量

路径相对 `/api/workbench/spaces/{space}`。以下是前端与固定样本的约定，待 C42 和 FE07 对齐。服务端仍须校验权限、幂等、修订与计划、样本可用性、载荷脱敏和重建条件。

| 入口 | 字段与失败语义 |
| --- | --- |
| GET `/scenario-templates` | 模板可选布尔 `canDisable`，缺省无停用操作。可调 INT64 参数可声明 `range {min,max,unit,nodeId}`，界限及默认值为精确十进制字符串。旧版只有文案时只读。 |
| POST `/scenario-drafts` 和原查证 | 显式覆盖时增加 `overrides: [{id,value}]`。同默认值也保留覆盖意图。仅接收本修订开放项，禁止和 `copyFrom` 同传。提交和查证回执须逐项匹配，遗漏不确认为成功。 |
| POST `/scenario-templates/{id}/disable` | 只传 `requestId,currentRevision`。GET `/scenario-disable-requests/{requestId}` 查原结果，核对空间、模板、当前修订、请求和 DISABLED。成功重读目录。 |
| GET `/graphs/{id}/revisions/{revision}/scenario-template-review` | [另存审阅](../../../workbench-ui/src/graph/template-authoring.js)要求当前校验 VALID，审阅与报告的空间、图、修订、计划指纹均一致。整图隔离执行成功、业务断言通过、完整覆盖、允许创建、已脱敏且可重建，才展示提交入口。现有均温试算逐条明细无法替代这些证据。 |
| POST `/scenario-template-drafts` | 只传名称、请求 ID、图 ID、图修订、计划指纹、审阅 ID 和报告 ID。GET `/scenario-template-draft-requests/{requestId}` 查证，要求身份一致并返回 DRAFT、模板 ID 和修订。提交超时或陌生回执不重发。未确认身份保留在当前页面会话，重载或退出不持久化。 |

## 复测

Windows、Node.js 24.14.1、Playwright 1.65.1、Chrome 159.0.8154.113。在 `platform/workbench-ui` 运行，已有依赖按锁文件离线补齐。初次忽略锁文件的离线安装因缺少索引失败，改按仓库锁文件安装后成功。依赖清单与锁文件无修改。

```powershell
npm.cmd install --offline --ignore-scripts --no-audit --no-fund
npm.cmd test
npm.cmd run build
npm.cmd run test:browser -- graph-temperature.spec.mjs graph-pressure.spec.mjs debug-workspace.spec.mjs workbench.spec.mjs
$env:SCENARIO_EVIDENCE='../docs/scenario-templates/review'
npm.cmd run test:browser -- scenarios.spec.mjs
node tests/acceptance/scenario-bundle.mjs
```

单测 145 项通过，含[场景单测](../../../workbench-ui/tests/unit/scenario.test.mjs) 8 项。类型检查与生产构建通过，Vite 提示主包压缩前 514.97 kB，超过 500 kB 建议值。Chrome [场景用例](../../../workbench-ui/tests/browser/scenarios.spec.mjs) 9 项、画布及调试等关联回归 32 项通过，另跑了构建产物回读。截图为 1440 × 900。未跑全量浏览器、Maven、真实 MySQL 或 Nginx 联验。

## 交接

- 第 4 批可独立合并目录、草稿和前端异常处理。归档时主线已到 `da1e181`，与本次变更无同名文件，合入后需复测选点和画布。C42 需核对真实请求与修订模型、权威授权、停用并发、两组独立草稿、去凭据、重启回读和审计。样本中的成功回执不证明这些能力。
- FE07 需提供同一修订的整图试算报告、断言、覆盖和隔离执行证据，并联验模板审阅、创建与查证。现有独立规则复制不代替模板创作。FE08 接续完整升级与三方差异。

## 合并回归

2026-12-23 在 Windows 上将 `d00adde` 合入 `3cf737b`，对[合并提交 5b25792](https://github.com/dengmawei/multimodal-rule-engine/commit/5b25792cc2ec498a8bfbf3121afd29c9ca6f56d3)执行下列检查。Node.js、Playwright 和 Chrome 版本同上。工作目录为 `platform/workbench-ui`。

| 命令 | 实测 |
| --- | --- |
| `npm.cmd test` | 150 项通过，失败、跳过、取消均为 0 |
| `npm.cmd run build` | 类型检查与生产构建通过。Vite 提示主包 500.68 kB，超过 500 kB 建议值 |
| `node tests/acceptance/scenario-bundle.mjs` | 直达 R1 后只创建一次。停用后仍可编辑原图，重新登录读回图修订 1、来源 R1，符合预期 |
| `npm.cmd run test:browser` | Chrome 全量 143 项通过，耗时 7.1 分钟。包括场景模板 9 项、业务资产 21 项、压差画布 2 项和均温画布 14 项 |

本轮复核了合并后的前端和回环样本。未运行全量 Maven、真实 C42、FE07 服务、MySQL 或 Nginx 联验。
