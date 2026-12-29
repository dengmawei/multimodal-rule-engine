# 固定 Worker 会话复测

议题 #175。接线基线 `55772d147acbced7c206ce954eaca6a7202d1e6f`，首版入口 `b1aac4222fcc62bdfa228240e6198f7596e1f57b`。验证代码 `d0845f1316abd6fadaefdf914fcc859b6fd8ea6d` 补强释放、恢复校验和失权路径。沿用[压差图复测](README.md)准备 Java 17、Kafka 4.1.2、Redis 和精确包。全部命令从本工作区 platform 目录执行。

## 接线

仅启用既有固定准备服务的受控环境可使用本接口，沿用 `t02-isolated-test` 启动门和 `gewu.worker-preparation.*` 配置。普通实例默认关闭。Nacos 设置 `gewu.worker-runtime.enabled=true`，按本机实际资源提供 `slots`、`state-bytes`、`timers`、`recovery-bytes` 四项同前缀限额，以及已核实的 `gewu.worker-preparation.point-capabilities`。控制端由 `gewu.worker-runtime.control-service-id` 发现，隔离运行留空时在仓库外原 Properties 文件中填写 `control.origin`。沿用该文件的 `control.token` 和 `request.timeout-millis`。内网地址须受信，凭据不随请求正文、证据或模板入库。

所有入口都是 `POST /internal/worker/runtime/` 下的 JSON 操作，沿用 `X-Gewu-Worker-Control-Authorization`。必须先由控制端按完整已发布计划完成原 `preparations` 与 `initial-units`，保留原命令和会话。在 `host.SamplingReservation` 中查看各 record 的字段。准备回执没有写权。

| 操作 | 请求 | 响应与约束 |
| --- | --- | --- |
| format | Key | 本次 Worker 的 CodecRef，绑定本地 SDK、实际 SamplingFrameCodec 和 JAR 内 schema 摘要 |
| reserve | Reserve | Prepared，重验两阶段回执、冻结成员、逻辑分区、SDK 和所有包。复用命令槽，按布局独立扣减实际分区数、状态和动作预算及原件字节 |
| origins | Key | 从原文件逐个核验摘要并解码，返回 Prepared。仅证明 START 零态，不能用作运行中的最新头 |
| release | Key | 停止并释放本次子资源，返回父槽的原 Receipt。重复释放幂等，迟到预留拒绝。关闭父命令也会清理子资源 |

每个 Origin 使用一个从零起算的 `input` 通道。零态文件覆盖版号、完整分区、实际状态编码、同次取材和准入摘要绑定的空快照、全部业务键及空交接和交付前缀。空分区同样占槽。原点回执须由控制端独立冻结。只在 START 时按该零态构造空动作、空窗口、空告警、无未决的恢复图像。跨代恢复仍须逐分区核实当前许可和实际计算、交付日志。单机逻辑额度不代表已完成物理内存或磁盘容量压测。

1. 控制侧签发每分区 Authority 和独立交付租约。Worker 注入 `RuntimeSamplingSession session` 和 `RuntimeAccess.Control control`。后者即 `session.control()`，始终核实本地原槽和分区。使用 `new RuntimeAccess(receipt, grant, control)`。禁止从旧的 SamplingActivation 或 Permit 转换。
2. 对该实例调用 `open(settings, log, archive, origin.head())`。宿主提供受保护的独占物理日志、稳定路由和归档。原点与当前写者授权前沿分开传入。Worker 先查 latest 和 original、核对原帧归档及前后位置，然后隔离旧事务并按 Kafka 前缀回放。未知意向只在原授权仍有效且回读完整时结算。撤权、缺批、异文、未决跨代或回调失联均停下。
3. SINK 使用同一实例的 `delivery(journal, bindingsDigest)` 作 DeliveryJournal.Access。交付持有独立代次，外层仍需核实额度、接收器及读写权。正式 POINT、订阅、Kafka 绑定、状态持久卷与服务级调度由主工位装配。
4. `session.activate(receipt, bindings)` 只绑定所有已预留分区的实际日志。激活前不登记新计算意向。下游连接及 advance 按[原说明](README.md)执行。外层持有日志和端点，停稳后关闭图和日志并释放子资源。释放后原命令不能重新预留。
5. Feign 回调使用 `/internal/control/runtime/{check,register,settle,latest,original,delivery}`，请求及响应类型见 `client.RuntimeControlClient`。控制端核实当前会话、原命令、前沿、代次、许可、目标依赖及独立租约。返回的 requestDigest 按原请求 UTF-8 字节计算，拒绝非成功状态和异文，网络层不自动重发。

## 实验与边界

专项 39 项通过。Worker 及其依赖的 Maven verify 通过 389 项，其中 Worker 171 项。两轮均零失败、零错误、零跳过，覆盖有重叠。未执行全仓 verify。对账脚本同时通过留存原件和本轮原日志，手动将临时副本首轮恢复额度增加 1 字节后按预期拒绝。Worker JAR 内的 schema 与源码字节一致。

- `RuntimeSessionIT` 通过 MockMvc 调用 Worker HTTP 入口，真实加载压差图四个包。核对错会话、未授权、错误格式、缺证、坏包、四种额度不足、重复及冲突、未激活、零态原件损坏和丢失、重复释放、关闭父槽和空分区。
- `RuntimeAccessIT` 使用真实 Feign 和受控回环 HTTP 权威端，验证六个操作及摘要、旧租约、失权、固定会话。模拟登记已落而响应为 503。位置冲突时拒绝结算，原件恢复后隔离生产者并从真实 Kafka 空前缀确认 NOT_COMMITTED。登记和结算各一次，原始操作序列见[原尝试记录](session-attempt.txt)。
- `RuntimeSamplingGraphKafkaIT#reservedPressure` 使用真实精确 ZIP、原命令槽、独占 Kafka、真实归档、回环 HTTP 目标。控制回调由内存夹具提供，第二轮重建受控槽和图，复用测试身份并更换计算许可与交付代次。每轮对 7 个分区预留 114688 状态字节、7 个动作、5992 恢复字节。周期第 4 帧丢确认后，缺原尝试时拒绝，回读原批得到 COMMITTED。独立消费者核对 37 帧、11 个 HTTP PUT、1 个原尝试 GET、5 个点效果，共 16 个唯一效果。[原始记录](session-pressure.txt)保留两轮回执、各帧、正文、查证和目标证据。
- 本次没有运行真实控制库签发或授权服务、生产点流、跨机恢复、扩缩容、工作台、五图、浏览器或代理联验。包服务目录、安装回执、身份、许可、时钟和 POINT 接收器均受控。测试使用临时隔离目录和随机回环端口。未改旧协议或正式控制库。

## 复跑

先按[原说明](README.md)准备本机运行库、环境变量和包，然后执行以下命令。普通 verify 不自动执行 IT，必须单独指定。

```powershell
mvn.cmd -o -B -ntp -pl worker-service -am test '-Dtest=RuntimeSessionIT,RuntimeAccessIT,RuntimeSamplingGraphKafkaIT,SamplingGraphIT,SamplingGraphKafkaIT,RuntimeRecoveryIT,RuntimeRecoveryTest,PreparationLedgerTest,WorkerRecoveryPointTest,InitialUnitPreparationTest,DeliveryJournalTest,TargetDeliveryTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 worker-service/src/test/scenarios/runtime-sampling/reconcile_session.py worker-service/target/runtime-session-graph.txt worker-service/target/runtime-session-attempt.txt
mvn.cmd -o -B -ntp -pl worker-service -am verify
```

只复核仓库原件可运行 `python -B -X utf8 worker-service/src/test/scenarios/runtime-sampling/reconcile_session.py`。该脚本从首帧快照的图摘要、已回读业务键和实际编码重建每个零态，复算文件长度、原点、逐键、交接、交付摘要和 schema，同时调用既有逐帧逐目标对账。原始记录仅统一文件行尾。构建与拒绝路径记录见[分轮摘要](session-tests.txt)。
