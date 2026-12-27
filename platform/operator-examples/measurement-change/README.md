# 时序变化与表计差值

本模块交付两个独立的 Java 17 包，每包一个 `in`、一个 `out`。在 `platform/` 执行下列命令。测试阶段从本轮编译的类按白名单生成 `target/packages/` 内两个 ZIP，再用真实校验子进程规划。同一份 JAR 通过隔离类加载器执行 SDK 回调。跳过测试不会生成包。

```powershell
mvn -B -ntp -pl operator-examples/measurement-change -am verify
```

| 类型与版本 | 配置及说明 | 业务输出 |
|---|---|---|
| `gewu.industrial.time-change` 1.0.0 | [时序配置](package/time-change.schema.json)，最大可比间隔示例 120000 ms | `timeChange`，含原值、两端时间和身份、实际间隔、带符号差值、每分钟变化速率和不可用原因。℃ 对应 K 和 K/min，其他单位保持原尺度 |
| `gewu.industrial.meter-delta` 1.0.0 | [表计配置](package/meter-delta.schema.json)，示例 1800000 ms，默认来源成对举证，不假设回绕 | [interval-coverage-v1](../../contracts/src/main/java/io/gewu/platform/contracts/IntervalCoverageContract.java)，每段先出 quantityInterval，再出 coverageBoundary |

## 接入及重放

- 上游映射按 [Measurements.input](src/main/java/io/gewu/examples/change/Measurements.java) 提供精确事件契约。设备键为字符串，表计使用实际计量点 ID。每个节点选择一个 field，普通读数使用 instantReading 和 INSTANT，累计表底使用 counterReading 和 COUNTER。value 为可空 decimal(30,6)，单位在字段契约中固定。原采样时刻放在毫秒精度 eventTime。sampleId 是原始实测身份，重投保留原时刻和身份。measured=false 表示沿用、关联刷新等非实测，直接忽略。BAD 或缺值使该时刻失效。输入输出仅允许 APPEND。周期快照及其修订应走按结果覆盖链路，不允许改成实测追加。
- 开放时刻允许重排。同一时刻重放相同输入只保留一次，不同依据保守记冲突。已持有的样本身份改时刻则拒绝。历史去重依赖上游保留原时间，宿主需核对来源身份和原文冲突。W 等于 T 时仍接纳 T。唯一事件定时槽在最早 T+1 到期，结算后续订下一笔。输出 eventTime 为到期时间，区间右端仍为 T。已发布的 W 之前或已解释的时刻不重开。输入进度、状态、动作代次与载荷、输出须由宿主原子提交，结果未知先查原批。
- [受管组合](../../operator-sdk/managed-callbacks.md) 使用 `KEYED_STATE_V1`、`PORT_DISCOVERY_V1` 和 `MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE.MAP`。单键保留 lastExplained 一格 2048 字节，pending 最多 32 项共 14336 字节。任一上限先到即拒绝写入，不能淘汰未解释的样本。公有值状态格式 1。接管必须核实原包、配置、计量资源及摘要、键与进度。不要跨版本直接沿用旧基准。
- 时序首笔仅报告 BASELINE。表计首笔只建立边界，缺右端不发零、不外推、不依工作时钟推进。坏点或冲突的两侧均未知，后续合格实测重建。间隔超限的一段未知。异常回落不采用可疑低值作为下一段基准。两次真实同值可为已知零。速率最后按 HALF_UP 保留 6 位，计量差值和倍率结果必须可精确表示，精度不足、溢出拒绝本批。

## 计量范围与证据

由宿主鉴权并冻结 [MeteringScope v1](../../contract-json/src/test/resources/metering-calendar/v1/scope.json)。约定以 `EXTERNAL_RESOURCE` 提供按 scopeId 寻址并可 read 的 ResourceSnapshot，description 取已核验的 `MeteringResourceJsonCodec.writeScope` 正文经 ConfigurationJsonCodec 转为的公有值，contentDigest 使用该规范正文的 UTF-8 摘要。宿主独立核验授权、来源、原文摘要并持有精确版本。包按 spaceId、scopeId、scopeVersion 复核，要求原始时刻落在适用半开范围内。按 direction、unit、multiplierOwner 选择点，域外键拒绝。仅允许 IMPORT 或 EXPORT。倍率仅取资源，SOURCE 已处理，RULE 在原始尺度减法和回绕之后乘一次。

| counterReading 附加字段 | 约定 |
|---|---|
| generation | 计量代次。换表或复位必须更换。SOURCE_PAIR 必需。DECLARED_NO_WRAP 可为空，使用该模式须有业务侧同代次、间隔内无回绕、换表单独标识的保证 |
| previousSample、rollovers | SOURCE_PAIR 要求右端指向左端 sampleId，次数只描述这对读数。0 或 1 合法，1 要求正模数，表底在 [0, 模数) 内。DECLARED_NO_WRAP 可省略依据值，显式相反证据导致未知 |
| oldTerminal | 完整交接时与新表初值同刻，须指明前一笔，回绕依据作用于旧表最后一段。换代无可信终值则 MISSING_TERMINAL，保留新初值作下一段基准 |

附加字段都要出现，无依据用显式 null。无回绕模数填字符串 NONE。入口不得只靠数值上涨推断连续性。非负已知量和显式未知都推进解释边界，未知量为空。覆盖域为 meter- 加空间、范围、版本、方向、字段按 LF 连接的 UTF-8 SHA-256 小写十六进制。区间身份为 interval- 加覆盖域、计量点、左右毫秒同法计算的摘要。下游按点和覆盖域核对前缀，跨班分配、日报与部分量发布由独立汇总节点负责。原始两端证据留在输入与受管状态中，v1 输出不额外插入字段。

[原始区间预期](verify/raw-intervals.csv) · [验证与接线记录](verify/README.md)
