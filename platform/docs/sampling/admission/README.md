# 采样规则发布与分区准入

[任务 #104](https://github.com/dengmawei/multimodal-rule-engine/issues/104) · [验证记录](verification.md) · [画布与查证协议](../../rule-admission/README.md) · [资产预留](../../point-dependencies/README.md)

## 启用与升级

使用现有隔离部署的运行控制、资产和包服务、工作台运行准备与 Worker 准备接口。控制库停写备份后顺序执行 [V045](../../../control-service/src/main/resources/db/migration/V045__sampling_rule_admission.sql)，资产库须已完成 V009。保留 V044 的均温实例、引用、决定和分区日志。切换宿主前停领、核对未决、停止原实例、隔离旧授权。回退同样需停写并保全新表，不能把旧日志直接交给新宿主。

Nacos 中 `gewu.run-start.point-lifecycle-enabled` 默认关闭。显式启用并选择 `gewu.run-start.point-execution-owner=worker` 后使用采样准入。要求 `gewu.run-start.worker-enabled=true`，固定地址、服务凭据和命令容量沿用现有配置。控制侧 `gewu.run-start.point-worker-grant` 必须准确匹配空间、Worker 身份、本机 SDK 摘要。Worker 只声明本机确实支持的 `gewu.worker-preparation.point-capabilities`。二者默认空，缺项不得启动。旧均温宿主仍需显式选择 `control`。失联不会改变执行归属。

## 发布与启动

外部路径相对 `/api/control/spaces/{space}`。浏览器只提交原请求号和身份字段，计划、实际写点、Worker 会话及分区均由服务端取证。

| 路径 | 语义 |
| --- | --- |
| POST `/sample-starts/admission/PUBLISH` 或 `/sample-starts/admission/START` | 只读预览。正文带 graphId、graphRevision、planFingerprint。分别检查当前保存稿和固定发布。容量检查不保留槽位 |
| GET `/point-rules/{graph}` | 分开返回发布、实例、操作身份、控制修订和可用操作。未授权热交接时不提供 ACTIVATE 或 ROLLBACK |
| POST `/point-rules/{graph}/commands` | PUBLISH 或 START。额外带 requestId、action、controlRevision。发布确认后仍需独立启动 |
| POST `/runs/{operation}/commands` | PAUSE、RESUME 或 STOP。核对 requestId、action、operationId、runScope、version、ownerEpoch 及 controlRevision |
| GET 上述命令路径追加 `/{requestId}` | 仅原空间、组织、服务、操作者和原路径可查。202 表示未决。响应丢失或 503 继续用原身份查证，不能换 ID 抢占。重复 POST 须完全同文，含等待期限 |

例如，五节点[压差计划](../../../control-service/src/test/resources/point-dependencies/scoped-pressure.json)的发布命令如下。实际调用使用工作台保存返回的身份和当前控制修订。

```json
{"requestId":"publish","action":"PUBLISH","graphId":"pressure","graphRevision":"7","planFingerprint":"sha256:2a53ade6af7047edd547e93083c6adf3a43b5f1e96ebd3069d036cbfdd894d37","controlRevision":"0"}
```

1. 工作台在受信内部接口 `/run-preparation/sampling/current` 重新编译并检查用户、图、包和目标。控制侧从保存稿的 pointIntents、原目标目录与冻结计划重新推导所有写点和依赖。STALE_DIRECTORY 需刷新目录并重新确认，UNBOUND_INPUT 需先绑定来源。POINT_PRODUCER_CONFLICT、DIRECT_SOURCE、DEPENDENCY_CYCLE 会阻断发布。
2. 控制服务先持久化原请求和失败时要释放的持有者，再获取包、快照和资产预留。资产处于 RESERVED 时没有写权。规则行锁内按预期修订提交控制决定，再按同一份 Publication 结算 BOUND 或 RELEASED。未知时保留原文，由原调用者核权后查证并补做原决定。已绑定的点不会随实例停止而解除。已有点来源的规则须先停止才能整组换版，绑定修订须递增。
3. 启动复核 `/run-preparation/sampling/published`、原引用与实际写权。每次运行独立持有快照和包。Worker 被动打开全部节点，固定会话每阶段一个初始分区。就绪摘要覆盖原命令、全部分区和连接。控制库在一个事务内写入实例、全部许可及启动回执，随后将全套许可安装到原会话。任一分区缺失、会话变化或失权都会阻断放行。安装回执丢失时只允许核权重装原决定，已撤销的代次不会复活。
4. WAITING_CAPACITY 默认结束这次命令，用户重新检查后以新 ID 手动重试。START 或 RESUME 可显式附带 `X-Gewu-Retry-Until-Millis`，取绝对 Unix 毫秒，最远 30 秒且不得超过当前授权。仅在原请求内限时等待可用容量，每轮重新核权。超过期限返回 RETRY_EXPIRED，不跨重启保存令牌或继续等待。
5. 暂停先在控制库撤销整组许可，再关闭 Worker 被动资源。恢复须由原运行操作者重新授权、装配并换代。停止同时释放实例引用。无用户凭据的清理仅处理已决定的关闭和释放。涉及资产决定与安装许可的未决命令需原用户重新授权查证。

## 失败与查证

| 结果 | 处理 |
| --- | --- |
| CONTROL_REVISION_CONFLICT、COMMAND_ID_CONFLICT | 核实原命令和最新控制修订。前者常由并发启动产生，后者意味着同一 ID 被用于不同意图 |
| RUN_PACKAGE_REFERENCE_INACTIVE、SCOPE_DENIED、POINT_WRITE_DENIED | 核实当前身份、包用途、原来源绑定，恢复授权前不能激活 |
| PARTITIONS_INCOMPLETE、WORKER_SESSION_CHANGED、SDK_MISMATCH、CAPABILITY_MISSING | 核对整套就绪摘要、固定宿主与部署许可。禁止保留部分执行权 |
| ACTIVATION_UNKNOWN、POINT_COMMAND_UNKNOWN | 保留请求号，重新核权后查原决定及安装回执。禁止新建同用途命令替代查证 |
| ACTIVATION_NOT_GRANTED | 当前宿主不授予跨版本热交接，不能从图编辑权推断交接权 |
| PREPARATION_EXPIRED、RETRY_NOT_AUTHORIZED、RETRY_EXPIRED | 前者表示 5 分钟内无控制决定，后两者分别表示未获等待授权和超过本次等待截止时间 |

## 后续数据通道对接

Worker 从 `PreparationLedger.activation` 读取本会话许可。调用 `pointBindings(commandId, permit, validMillis)` 只能取得该阶段的实际写点、来源修订和去重后的上游集合。装配[正式点流](../../point-stream/README.md)时须显式提供有效期，不能从一次授权推断后续写入许可。正式提交由控制侧 `SamplingLifecycle.withPermit` 复核当前授权、原包和快照、实际写权、会话、版本、代次和有效期，在同一规则行锁内执行本地事务写入。禁止在回调中发送不可回滚的外部请求。监控中的 WAITING 表示已获运行决定、等待输入，不能据此推断任何已提交读数或外部交付。后续跨规则分发和交付按真实帧单独核对。
