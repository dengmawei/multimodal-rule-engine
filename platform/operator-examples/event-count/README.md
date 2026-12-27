# 精确事件计数

`event-count` 1.0.0 提供 `statistics.event-count`。从 `platform/` 执行 `mvn -o -B -ntp -pl operator-examples/event-count -am verify`。测试生成可安装的 `target/packages/event-count-1.0.0.zip` 和同名 `.digest`。包内包含规划与工厂入口、配置校验页、[Schema](package/event-count.schema.json) 和[小时样例](package/event-count.example.json)。测试与服务依赖均不进入包。

## 输入责任

一个 `in` 接收单一 `business-event` 追加流。上游先按照运行时冻结关系确定归属，跨版本接续的恢复动作沿用触发时的组。按 `groups` 分区，键语义为 `group / entityKey / group-key`。每个身份的所有副本须始终交给同一所有者。若编号可跨组且路由无法证明稳定，先在上游按身份归并。拒绝由机组平均温度推算泵级触发。

| 必需字段 | 口径 |
| --- | --- |
| `groupId` | 与外层文本键、当前受管业务键一致 |
| `producerId`、`scopeId`、`eventId` | 稳定生产者、生产者声明的唯一范围、业务事件号。若只在设备内唯一，范围必须包含设备。使用完整文本并保留各段长度。空间、运行、节点、组由受管状态隔离 |
| `transition`、`effectiveTime` | 已确认动作和毫秒 TIMESTAMP。时间契约 eventTime 的 effective 角色指向 effectiveTime，两者须相等 |
| `episodeId`、`objectId` | 文本，可显式为 null。前者用于冲突核对，后者是稳定对象号。缺少对象时次数仍可用 |
| `condition_<名称>` | 可选配置引用时必填，沿用具名判断 TRUE、FALSE、UNKNOWN。只在相应动作命中时判定 |

文本为 1 至 128 个字符，拒绝空白与控制字符。接收 GOOD、DERIVED、ORIGINAL_VALID。外层 EventRecord.eventId 只标识传输。宿主负责同一接管位置的故障重放，新位置的同一业务事件只增加输入和重发数。动作、业务时间、对象、生命周期或被引用的判断变更均为冲突，保留原贡献、首个冲突副本和诊断 EVENT_ID_CONFLICT。受影响的开放窗口按保守口径标记全部项不完整，已定稿结果不改写。

## 统计与发布

- 每节点一个固定周期。window.startMillis 与 endMillis 冻结一个实际对齐周期，后续按相同跨度和相位滚动，起点计入、终点归下一期。使用对应 branch 的受管窗口，严格有序路由，事件时间到期按 CLOSE_INTERVAL 处理。宿主须在交接齐全后推进可信进度。缺进度保持等待，低于已发布进度的历史不得再并入。
- 各个 items 独立选择动作集合及可选具名条件。COUNT 统计发生次数，DISTINCT 统计对象集合大小。对同一输入流另开两小时节点时，示例 branch 改为 twoHours，endMillis 改为 1798344000000。两个节点分别直算，禁止相加小时台数。期末开启笔数另取权威告警状态。
- 每个见过输入的组和周期只从 out 追加一个 event-count 终版。稳定结果由 runScope、nodeId、groupId、branch、startMillis、endMillis 定位，phase 为 FINAL，revision 为 1，业务时间取窗尾。inputs 包含 duplicates 和 conflicts，unique 仅统计首次接纳的事件。各指标同名字段附带 <字段名>Status，取 COMPLETE、UNKNOWN_CONDITION、MISSING_OBJECT 或 IDENTITY_CONFLICT。依据不足时只给出已确认的正数，无确认贡献返回 null，整行质量为 UNKNOWN。依据完整且无命中时为 0。无输入的组或周期不臆造零行。
- 当前不接受更新、删除、过程快照、无身份输入、滑动窗口、日历换版、按接收时间或运行时钟截止、过程发布、近似算法。跨组换键与上游保障范围证明归接线方。未提供事件流时，不可将原有机组告警或分拆后的测点直接接入。

## 状态及超限

清单提供 PORT_DISCOVERY_V1 和 MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.WINDOW.MAP，需要 KEYED_STATE_V1。单项时钟和 MAP 能力无法代替完整组合。状态均为 public-value-json 第 1 版。按组预留 12,288 字节身份 MAP 加 16 个各 256 字节的窗口，合计 16,384 字节及 64 个动作槽。

小集合基准采用完整事实表。每次新增事件按窗和计数项从事实重建精确集合以检查对象上限，定稿时按相同规则计算，时间开销与保留条数和项数乘积有关。默认样例上限为每组 32 个身份、每窗每项 8 个对象。条数上限与编码字节上限先到者生效。规划时按峰值唯一事件速率乘以周期跨度加保留时长估算条数，并计入最大身份、条件和冲突副本的编码空间。超出本包容量时应缩小范围或另行评估存储能力。

窗尾释放计数，原身份保留到可信进度抵达窗尾加 retentionMillis，样例为一小时。超出该保障期的改时重放无法由本节点识别，来源必须禁止超范围重放，历史复算使用隔离运行。宿主另行保留恢复材料。超限抛错后须阻止该范围继续推进，丢弃整批候选并保留原位置，不能跳过事件或修改定稿。提交未知先查原批。

持续告警的 `alarm-event` 须经过独立的 `alarm-event-mapping` 1.0.0 包再接入本包。映射要求可信的来源与运行范围，机组动作不推断泵标识。见[接线约束与精确包复测](alarm-mapping.md)、[泵级跨期验证](verification.md)及[早期测试映射记录](alarm-handoff.md)。
