# 区间用量汇总

`gewu.industrial.interval-report` 1.0.0 在同一 `in` 接收表计差值包 1.0.0 的 `interval-coverage-v1`，从同一 `out` 追加定稿和独立核对依据。每个节点选一种视图，按计量点分键。班次、生产日、自然日分别订阅原始区间。日报不引用班报金额。

在 `platform/` 下执行 `mvn -B -ntp -pl operator-examples/meter-shift -am verify`，由隔离包测试构建 `target/packages/gewu-interval-report-1.0.0.zip`。旧 `package-operators.py` 仍只构建原有五包，旧 `interval-aggregate` 0.1.0 的状态与截止规则不变。新旧状态不能混用。

## 发布和输入

- [配置 Schema](package/interval-report.schema.json) 闭集字段全部必填。默认示例使用 plant/workshop 第 1 版、reading、单向 IMPORT、kWh、line 第 3 版、SHIFT、TIMELY、延迟 0 毫秒。允许 EXPORT、PRODUCTION_DAY、NATURAL_DAY，等待上限 86400000 毫秒。拒绝净量、过程累计快照、推测交接值和不具备可靠截止的目标。
- 宿主鉴权并固定两份资源。计量范围与[表计差值](../measurement-change/README.md)共用 `EXTERNAL_RESOURCE/read` 快照。计量点必须属于所选方向、单位及有效期，倍率只在上游应用。按同一空间、范围、版本、方向、字段生成域。输入身份沿用上游域、点、起止生成规则。
- 日历使用 `CALENDAR/readCalendar`，按 calendarId 寻址。快照 description 的 published 为授权的 `MeteringResourceJsonCodec.writeCalendar` 正文对象，segments 为按交接顺序排列的 `writeSegment` 对象数组。宿主对精确 UTF-8 包装正文计算 contentDigest，并校验正文与公有值一致，见[组装样本](src/test/java/io/gewu/examples/metershift/ReportHost.java)。算子复核资源身份和计划摘要，用 CalendarSegment.verifyCoverage 校验版本、时区、边界、班次身份、段摘要和全覆盖。允许重复原件，冲突或缺段拒绝。本版一次绑定完整发布周期，运行中跨段沿用同一游标。在线追加未预载资源需另行完成宿主续接。到期后拒绝越界区间。
- 每键按严格连续的真实端点顺序提供 quantityInterval 和相应 coverageBoundary。不能把原父段与其子段同时投递。缺读数由上游提供可证明的整段或带原因的 UNKNOWN。间隔不能解释时停止推进。对于首期可能没有及时右端的表，宿主在期初投递等于日历起点的 coverageBoundary 以登记首个截止，不能等到截止后才初始化。无初始事件的键无法登记动作。
- 所需能力为 `KEYED_STATE_V1`、`PORT_DISCOVERY_V1`、`MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE.MAP`。按 TIMELY 有序交接，运行时钟动作按 CLOSE_INTERVAL 处理。截止为实际周期终点加一次延迟，宿主排空截止内接管的输入和派生区间后再投动作。不要用上游 W、区间发布时间、计算时间或发送时间替代接管顺序。上游与汇总间需保留原接管位置，迟到依据仍需送达核对分支。旧宿主静默丢弃迟到记录的路径不能直接使用。

## 结果与恢复

| 记录 | 读取规则 |
|---|---|
| periodFinal | 按 resultId、revision=1 取定稿。start/end、cutoff、coveredMillis、expectedMillis 和 gaps 使用毫秒，实际定稿回调时间为 eventTime。periodId、date、periodKind 取冻结日历，未排班 UNSCHEDULED 单列。检修计入实际班耗。自然日在日历首尾不完整时保留 OUTSIDE_CALENDAR。 |
| COMPLETE / PARTIAL / UNAVAILABLE | 只有完整覆盖才提供 totalQuantity。没有任何可归属时间时 knownQuantity 也为空。连续实测零耗计入覆盖。缺右端 MISSING_RIGHT_ENDPOINT 定稿时不假造将来量。 |
| intervalEvidence | 以视图内的 intervalId 定位整段及受影响的 periodIds。UNALLOCATED 只计一次，AFTER_CUTOFF 只归原周期核对，UNKNOWN 数量为空。定稿的 gaps 只保留交叠起止、原因和引用。晚于定稿才出现的依据由 periodIds 反查，不回写旧报。 |

核对限定在同域、同点、同单位、同日历版本和相同完整时间范围。明确未排班、各班已确认、唯一未分配和截止后确认四项互斥。存在未知时只核对已知部分。不同视图不能累计，跨报告范围的整笔也不能按时间比例截取。

受管状态采用 public-value-json 1。每键游标 4096 字节，保存定稿前沿、解释及封闭位置和最近 24 段身份与内容摘要。更早的重放必须由宿主按原位置查证，直接重投旧段按重叠拒绝。开放期合计共 12288 字节、16 期，单段最多跨 16 期，单期最多 48 个原段缺口引用，范围外和待右端单列。条数或字节先触限即拒绝候选，宿主须保留原批并限流。按期释放开放状态，续订唯一动作。输入位置、原始依据、游标、动作和代次、结果与交付责任由宿主原子提交，结果未知先冻结并查原批。

[验证记录与后续接线](verify/README.md) · [四组业务预期](../../docs/pump-samples/v2/README.md) · [跨期宿主样本](verify/WorkerReplay.java)

[同候选受管宿主联验](verify/joint.md)记录了双来源表计差值、班日报恢复、积分独立核对及原样交接迟到区间时的 LATE 限制。

[授权派生交接复测](verify/derived.md)记录了原批首次接管、跨班恢复、截止后差额与原始入口拒绝，列明内存验证和正式部署的边界。
