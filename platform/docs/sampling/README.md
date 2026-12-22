# 采样事件与提交回执 v1

[采样组 SDK 兼容矩阵、压差样包与回调验证](sdk.md)

[任务 #49](https://github.com/dengmawei/multimodal-rule-engine/issues/49) · [原始报文](../../execution-plan/src/test/resources/sampling/v1/reports.jsonl) · [固定事件和回执](../../execution-plan/src/test/resources/sampling/v1/) · [验证和交接](verification.md)

一次读取可能是重投，一次新提交可能只更新状态。下游按可恢复的已提交帧读取逻辑结果，目标侧另按冻结绑定查证效果。例中同一泵的一条双点报文只触发一次。拆成两条时，由宿主在运行前明确选择逐报计算或同刻等齐。

## 事件字典

[SamplingEvent](../../contracts/src/main/java/io/gewu/platform/contracts/SamplingEvent.java) · [SamplingReceipt](../../contracts/src/main/java/io/gewu/platform/contracts/SamplingReceipt.java) · [JSON](../../contract-json/src/main/java/io/gewu/platform/json/SamplingEventJsonCodec.java) · [分区适配](../../execution-plan/src/main/java/io/gewu/platform/plan/SamplingCommit.java)

| 记录 | 身份和所有者 | 何时可见 |
| --- | --- | --- |
| 来源记录 `Offset` | [来源适配器](../source-catalog/README.md)提供空间、来源实例、原分区、原位置。`Report` 另存流和解析修订、设备、毫秒时间、点码集合及 UTF-8 原文摘要 | 从备份、实时来源或其他读游标重读都带回原位置。禁止把副本位置、读批次、值或时间当作原身份 |
| 采样子项与组 | 单值沿用 `SampleId(RecordPosition, fieldPath)`。`sampleGroupId` 标识本次归组所用的原位置集合，按分区、位置数值排序。`Rule` 固定设备、业务对象、策略与必需点集 | 一报含多点仍只有一个来源位置。未齐组也有可恢复的成员清单。补齐后以完整集合派生新引用，历史提交保留原引用 |
| 触发 | `ResultDelivery.Trigger` 使用规范首位置的来源实例、分区、位置，`itemId` 取采样组 ID，`groupId` 取业务对象。计算按空间、运行和节点隔离 | `triggersCalculation()` 为真才调用算子。未齐时分区帧的 `Input.trigger` 只定位输入，回执省略 `triggerId` |
| 分区提交和写权 | [控制服务](../partition-commit.md)按空间、运行、版本、阶段、逻辑分区持有当前 `ownerEpoch + permitId`。提交边界另含 `commitSeq, nextPosition, frameDigest` | 校验当前许可及完整前驱后原子提交。`SamplingCommit.confirmed` 要求原帧完整引用与当前权威头下的可恢复确认证据一致。换主保留历史写入代次，旧许可不能续写 |
| 逻辑结果 | `outputId` 取空间、运行范围、节点、触发、输出端口和从 0 起的端口内序号 | 回执 `outputIds` 必填，按原帧交付清单首次出现顺序列出不同结果。两个目标共享一个逻辑结果。空清单也提交进度 |
| 目标效果、尝试、回执 | [交付契约](../result-delivery.md)按结果、目标、绑定修订派生 `effectId`，再按效果和从 1 起的尝试号派生 `attemptId`。目标登记 `receiptId` | 仅当前持有者能对已确认帧预留发送。查证沿用原尝试。目标确认需原绑定、效果、字节摘要及生效证明一致。采样回执不能代替目标回执 |

报文和提交回执的 `formatVersion` 均为整数 1。长整数使用规范十进制字符串。新事件由 `writeEvent` 稳定编码，点集排序，事件紧凑 UTF-8 字节摘要写入阶段 `inputDigest`。每条 `payloadDigest` 核对的是原文，不能先格式化原文。采样组取 `PlanningFingerprint.of("sample-group-v1", offsets)` 的 64 位十六进制部分，加 `group-` 前缀。后续四类 ID 复用交付契约算法。旧单点帧保持原 `itemId`，不重编旧帧。

## 报文对照

从[泵样本](../pump-samples/README.md)取 D001 的入口、出口和 P001 的压差手算值。本例为拆报专设时间和位置。空间 plant-a，来源 pumps-1，分区 0。入口、出口和双点报文分别用 inlet、outlet、pressure 流，修订均为 1。各流严格解析已声明字段。

| 读取步 | 原位置 | 毫秒 | 入口 / 出口 MPa | 新提交序号 |
| --- | --- | --- | --- | --- |
| 1 | 10 | 0 | 0.30 / 缺 | 1 |
| 2 | 10 | 0 | 原文重投，尚未补齐 | 无 |
| 3 | 11 | 0 | 缺 / 1.00 | 2 |
| 4 | 12 | 100 | 0.30 / 1.00，出口字段在前 | 3 |
| 5 | 10 | 0 | 跨后续提交重读原报 | 无 |
| 6 | 13 | 100 | 与 12 同刻同值，原位置新 | 4 |
| 7 | 14 | 200 | 0.30 / 缺 | 5 |
| 8 | 15 | 200 | 缺 / 1.00 | 6 |
| 9 | 15 | 200 | 完成后重投 | 无 |

宿主按运行、节点、业务对象和原位置查已提交材料。`Rule.accept` 的 `original` 传入该记录，`waiting` 传入该规则和采样时刻的未齐组。只有查实不存在时才传空。已结算且完全相同返回空，原文或解析声明变化则拒绝。禁止在候选阶段提前将位置登记为已处理。输入位置、待齐状态、增量与交付责任应在同一分区提交边界生效。

## 触发对照

| 新位置 | `PER_REPORT` 逐报，运行 each | `COMPLETE_AT_TIME` 等齐，运行 joined |
| --- | --- | --- |
| 10、11 | 分别触发，10 首次尚缺出口 | 10 只存状态，11 按 [10, 11] 触发一次 |
| 12、13 | 每报各一次，字段次序无关 | 两份完整采样，各一次 |
| 14、15 | 14 可用先前出口，15 再算 | 14 等待同刻出口，15 按 [14, 15] 触发一次 |
| 总计 | 6 次触发 | 4 次触发 |

等齐只在同设备、同毫秒且显式启用时适用。不同毫秒分开保留待齐组。组内两个新位置声称同一个必需点时拒绝歧义，保留原材料供查证。组完成后清除该待齐状态，仍保留已提交位置索引。不同来源、不同设备及跨业务对象的组合由绑定与后续计算处理。

## 结果对照

压差为出口减入口，1.00 − 0.30 = 0.70 MPa。起始阶段位置 20，提交 1 用第 7 代写权，提交 2 起用第 8 代。下表列出取得控制侧确认后能看到的逻辑结果。

| 提交 / 下一位置 | each | joined |
| --- | --- | --- |
| 1 / 21 | 已触发，空结果 | 等待，空结果，见[事件](../../execution-plan/src/test/resources/sampling/v1/event-1.json)和[回执](../../execution-plan/src/test/resources/sampling/v1/receipt-1.json) |
| 2 / 22 | 0.70 | 0.70，见[事件](../../execution-plan/src/test/resources/sampling/v1/event-2.json)和[回执](../../execution-plan/src/test/resources/sampling/v1/receipt-2.json) |
| 3、4 / 23、24 | 各一笔 0.70 | 各一笔 0.70，两个结果 ID |
| 5 / 25 | 0.70 | 等待，空结果 |
| 6 / 26 | 0.70 | 0.70 |
| 逻辑结果 / A、B 合计责任 | 5 / 10 | 4 / 8 |

候选、提交结果未知、仅知已提交但恢复材料不全时均不得发布新结果。按原引用查证，已提交走恢复，明确排除提交才允许按原前驱和原输入重做。确认来自控制侧权威记录，读取 JSON 只验证结构，不授予权限。不能按最高序号、最新缓存或目标响应推断可见性。

## 交付尝试对照

以 joined 第 2 帧为例，节点 pressure，端口 out，序号 0。发送字节是 `0.70` 的 UTF-8，无换行。下列 ID 保留前缀，完整值由[测试](../../execution-plan/src/test/java/io/gewu/platform/plan/SamplingCommitTest.java)和固定回执核对。

| 动作 | 效果和尝试 | 允许的后续动作 |
| --- | --- | --- |
| 结果 `output-47efde73…` 绑定 A 修订 7、B 修订 1 | A 为 `effect-d225bc6b…`，B 独立 | 两份责任分别确认 |
| 第 9 代持有者预留 A 第一次发送 | `attempt-01b1aaf5…` | 持久化 UNKNOWN，超时只查原尝试 |
| 目标确定第一次未生效且不会迟到生效 | A 原效果，第二次 `attempt-4b2bec39…` | 再次预留。迟到的第一次否定答复无效 |
| 第二次已生效，响应丢失后查证命中 | 仍为 A 第二次，回执 saved | 补确认，重复回执无新增，未分配第三次尝试 |

同身份异内容、跨目标回执或矛盾证明均暂停该责任。计算回执不随查证变化。此表只对 A 演示尝试，不声称 B 已发送或生效。
