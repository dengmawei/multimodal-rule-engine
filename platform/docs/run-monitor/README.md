# 运行监控与故障诊断验证

[前端 #37](https://github.com/dengmawei/multimodal-rule-engine/issues/37) · [诊断 #26 / C28](https://github.com/dengmawei/multimodal-rule-engine/issues/26) · 2026-12-20

## 环境与范围

初始基线 `e014381`，合入分区提交 `1b31f7f` 后的前端构建 [a40ce40](https://github.com/dengmawei/multimodal-rule-engine/commit/a40ce406cee1d54641e9254dbfa3a06341970cb5)。Windows、Node 24.14.1、npm 11.11.0、Playwright 1.65.1、Chrome 159.0.8154.112。工作目录为 `platform/workbench-ui`。构建与[测试摘录](checks.txt)分开记录。

浏览器样本身份为 plant / observer，无画布写权限。Chrome 通过本次独占的 Nginx 1.31.10 回环监听访问 Vite 和 [HTTP 样本上游](../../workbench-ui/tests/browser/run-monitor.spec.mjs)。四节点 ID 和端口与[固定规划输入](../../workbench-service/src/test/resources/group-temperature-plan/v1/plan.json)一致。[运行数据](../../workbench-ui/tests/run-fixture.mjs)为人工合成，时间线使用 UTC。仅保存合成业务身份、请求计数和页面，无管理凭据、私有配置或目标地址。

## 分项核对

| 用例与样本 | 预期 | 代理样本实测 |
| --- | --- | --- |
| A · #26 C28，op-1 至 op-4 | 四类首因分开筛选，定位机组和运行版 | [缺员 G1](MISSING.png) 定位 associate，[等待发送 G2](PENDING.png) 和 [回执待确认 G3](UNKNOWN.png) 定位 output，[执行失败 G4](FAILED.png) 定位 mean。G1 沿用 V3，对照 V4 的成员、绑定及目标变化。实例、计算、提交和交付分别显示 |
| B · #18、#26，G1 / P101 | 时间线切换不下发命令，返回实时重新读取 | 14.999、15、16 秒依次显示有效、到期、已恢复。冻结期间读取计数不增加，返回实时重新读到到期，写入 0 次。[手机记录](390.json) |
| C · #19、#20、#26，op-3 / mean / p0 | 区分队列、来源、原帧和持有代次 | 队列 32/32，来源偏移 702，阶段下一位置 23，提交序号 3。查原帧显示已提交。延迟另一次查询，切至代次 8 后代次 7 的结果未进入新视图。[查证身份](causes.json) |
| D · #21、#22、#26，op-3 / out-102 | 缺口定位到分区，按原效果查证，不新增目标发送 | mean/p0 可恢复至 2，缺第 3 项增量。A 的首次查询不可用仍未知，再查同一 effect-A、try-A、绑定 7 和内容摘要得到 receipt-A。B 的证明独立，浏览器 POST 为 0。[回执对照](receipt.png) |
| E · #24、#25，op-1 | 正式操作先确认，失效、竞争和撤权不能重发 | 取消停止未写。暂停响应 504 后仅 GET 同一请求，恢复后实例运行中。停止竞争和暂停撤权均拒绝。四次确认共四个 POST。[原请求](unconfirmed.png) · [命令记录](commands.json)。另测换代使原意图失效，离页返回核对原请求，再确认停止，实例已停止。[跨页记录](controlScope.json) |
| F · #26、#32，首页与运行页 | 默认只列时长，阈值不干预计算。断流、停更、拒读分别处置 | 阈值 10 秒后等待 22000 ms 的 G3 在两页优先，详情一致。重复序号与 503 显示未知并保留最后时间。离线后重连立即读一次，推进 5.1 秒再读一次，403 清空列表。[停更](stale.png) · [读取计数](reconnect.json) |

### 原帧记录对照

[单元测试](../../workbench-ui/tests/unit/diagnostics.test.mjs)使用 [#20 的独立 Kafka 故障记录](../partition-journal/partition-progress.json)。第 3 帧接管前后序号相同、下一位置同为 23，摘要不同。原帧由 UNKNOWN 到 NOT_COMMITTED，新帧为 COMMITTED。替换摘要会被拒绝，第 4 帧丢失响应后查询为 COMMITTED。这里核对了前端候选字段与历史记录的映射，没有重跑 Kafka，也未通过真实 HTTP 查询控制服务。

### 视口对照

每档均按 G1 查询、进入首因、检查节点焦点、切换样本、回实时、返回筛选结果并检查页面宽度。390×844 额外断言选中节点下边缘不被固定导航覆盖。

| 视口 | 查询前 | 冻结于 15 秒 | 请求记录 |
| --- | --- | --- | --- |
| 1920×1080 | [总览](overview-1920.png) | [成员与只读画布](frozen-1920.png) | [记录](1920.json) |
| 1440×900 | [总览](overview-1440.png) | [成员与只读画布](frozen-1440.png) | [记录](1440.json) |
| 1366×768 | [总览](overview-1366.png) | [成员与只读画布](frozen-1366.png) | [记录](1366.json) |
| 1038×617 | [总览](overview-1038.png) | [成员与只读画布](frozen-1038.png) | [记录](1038.json) |
| 390×844 | [总览](overview-390.png) | [成员与只读画布](frozen-390.png) | [记录](390.json) |

## 待联调约定

本次范围为工作台前端。基线的控制服务提供时间窗口样例接口，尚无 #26 正式运行投影、原帧和逐目标回执读接口或 #24、#25 正式生命周期协议对应端点。下面是[适配器](../../workbench-ui/src/run/diagnostics.js)与样本间的候选约定。沿用工作台的空间鉴权客户端和同源控制服务前缀，未新增服务、代理路由或写入权限。未接入、响应失配或超时时不假定运行正常，也不把样例执行当作正式运行。

- `GET /api/control/spaces/{space}/runs` 返回空间内有权读取的有界投影，含 spaceId、单调递增的 sequence、observedAt、fresh 和 items。一次完整响应受工作台 1 MiB 限制，当前在返回范围内筛选。首页取至多四条，运行页列出全部已返回记录。完成一次读取后等待 5 秒再查，在两页间共用一个轮询。授权拒绝清空投影。
- 每行由 operationId 与 groupId 定位，包含 runScope、graphId、运行版、最新发布版与差异、持有代次、控制修订和可用动作。自带的 history 只限同一范围、版本和持有代次。各样本提供独立的四项状态、首因及节点、节点和连线、成员、队列、来源、帧、恢复和交付信息。样本代码给出字段全例，序号、修订、代次和等待毫秒用十进制字符串。
- 基于上述路径，`GET /{operationId}/frames` 按范围、版本、机组、持有代次、阶段、分区、序号、阶段下一位置和摘要核对。相同范围下的 `GET /{operationId}/deliveries` 绑定输出、目标、绑定版本、效果、尝试和内容摘要。回复必须回显身份，确认回执须含 receiptId。查证仅作为该行证据，后续投影由服务端更新。
- `POST /{operationId}/commands` 将 requestId、action、operationId、runScope、version、ownerEpoch 和 controlRevision 固定为一次意图。操作仅允许服务端显式授权的 PAUSE、RESUME、STOP。服务端还须在执行时复核权限、代次、版本、幂等与实际结果。`GET /{operationId}/commands/{requestId}` 查原意图，回显匹配后识别 CONFIRMED 或 REJECTED。失联及查证不可用保持未决，原请求在同一空间页面会话内保留。

### 复核与真实验收边界

在 `platform/workbench-ui` 执行 `npm ci`、`npm run build`、`npm test` 和 `npm run test:browser`。独立复核可用 `npm run test:browser -- run-monitor`。不传端口时直连本地样本。经代理时设置 RUN_FIXTURE_PORT=18238、RUN_PROXY_PORT=18237，将独占的 127.0.0.1:18237 根路径转发到 127.0.0.1:18238，保留请求路径。RUN_EVIDENCE 指定截图和合成身份记录的输出目录。

**待真实联调**。A、B 的 C28 仍需实际运行记录与部署代理对照。C、D 仍需 #20–#22 和 #26 联合制造限速、提交丢响应、真实持有者切换、恢复缺口和目标 A 丢回执，独立核对目标实效。E 仍需 #24、#25 核对真实授权、执行次数、暂停后消费及版本交接。F 已验证浏览器行为，服务端投影新鲜度仍待 #26 核对。以上样本结论不代替原议题签收。