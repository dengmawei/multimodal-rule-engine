# 功率时间积分

`gewu.industrial.power-integral` 1.0.0，Java 17。一个 `in` 和一个 `out`。在 platform 目录执行 `mvn -B -ntp -pl operator-examples/power-integral -am verify`，测试阶段从当轮编译结果生成 target/packages/gewu-power-integral-1.0.0.zip。跳过测试不产生 ZIP。参见[复跑与证据](verify/README.md)。

## 输入与配置

按 [PowerPlanner.input()](src/main/java/io/gewu/examples/power/PowerPlanner.java) 映射单键瞬时读数，与既有 instantReading-v1 对齐。业务键为设备，field 在该设备内唯一指向一个功率点。只接受 APPEND，eventTime 是原实测毫秒，value 为可空 decimal(30,6) kW，质量 GOOD 或 BAD。sampleId 是原始实测身份，重放保留原时间与身份。measured=false 的补齐、关联刷新及其他字段不更新功率。坏点或空值立刻截断前值。真实同值新报可续期，同刻相同输入只计一次，同刻冲突在下次实测前保持失效。正反向值来自已折算至 kW 的来源，不再叠乘倍率。

[配置 Schema](package/power-integral.schema.json) 由包服务规范化，示例可直接用于 P101 半小时样本。

```json
{"field":"power","direction":"IMPORT","periodMillis":1800000,"offsetMillis":0,"validForMillis":900000}
```

- direction 必填，无默认。IMPORT 取电、EXPORT 送电分别要求非负功率，负实测导致本批失败。NET 允许带符号净功率，始终发 netPowerIntegral，不能连接非负区间汇总。单向发 powerIntegral。两种均为统计终值，不是逐笔表计区间。来源方向、字段归属和计量主路径需在接线时核验。相同范围、方向和周期只选择一条主路径，其他路径仅供比对。
- field 默认 power。periodMillis 与 validForMillis 分别控制固定窗口和原采样有效期，各为 1 至 86400000 的整数，默认 1800000、900000。offsetMillis 为相对 Unix 纪元的对齐偏移，默认 0，范围为 [0, periodMillis)。无日历切换。窗口边界按整数毫秒计算，超出可表示范围拒绝。
- 按 [受管时间约定](../../operator-sdk/managed-callbacks.md) 使用 KEYED_STATE_V1、PORT_DISCOVERY_V1、MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE。绑定 Worker STRICT、ORDERED、可信事件进度，入口 validForMillis 和包配置应一致。重排由入口和时间宿主负责。单槽 advance-integral 使用 EVENT_TIME、CLOSE_INTERVAL，相同毫秒先结算旧段。W 到窗尾可发终值，新值留待 W 严格越过该时刻。已封闭输入不重开，直接投递未重排的回调会拒绝逆序或未结窗跳跃。

## 四点原报接线

同模块构建独立包 `gewu.industrial.power-reading` 1.0.0，配置为 `{}`。它与积分包共用 `PowerPlanner.input()`，图为 `source.out → integral.in`。入口权限、资产选择、可信进度和来源承诺均由宿主持有。积分端按取电配置，分钟样例为

```json
{"field":"power","direction":"IMPORT","periodMillis":60000,"offsetMillis":0,"validForMillis":15000}
```

1. 来源方先核权并校验 v2 多角色资产快照。单流采用 v1 设备属性报文，四个 FLOAT64 点分别为两压力、温度和瞬时功率。同一成员的四个角色须来自同一采集设备。按 `power` 角色取 kW 字段，允许外部属性名为 `kw`。设备业务键来自资产绑定。
2. 由受信宿主构造 `PowerSource`。仅当来源明确保证全流均为合格实测时选择 `MEASURED_GOOD`，此时报文只能包含声明的四点。选择 `PER_REPORT` 时，`properties` 还须提供功率元数据 `measured`（布尔）和 `quality`（GOOD 或 BAD）。不从其他点推断标志，两种声明不可混用。缺点、元数据缺失或冲突时拒绝原报。实测坏点截断，非实测不续期。
3. 以 `PowerSource.connector()` 冻结快照摘要和来源承诺，使用精确包解析回执、已授权快照与目标能力执行 `PowerPlan.power` 和 `PowerPlan.compile`。订阅取 `PowerSource.branches`，目前限单个物理来源分区。每台设备单独推进 STRICT / VERIFIED_MARKER，分支有效期来自积分配置。
4. Worker 经 `PassiveOperatorLoader` 取材，`EventPackages.powerHost` 复核命令、分区和订阅后绑定受管宿主。分钟通道由 `PowerIngress` 按原位置和逐设备凭据重建接管前缀。宿主按原报恢复采样组、触发身份和来源，以 CLOSE_INTERVAL 先结旧窗。返回值须随分区原批提交。

[双来源功能回归](verify/minute-power.md)记录独立输入与预期。[正式发布与控制签发](verify/minute-power-publication.md)说明原图和预留条件。具备独立授权、可信进度和持久日志时，固定会话可[推进和查证分钟功率原批](verify/minute-power-channel.md)。原审计终点只证明计算提交，始终零外发。新修订可[显式绑定 HTTP 回执目标](verify/power-http-terminal.md)，另行核验[实际交付与原尝试查证](verify/minute-power-http.md)。

## 计算和交接

前值只覆盖原采样到下一次接替、明确失效、到期三者最早处的半开区间。每次推进只累计未计部分与本窗的有效交集。area 是十进制 (38,6) 的 kW×ms，除以 3600000 后按 HALF_UP 一次舍入到 (30,6) kWh，溢出拒绝。真实零增加覆盖。跨窗只继承仍有效的前值和原截止。无依据的空闲键在当前窗结束后释放，不为完全静默的后续窗口制造输出。

- 仅发追加终值，eventTime=end。按节点、设备、field、direction、[start,end) 定位，sampleId、sampleTime 和 validUntil 表示最后一次依据及其截止。coveredMillis 和 missingMillis 是有效与未覆盖毫秒数。confirmed 是已确认量，零覆盖时部分和为 0。full 仅全覆盖时有值。缺口质量 UNKNOWN，reason 记录首个原因 NO_BASELINE、BAD_SAMPLE、CONFLICT 或 EXPIRED。全覆盖质量 GOOD，reason 为空。
- 每键一格 2048 字节 public-value-json v1，保存原前值、有效截止、已计边界、面积和覆盖。预约较早的到期或窗尾，动作依原业务时间续订。确认提交前不可发布。故障恢复核对包、配置、分支、键、状态格式、源位置、进度和动作代次，输出责任与上述材料随原批提交。提交结果未知应冻结原批并查证。已释放历史身份的跨批去重、原报冲突和来源授权由宿主负责。
