# F2 场景模板与独立草稿

[#68 模板修订详情与 G1、G2 独立草稿联验](groups/README.md)包含角色映射、两组业务图、停用后编辑及重启回读结果。

[2026-12-23 真实工作台服务、MySQL 和 Chrome 联验](real/README.md)单独记录接口、迁移、失败恢复和截图。以下保留此前固定样本验证记录。

[任务 #57](https://github.com/dengmawei/multimodal-rule-engine/issues/57) · 2026-12-22 北京时间 · [前端与样本 96dacc8](https://github.com/dengmawei/multimodal-rule-engine/commit/96dacc8bcc3bf428ef8507a94ce1e4f4fb85d7b8) · 基线 `056fe72`。

**第 4 批前端验证使用固定 HTTP 样本。** 入口在「规则编排」下的「场景模板」。真实 Vue、工作台会话、画布和请求校验参与验证。目录、授权、图和回执由本机回环服务提供，草稿只存于该进程内存。正式页面只请求当前空间的同源服务，不会自动载入样本。

## 手动复核

Windows、Node.js 24.14.1、Vue 3.5.46、Playwright 1.65.1、Chrome 159.0.8154.113。进入 `platform/workbench-ui` 执行以下命令。

```powershell
npm.cmd ci
node tests/acceptance/scenario-review.mjs
```

使用终端显示的地址和模拟凭据。不要输入真实凭据。打开历史 R1 后切换 R2，观察读数有效期，再切回 R1。命名并生成独立草稿，打开后修改名称、保存、另存，再从来源链接查阅原模板。选择同名的 `pump.temperature.legacy` 核对停用限制。Ctrl+C 结束回环服务并清空样本。

## 固定样本对照

| 路径 | 独立预期 | 实测与差异 |
| --- | --- | --- |
| [目录与修订](revision.png) | 两个同名模板按 ID 分开。均温 R1 有效期 15 000 ms，R2 为 30 000 ms。输入为驱动端温度和泵组，输出为等权均温 | 切回 R1 显示 15 000 ms，提交的是 R1。R2 仍为当前修订。超出 JS 安全整数的修订保持原十进制字符串 |
| [独立画布](draft.png) | 模板不授予额外权限。草稿可独立编辑，另存应生成不同 ID，不能覆盖原图 | 套用正文仅含请求 ID、名称、模板 ID 和修订。打开 `draft-1` 修订 0 后显示三个节点、两条边。改名保存到修订 1 后按此修订另存 `draft-2`，副本改名并保存，原名和模板默认值未变。未保存状态禁止另存和换稿 |
| [停用与恢复](disabled.png) | 已打开 R1 后停用，所有修订禁止新套用，历史仍可读 | 提交收到 409 `TEMPLATE_DISABLED`，目录重读后保留 R1，可切换 R2，新增图 0 个。重新启用后手动刷新可再次命名。同名停用模板仍不可套用 |
| [原请求查证](unknown.png) | 写入超时不能断定失败。错修订或错来源不能安装到画布 | 模拟已创建但响应 504。切页返回后，两次查证沿用同一 ID，一次 POST。第一次查证返回 R2 被拒。查得正确回执后图来源仍错误，留在目录。恢复正确来源后打开原图 |
| 读写授权与故障 | 只读不发写入，拒绝不报成功，未知状态不能展示为空目录 | 375 × 800 只读窗口无横向溢出。503 后重读成功，403 清除声明。写入 403 `GRAPH_WRITE_FORBIDDEN` 未产生图。模拟 404 提示检查服务版本与代理。其余截图为 1440 × 900 |

[单测](../../workbench-ui/tests/unit/scenario.test.mjs)覆盖地址、跨空间、重复身份、权限字段、另存来源和本地恢复。[Chrome 用例](../../workbench-ui/tests/browser/scenarios.spec.mjs)使用[内存服务](../../workbench-ui/tests/acceptance/scenario-review.mjs)。测试未向真实空间写入。

```powershell
npm.cmd run build
npm.cmd test
node tests/acceptance/scenario-bundle.mjs
$env:SCENARIO_EVIDENCE='../docs/scenario-templates'
npm.cmd run test:browser -- scenarios.spec.mjs
npm.cmd run test:browser
```

类型检查和生产构建通过。Node 单测 122 项通过，Chrome 全量回归 123 项通过，含场景模板 6 项。另在 1366 × 768 使用[打包文件复核脚本](../../workbench-ui/tests/acceptance/scenario-bundle.mjs)加载 dist 中的 HTML、JS 和 CSS。直达 R1 创建草稿后将样本模板停用，回到原图改名保存，再刷新并登录。预期停用只阻止新套用。实测仍能读回原规则修订 1 和来源 R1，生成请求与图数量均为 1。

## 接口修订与后续联调

基线的 [GraphWorkbenchController](../../workbench-service/src/main/java/io/gewu/platform/workbench/graph/api/GraphWorkbenchController.java) 已支持空图创建、读取与保存。空图创建只接收 `requestId` 和 `title`，没有模板身份、原子停用检查或记录模板来源的能力。本次未修改 Java 接口。以下为[前端适配器](../../workbench-ui/src/api/scenario-api.js)使用的第一版样本约定，路径相对 `/api/workbench/spaces/{space}`。C42 正式接口尚待核对。

| 接口 | 样本约定 |
| --- | --- |
| GET `/scenario-templates` | 返回 `spaceId` 和 `items`。按 `templateId`、`currentRevision` 及 `revisions[].revision` 定位，`state` 取 ACTIVE 或 DISABLED。各修订包含 inputs、parameters、outputs。当前样本整批读取，正式分页和额度待核对 |
| POST `/scenario-drafts` | 正文为 `requestId`、`title`、`templateId`、`templateRevision`。另存追加 `copyFrom`，只含原 graphId 和 revision。回执带 spaceId、请求及模板身份、copyFrom（普通套用为 null）、graphId、resultRevision |
| GET `/scenario-draft-requests/{requestId}` | 按原请求查相同结构的回执。查证失败、身份失配继续待确认。会话内跨页保留请求，刷新或退出后不从地址恢复写入意图 |
| GET `/graphs/{graphId}` | 沿用图读取，新增可选 `templateSource`，只包含 templateId 和 templateRevision。普通图无该字段仍可读取。打开新实例前比对来源与结果修订，保存沿用原协议，不回传来源作为权限依据 |

- **C42** 需基于真实服务复核模板修订不可变、套用与停用并发裁决、请求幂等、授权隔离、包及输入输出引用和重启后持久化。模板参数当前仅展示声明和默认值。样本的只读与拒绝用例不能证明服务端已实施授权。
- **FE07** 另存按钮已按已保存实例的精确修订接入样本，需联验正式另存契约、参数调整、绑定及校验。**FE08** 接续升级与差异处理。
- 本轮未运行真实 C42、MySQL、Nginx 代理或全量 Maven 验证。未把服务缺失或样本 HTTP 结果计为真实联调通过。
