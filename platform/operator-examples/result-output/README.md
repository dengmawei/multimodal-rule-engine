# 结果输出包与 Worker 交接

每个输出节点只接一条 result 边，消费已编号的上游结果。一个节点固定一个目标修订，多个节点可共用该结果。解析时按 sourceNode、sourcePort、fields[].source 校验上游稳定身份。fields[].name 是目的字段名，标准结构沿用源字段名。spec 明确类型、单位，成员数组还应逐列声明行结构。所有映射均必填。点只收一个标量，HTTP 支持标量、字段行和明确获准的成员集合。

| 输入或动作 | 字段与时间含义 |
| --- | --- |
| INPUT / ROW / COLLECTION | entityKey 是已绑定的对象编码，eventTime 为上游原业务时间。事件 ID 为原 Result.outputId，回调只投影映射字段 |
| EVERY_RESULT | 同值新结果仍写点或生成 HTTP 责任 |
| ON_CHANGE | 首值发布，仅比较 compare 中显式选定的目的业务字段。时间、触发和未选字段不参与 |
| PERIODIC | 以毫秒表示 periodMillis，按 Unix 时间原点对齐。plannedAt 是独立的计划毫秒时刻。仅取该边界前已提交的最近有效结果，不改 eventTime。repeat 默认 true，关闭后仅在存在新结果时发布 |
| 失效 | 必需字段明确不可用时撤销对应分支的有效性，停止周期发布。恢复后按首值处理 |
| 交付 | 逐次和变化复用原结果身份。每个有效周期产生独立定时结果，正文保留原结果引用。提交后按 ResultDelivery 查原责任与原字节，发送和确认时间由交付侧记录 |

宿主先检查空间与当前授权，提供精确包和已核验的 ResourceSnapshot。配置不持有 URL 或凭据。策略返回待提交的变更、点更新和交付材料，不能据此推断提交成功或外部已生效。

## 规划与装配

[压差配置和目标样例](examples/targets.json)中 config 是包配置，resource 是宿主独立提供的资源描述样本。point、each、change、period 分别为虚拟点、逐次、变化和周期目标。fresh 单独演示关闭无新值重发。样本的 demo-output 空间、P101 对象、v1 规则版本及绑定修订 7 均为模拟数据。

- 通过包服务验证精确 ZIP 和 SDK，再发现端口并解析。输入必须是以对象编码为实体键的追加型事件，使用事件时间。结构取 INPUT、ROW 或 COLLECTION，质量码支持 ORIGINAL_VALID、DERIVED、GOOD、VALID 和 CALCULATED。来源字段必需，声明可空时显式 null 撤销本次映射，缺字段或型别不符属于契约错误。
- 每份 ResourceSnapshot 用 EXTERNAL_RESOURCE，resourceId 对应 target。point.write 或 result.publish 由宿主核权后附加。目标 fields 按目的名声明所有必需 spec，要求与本节点投影完全一致。标量用 ValueType.Primitive 名称或 DECIMAL:精度:小数位。单位须与上游完全相同，不做转换。配置中的 bindingRevision 经 Revision 复核为规范十进制字符串。
- 集合仅允许一个 MEMBERS 数组，columns 逐个声明非空行的标量列名和类型，行顺序保留。HTTP 资源必须给出 acceptsMembers=true、maxMembers、maxBytes 和 minIntervalMillis 三个正整数限额。例见 [集合测试](../../worker-service/src/test/java/io/gewu/platform/worker/host/OutputBranchesIT.java)。频率按当前对象和目标绑定登记责任的时钟计算。连接器跨对象的共享配额和网络节流属于交付侧。
- 宿主向 [OutputBranches](../../worker-service/src/main/java/io/gewu/platform/worker/host/OutputBranches.java) 提供分区、上游绑定、已打开的节点实例和目标快照。每个实例由加载宿主关闭。每个上游结果在同一目标只允许一个动作，重复目标会拒绝装配。上游先按提交前缀与触发身份去重，同一批按顺序使用前一候选。初始键取 policy(node).initial()，恢复按节点调用 restore(change)，禁止缺失时自动重置。
- 输入调用 accept，失效调用受影响节点的 invalidate。定时由宿主按边界有序调度，使用 policy(node).timer(plannedAt) 作为 TIMER 步触发，tick 读取该时刻的已提交状态。时钟回退报错，不能把新结果倒填至较早的计划时刻。定时触发使用保留的 publication-clock 来源，分区 0，偏移取计划毫秒，子项和组取节点和对象。每个定时动作单独成步，不推进阶段输入位置。
- 将 changes、points、deliveries 与同一步的其他候选一并交给 PartitionBatch。仅确认后安装新状态，提交未知按原尝试查证。状态摘要绑定空间、运行、版本、分区、节点、对象、目标、修订、包、配置和资源。无首值、失效、关闭重发且无新结果等空动作仍可登记时钟。PUBLISHED 只表示候选中已有材料。

## 报文与错误

HTTP 正文为 UTF-8 JSON。objectId、outputId 引用原对象与原结果，eventTime 保存 epochSeconds 和 nanoAdjustment，plannedAt 只出现在周期目标，单位为毫秒。fields 使用 PublicValueJsonCodec 的规范字段编码，十进制和 INT64 是字符串，units 只包含有单位的目的字段。点更新另带 nodeId、updateId、kind，按原结果、节点、点、绑定修订和更新种类稳定编号。VALUE 带数值，INVALIDATED 只在有效转无效时发布一次，不填零。

计算包的 ROW 若含 fieldTimes，按其中 field 和 at 复核每个投影字段的原时间，缺失或重复则拒绝。HTTP 另外以目的名为键保留 fieldTimes。单值点的 eventTime 取所选字段的原时间，resultTime 保留行事件时间。变化比较排除这些时间及系统元数据。对接计算包时按其真实引用选择 row 端口、FLOAT64 类型与单位，不能直接套用样例中的 difference 和 DECIMAL:8:2。

| 诊断或状态 | 处理 |
| --- | --- |
| POINT_SCALAR_REQUIRED / POINT_EVERY_RESULT_REQUIRED | 改选一个标量，使用逐次策略 |
| OUTPUT_COMPARE_FIELDS / OUTPUT_PERIOD_CONFIG | 变化选择非空、不重复的已映射业务字段，周期指定正毫秒间隔 |
| OUTPUT_FORBIDDEN / OUTPUT_BINDING_MISMATCH | 停止装配，按空间重新核对目标权限及修订 |
| OUTPUT_SOURCE_MISMATCH / OUTPUT_FIELD_TYPE / OUTPUT_FIELD_UNIT / OUTPUT_TARGET_FIELDS | 回到原节点、端口和映射字段核对 |
| OUTPUT_ARRAY_UNSUPPORTED / OUTPUT_RATE_LIMIT | 规划阻断，检查目标能力和发布周期 |
| MEMBER_LIMIT / BYTE_LIMIT / RATE_LIMIT | 该分支整份阻断，记录状态，不截断、不沿用旧值，其他分支继续 |
| OUTPUT_INPUT_CONFLICT / OUTPUT_INTENT_MISMATCH / OUTPUT_STATE_MISMATCH | 终止该轮，核对原身份、包意图或恢复材料，禁止安装部分候选 |

校验、样例与限制见[离线验证记录](verify/README.md)。计算包、发布策略和分区调度的真实 Kafka 回读见[压差联跑记录](verify/joint/README.md)。
