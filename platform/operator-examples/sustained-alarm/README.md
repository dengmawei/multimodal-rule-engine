# 持续告警与自动恢复

包 `sustained-alarm` 1.0.0，类型 `alarm.sustained`。[配置样本](package/example.json) · [Schema](package/schema.json) · [中断预期](package/timeline.csv) · [验证记录](verification.md)

在 `platform/` 执行 `mvn -B -ntp -pl operator-examples/sustained-alarm -am verify`。测试从本轮编译结果生成 `target/packages/sustained-alarm-1.0.0.zip` 和同名 `.digest`。生产只依赖 SDK 与契约。包内沿用校验桥，页面配置和运行查证由工作台提供。

## 接线和判定

一个节点维护一个定义，按宿主绑定的业务键独立读写。将 [具名判断](../condition-routing/README.md) 的 `out` 接到唯一的 `in`。要求单一记录类型、毫秒事件时间、完整变化和失效信息。支持 APPEND 或以 groupId 为结果键的完整非删除 UPSERT。修订必须按对象严格递增，结果键必须等于对象键。分流旁路、周期快照、撤回、删除或混合模式不能替代完整流。

- `kind` 对应上游记录类型。`trigger` 和可选的 `recovery` 引用具名判断，每项需要 `condition_<id>` 和 `reason_<id>`。两项要在判断包中按 `exclusive` 声明互斥，由判断包核对可证明的静态重叠。告警端拒绝同名，并独立检查双真。省略 recovery 表示触发明确为 FALSE 才恢复。UNKNOWN 不取反为真。
- `triggerSeconds`、`recoverySeconds` 必填，分别为 0 至 2147483647 的整数秒。零秒在合格输入上立即执行。仅检查当前方向的数据要求。独立恢复模式中，触发和恢复均假会打断未满计时。
- `evidence=INTERVAL` 要求上游每次提供共同可证明的 TIMESTAMP 有效截止 `validUntil`，区间左闭右开。缺值或已过期使判断未知。若各项时效不同，上游必须在最早变化时重新给出完整判断。截止不能按消息到达时间续算。
- `members` 默认 STABLE。区间模式需要 STRING 字段 `membersVersion`，上游须按实际参与标识集合给出稳定、可校验的版本。刷新读数不改变版本，人数相同也可能换员。空值或空白视为未知。DYNAMIC 须显式选择，仅适用于业务允许动态均值且输入变化完整时。SINGLE 用于独立对象，机组键禁止选择。
- `evidence=POINT` 或 FINAL_WINDOW 只允许双零秒。后者要求按窗序且不可变的 APPEND，`windowStart` 和 `windowEnd` 为 TIMESTAMP，事件时间等于窗尾，`windowRevision` 为字符串，`windowFinal` 为布尔值。过程版不改变状态，重复同窗不同终版拒绝。上游须证明终版完整性，宿主负责先后顺序。
- `definitionId`、`definitionVersion`、`ruleVersion` 是冻结的标识，禁止复用同一版本表示不同判断语义。阈值、单位、参与要求等上游语义改变时同步提升定义版本。兼容的规则换版可沿用原工作集。宿主仍须核对状态格式、原包、动作和输入位置。

## 状态转换

`alarmStatus` 为每键独立的保留型 VALUE，public-value-json 版本 1，上限 8192 字节。授权查询从已提交的工作集直接读取 `active`、`phase`、`trigger`、`recovery`、`reason`、`episodeId`、`conditionSince`、`triggeredAt`、`validUntil`、`nextDue` 和判断依据。没有候选时省略起点，没有活动告警时省略实例编号。缺失恢复材料须阻断接管。期末开启数按有效状态统计，不能从周期事件差额推断。

| 原状态 | 新依据或到期 | 结果 | 追加事件 |
| --- | --- | --- | --- |
| INACTIVE | 触发真 | TRIGGERING，从本次生效时刻计时 | 零秒直接转 ACTIVE 并触发 |
| TRIGGERING | 继续真 | 更新有效期，保留起点，满时长转 ACTIVE | 满时长一次 TRIGGERED |
| TRIGGERING | 假或未知 | 清候选，回 INACTIVE | 无 |
| ACTIVE | 恢复假或未知 | 保持开启和原编号 | 无 |
| ACTIVE | 恢复真 | RECOVERING，开关仍为真 | 零秒直接转 INACTIVE 并恢复 |
| RECOVERING | 继续真 | 保留起点，满时长转 INACTIVE | 原实例一次 RECOVERED |
| RECOVERING | 假或未知 | 清恢复候选，回 ACTIVE | 无 |
| 任意 | 双真 | 保持开关，清候选，报告 ALARM_CONFLICT | 无 |
| 计时中 | STABLE 换员 | 保留开关，按新集合重新验证 | 不因换员生成恢复 |
| 已开启 | 不兼容版本申请复用 | ALARM_ACTIVE_VERSION_BLOCKED，旧版继续至自然恢复 | 不伪造恢复 |

其他不兼容工作集返回 ALARM_HANDOVER_REQUIRED。宿主确认交接、处理旧动作和未决责任后才能另建起点。紧急撤权由宿主停算并保留已确认状态。禁止用当前采样填补停算区间。

## 时钟、身份与提交

`policy=STRICT` 选择 MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE，等待可信事件进度。TIMELY 选择 MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE，需可靠截止。目标必须另有 KEYED_STATE_V1、PORT_DISCOVERY_V1 和整批恢复能力。按 [Worker 时间契约](../../docs/worker-time/verification.md) 使用 ORDERED，动作槽 `alarmBoundary` 绑定 CLOSE_INTERVAL。一个键只登记最近的持续到期或证据截止，取消、代次校验及同键串行归宿主。

时刻 T 先结算已满区间，再失效并处理接替。失效后只在恰好 T 的首个接替、方向仍成立且成员符合时使用边界起点 `boundarySince`。更晚输入从头计算。进度 W = T 能结算旧区间，W > T 后才能处理 T 处全部输入。旧证据重投不续期，原位置去重和同刻独立事件的稳定顺序归入口。已结算前的变化不改历史。

唯一 `out` 逐条追加 `alarm-event`。对象在 entityKey，业务时刻为 effectiveTime。episodeId 由稳定运行范围、节点、键域、对象、定义和开启依据确定。eventId 按实例与转换方向确定。事件携带版本、判断名、连续起点、首次开启时刻、最近依据身份及时间、计时策略，窗口另带原窗口信息。宿主另行分配传输身份，消费方按业务 eventId 去重。计数只取 TRIGGERED。每个目标应保留全部转换并按对象与定义有序交付。

状态、动作代次、位置和输出责任由宿主同批提交。失败丢弃批候选，结果未知按原批查证。告警状态独立于交付回执，包不访问外部存储。
