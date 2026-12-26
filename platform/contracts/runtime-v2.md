# 运行身份、时间和提交契约 v2

[消息类型](src/main/java/io/gewu/platform/contracts/RuntimeMessage.java) · [专用编解码](../contract-json/src/main/java/io/gewu/platform/json/RuntimeJsonCodec.java) · [身份算法](../contract-json/src/main/java/io/gewu/platform/json/RuntimeIdentities.java) · [固定向量](../contract-json/src/test/resources/runtime/)

## 读写边界

运行通道在调用前指定具体根类型。新类型的 `formatVersion` 为整数 2，旧入口、原事件字节和公共注册保持原样。长整数和修订为规范十进制字符串，分区下标、批内下标等 int 为 JSON 整数。对象字段按名称排序，数组按业务顺序保存，可选值缺省时省略。显式 null、重复键、未知字段、尾随内容、未知枚举、未知必需版本均拒绝。拒绝后保留原件，不能过滤字段再保存。

| 写出材料 | 原读取器 | 新读取器 | 回写或转换 |
|---|---|---|---|
| 原采样事件、回执 v1 | 各自旧入口可读 | `readLegacyEvent`、`readLegacyReceipt` 可读，返回缺失能力集合 | 仅用原类型和原入口保持 v1。存档和原帧摘要沿用原字节 |
| 新工具原样保留的 v1 | 可读 | 同上 | 既有稳定编码不变。转 v2 需补权威接管、状态、绑定及提交材料，不能从回执倒推 |
| v2 窗口、读数、提交、交接、查证和目标尝试 | 拒绝 | `read(json, 具体类型.class)` 可读，`write` 无损回写 | 禁止降为 v1。无公共降级输出接口 |
| 未知必需版本或附加语义字段 | 拒绝 | 拒绝 | 先取得相应读取器或经验证的无损转换 |
| v1 计划帧、点事件和其他独立协议 | 沿用原有专用入口 | 保留原路径，运行通道拒绝直接混读 | 按下表逐项映射，禁止猜测版本或复算替换历史身份 |

| 现有类型与入口 | 复用字段和含义 | 新增或无法直接转换的内容 |
|---|---|---|
| SamplingEvent、SamplingEventJsonCodec、SourceCatalogJsonCodec | Report 的 position、解析修订、deviceId、points、timestampMillis、原文 payloadDigest。Rule 决定组与触发 | Reading 增加来源时间口径、首次接收、分支接管、有效期和排序依据。原报重读按原位置查证全材料 |
| SamplingReceipt、SamplingEventJsonCodec | 空间、运行、计划版本、阶段、分区、历史代次、提交号、frameDigest、采样组、可缺的 triggerId 和输出清单 | 单一 nextPosition 无法表示多输入。旧摘要不能替代新帧摘要，旧回执不能推出状态编码、写权、定稿或目标确认 |
| PointEvent | 单绑定内 position、binding、eventId、sampleTime、effectiveAt、expiresAt 与失效原因 | 原位置属于测点绑定，不能充当来源位置或提交序号。仅可精确表示为毫秒的时刻能直接对照，失效事件不能还原为新采样 |
| IntervalCoverageContract、EventRecordJsonCodec | 设备和 coverageDomain 下的区间、解释前沿与 closedThrough。原 eventTime 是发布时间 | 进度 W 与覆盖边界独立。沿用 Prefix 校验连续解释，未知量保留未知，不能由 W 生成右端表底 |
| OutputRecord、RecordChange、EventRecordJsonCodec | 保留 entityKey、eventTime、payload 和 quality。Result.change() 对应完整 Upsert 的 resultKey、revision | Append 仍走旧追加身份，不能凭空补修订。Delete、Add、Retract 不在本次线协议内，禁止改成 Upsert。业务生效、定稿及外部确认分列 |
| TimerEvent | 旧到期时刻、注册代次与发生序号仍由原 SDK 持有，legacyTimerDomain 固定 EVENT_TIME | 新 Action 明示时间域、节点、业务键、槽位、到期和注册代次。旧时钟禁止解释为运行时钟 |

## 计算与恢复

1. 以空间、来源实例、原分区、原位置查原报。重读复核流和解析修订、原文字节摘要与解析结果。组按原位置规范排序取 `sample-group-v1`，采样触发沿用 `sampling-trigger-v1`，详见[采样契约](../docs/sampling/README.md)。同值新位置独立成报。未齐组无触发和结果，允许提交状态。单组输入用 `requireSample` 复核整份事件。批量输入须由宿主逐段核实。
2. 业务键含键域和稳定对象 ID。定时动作身份取空间、运行、阶段、节点、键域、键、槽位、时间域、到期与注册代次。重置同槽时递增注册代次。事件进度和运行时钟独立唤醒。先按时间交错处理，再按同刻旧区间结算、失效、更新、快照处理。更新按来源顺序、持久接管序、子项排序，无修订约定时来源顺序填 0。跨来源偏移不比较。
3. `revision-output-v2` 固定空间、运行、节点、端口、键域、键、结果键、修订。结果键需区别不同分支、窗口或不同事件实例。旧追加型 outputId 保留[原算法](../docs/result-delivery.md)。目标按 outputId、targetId、bindingVersion 派生 effectId，每个获准发送再按 effectId 和 attemptNo 派生 attemptId。业务身份不含 Worker、写入代次、提交序号或网络重试。原内容变化报冲突，不能换身份重发。
4. 分区按 spaceId、runScope、version、stageId、partitionId 隔离。起点序号与代次均为 0 并绑定起点摘要。之后提交号递增 1，完整前驱必须等于权威头。候选的紧凑 UTF-8 全文做 SHA-256，含当前许可、各通道输入段、状态 CodecRef 与摘要、待处理动作、计算、交接及目标原文引用。通道由计划唯一定位输入分片，位置按 [position,nextPosition) 接续。纯定时批无输入。交接引用在提交后派生，避免自引用摘要，下游按上游完整位置和从 0 起的交接序号查重，再核对原键、触发、目的与内容。
5. 宿主在同一写事务内提供 Authority，校验授权、写许可和恢复材料，调用 requireAppend 后原子登记。Authority 不接受运行消息反序列化。未决分区冻结，Lookup 必须查询原代次、原序号和原摘要。UNKNOWN 保留原候选，NOT_COMMITTED 需权威排除迟到落地，retry 才能持新许可重验原前驱与材料。COMMITTED 仅用于核验已提交前缀与恢复，不授予写权。
6. 目标责任随计算帧登记。目标尝试独立持久化，按已提交帧核对 requireDelivery 和原文 requirePayload。UNKNOWN 仅按原尝试查证，reconcile 要求同一原绑定和尝试。禁止以超时或普通未查到创建新请求。确认原尝试未生效并排除迟到写入之前不得发起下一次尝试。目标端幂等、按键保序、证明来源与保留期由宿主和交付协议保证。

## 给工作台的字段对照

[unit-temperature-late-reading v2](../contract-json/src/test/resources/runtime/v2/unit-temperature-late-reading.json) 以 10:00:00 为零点，演示值用相对毫秒，正式运行使用同一时间基准的毫秒。样本外层是测试索引，reading、timely、waiting、complete 分别是运行消息。D1 / iot-801 对应 P101，D2 / iot-802 对应 P102，同属 U01。external 仅列混合入口对照，向量实际解析本地入口。

| 业务问题 | 运行字段 | 样本含义 |
|---|---|---|
| 哪条读数、何时被接管 | report.position、report.timestampMillis、timeSource、firstReceivedAtMillis、branchId、takenAtMillis、takeoverSeq | s1、s2、t9、t5 的本地位置 1～4。t5 第 5 秒采样，第 12 秒接管。案例未另给入口耗时，示例首次接收取接管时刻 |
| 哪段可用 | validForMillis、startMillis、endMillis、Reading.order() | 有效期和窗口均左闭右开。第 10 秒归下窗，第 15 秒 s2 失效。两泵整窗覆盖才发布此例均值 |
| 为何不同 | policy、progressSource、marker.takeoverSeq、cutoffMillis、recordedAtMillis、progressMillis | 及时标记序号 4，t5 序号 5。完整分支第 12 秒仍等待，无值。第 13 秒序号 6 的可信 W 到 10 秒，只封闭严格早于 W 的输入 |
| 何时生效和定稿 | key、nodeId、portId、resultKey、revision、effectiveAtMillis、finalizedAtMillis | timely-10 第 10 秒 26 ℃。complete-10 修订 1 在第 10 秒生效，第 13 秒定稿 28 ℃。等待时省略定稿，禁止填零 |
| 计算是否提交 | Lookup.requested、outcome | [lookup.json](../contract-json/src/test/resources/runtime/v2/lookup.json) 是未决反例，查证成功后才能由同一原引用构造 COMMITTED 证明 |
| 目标是否已确认 | committed、outputId、target.targetId、bindingVersion、effectId、attemptNo、attemptId、confirmation.confirmedAtMillis | [targets.json](../contract-json/src/test/resources/runtime/v2/targets.json) 对应同一结果。A-1、B-1 是目标加尝试号的展示简称。第 13 秒 A 已确认，B 未知且省略 confirmation。第 14 秒查原 B-1，attemptId、attemptNo 均不变 |

严格策略必须先有可信来源能力。联合 W 由宿主按冻结依赖、前置接管和顺序核验，不能由墙钟、心跳或消费到末尾推算。按可靠顺序使用当时的窗口截面判定每条输入，保留已拒绝项的原因，禁止拿最终标记重判早先已拒绝的输入。requireSuccessor 禁止进度回退和更换已封闭截面。即使 W 到达窗尾也要单独校验各成员有效覆盖和计量解释。
