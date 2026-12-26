# 计量范围与生产日历资源 v1

[议题 #137](https://github.com/dengmawei/multimodal-rule-engine/issues/137) 的本地验证记录。2026-12-27 在 Windows 11 amd64、Temurin 17.0.19、Maven 3.9.10 上运行。平台版本 0.1.0-SNAPSHOT。分支 `dengmawei/m3-c75-metering-calendar`，启动时工作区干净，HEAD 和远端 main 都是 `b47cce482b49eadcbe24c424d58d5258161fde8d`。代码和样本提交 `4a6adcca8c7dbaf5356e57a1126564070a8e109a`。本记录独立提交，可用 `git log -1 --format=%H -- platform/contract-json/src/test/resources/metering-calendar/v1/README.md` 在仓库根目录定位。

## 样本读法

本目录全部输入为合成数据。生产资源使用 `MeteringResourceJsonCodec`，格式版本为整数 1，资源版本、倍率和实际毫秒为精确字符串。宿主传入期望引用和本次 `ReadScope`，授权不从正文读取。所有时间区间左闭右开。

| 输入 | 用法 |
| --- | --- |
| [scope.json](scope.json)、[scope-errors.json](scope-errors.json) | 车间计量范围版本 1。按反例的 selected 顺序调用 columns 和 requireAdditive，target 是独立声明的互斥对象集合，使用整个有效区间。exhaustive 为假时无法证明完整覆盖。SOURCE 已处理倍率，RULE 由规则处理一次。 |
| [inherited.json](inherited.json)、[specified.json](specified.json) | lineA 资产继承版本 3，energy 规则指定版本 4。两个绑定各自读取 [calendar-v3.json](calendar-v3.json) 和 [calendar-v4.json](calendar-v4.json)。生产日期以开班日标注。replacement 为真表示当日全量替换。 |
| [calendar-errors.json](calendar-errors.json)、[access-errors.json](access-errors.json) | 前者每次在全新版本 4 样本上按 JSON Pointer 替换一个值。后者以版本 3 为期望，spaceId 与 readable 构造宿主读取范围，body 指向同名 JSON，null 表示精确查找无记录。核对 code 与 pointer。 |
| [time-zones.json](time-zones.json) | 对每个墙钟时刻调用 ProductionCalendar.boundary。指定偏移后核对 UTC 时刻，非法输入核对错误位置。发布后班次以绝对毫秒为准。 |
| [part0.json](part0.json)、[part1.json](part1.json)、[part2.json](part2.json) | 与版本 3 的 3 个生产日逐班对照。每段内容摘要沿用 FixedCalendar.contentDigest，绑定时区、周期 ID 与实际边界。另核对版本、段号和覆盖起止。 |
| [segment-errors.json](segment-errors.json) | 按 segments 顺序读入，若有 replaceLast，仅替换末段指定的版本或段号。每段原件摘要均合法，再用 CalendarSegment.verifyCoverage 对照发布版。缺末段指向下一应到位置。 |
| [legacy.json](legacy.json) | 由 PublicValueJsonCodec 按原类型解码后调用 FixedCalendar.read。仅保留原时区、周期 ID 和绝对边界。生产日切、继承来源和发布版待补，历史空档不能推断为未排班。 |

## 复跑与结果

在 `platform/` 执行 `mvn -pl contracts,contract-json -am verify`。逐项结果由 contracts 的 CalendarSegmentTest、MeteringScopeTest、FixedCalendarTest 及 contract-json 的 MeteringResourceJsonCodecTest、IntervalCoverageWireTest 断言。测试报告在各模块的 `target/surefire-reports/`。

| 核验项 | 预期与实得 |
| --- | --- |
| 跨夜、例外和到期 | 上海 1 月 18 日 02:00 命中 17 日夜班，自然日为 18 日。08:00 仅进入 18 日白班。版本 3 的 12/12 小时保持不变，版本 4 的 13/11 小时在 21:00 连续交班。19 日 20:00 未排班单列，检修保留在原班。20 日 08:00 起班次、生产日无依据，仅依赖时区的自然日仍可查。 |
| 空档与歧义 | 未说明空档、重叠、缺尾例外和检修越界均定位到字段。纽约 3 月 8 日 02:30 不存在，11 月 1 日 01:30 的两个合法偏移对应 05:30Z、06:30Z。当天分别为 23 和 25 小时。相邻日交接用不同偏移产生的一小时空档被拒绝。 |
| 完整周期分段 | 非闰年 1,095 班逐项相等。重复载入同段幂等，1,024 合法，1,025 拒绝。缺段、重叠、混版、同号异文、时区变化、改周期 ID 及截断完整班次均在交界或具体周期拒绝。 |
| 总量与核对 | 总表 M01 单选覆盖 A/B/C，两个分表 M11、M12 可覆盖 A/B。重复表、总分表混加、范围重叠或未知、异向、异单位及目标不全均拒绝作为总量，分列保留输入次序。间接包含可识别，环路、无效倍率被拒绝。 |
| 换版与授权 | 18 日 08:00 对班次和生产日是共同边界，自然日仍开放。19:00 三种视图的新旧周期均受影响，20:00 仅检查班次时新版白班仍开放。按精确版本查无、撤权、跨空间和返回错误版本分别拒绝。带写权的附加字段拒绝。 |
| 历史兼容 | 原件与 part0 的周期及摘要完全一致，开班、夜班、午夜后、日切前一毫秒结果一致，终点不计入旧段。原 FixedCalendarTest 2 项及历史间隔 IntervalCoverageWireTest 4 项全部通过。 |

首次执行 95 项中 1 项失败，检修越界的实际位置为 `/maintenance/0`，预期 `/maintenance/0/startMillis`。修正契约后按起止分别定位，原断言通过。追加共享反例和计量图测试后，代码提交复测 BUILD SUCCESS，contracts 24、operator-sdk 15、contract-json 60，共 99 项，失败、错误、跳过均为 0，耗时 14.303 秒。

### 独立全年样本

CalendarSegmentTest.annual 使用 plant 空间、annual 日历版本 7，2026 年上海每日 08:00 起三班。独立预期从 UTC 毫秒 1767225600000 起，序号 i 从 0 到 1094，每班 28800000 毫秒。周期 ID 为 2026-01-01 加 floor(i/3) 天的 ISO 日期、点号和 i 对 3 的余数。按 FixedCalendar 的 UTF-8 规范从独立公式计算摘要并在测试中核对。

| 段号 | 天数与班数 | 覆盖区间 | SHA-256 |
| --- | --- | --- | --- |
| spring | 300 天 900 班 | [1767225600000, 1793145600000) | `0e2a9d1ad9df155eae92b414a6999165a11e9a4d3b9a7251c822ccf250333b91` |
| winter | 65 天 195 班 | [1793145600000, 1798761600000) | `0f46cd3223b4ca088e1e21886018a5a8b43cab06cb00073b820d14baee6e4138` |

## 工作台只读对照与待联调项

只读核对 C76 提交 `f252eafc7d307dc321c5be473e70531df4f7003e` 下 [workbench/index.json](https://github.com/dengmawei/multimodal-rule-engine/blob/f252eafc7d307dc321c5be473e70531df4f7003e/platform/contract-json/src/test/resources/workbench/index.json)、同目录 README.md 及索引引用的 calendar、calendar_version_missing、access_denied。工作台样本 2.0.0 和本目录 v1 各用独立格式。

| 工作台投影 | 资源侧语义与缺口 |
| --- | --- |
| data.calendar.spaceId、resourceId、publishedVersion | 对应 ref.spaceId、resourceId、version，kind 为 PRODUCTION_CALENDAR。工作台 demo/shifts/5 仅作字段对照。本目录用 plant/line/3 和 4，两个样本集不共享实际资源。图修订与资源版本独立。 |
| origin | 对应 Binding.source，枚举 ASSET_INHERITED 和 RULE_SPECIFIED 相同。工作台没有 sourceId，资产侧须保留实际来源。data.asset 为业务资产，不能据此推断计量覆盖。普通时间窗可不绑定日历。 |
| CALENDAR_VERSION_MISSING | 精确查无时资源侧定位 /ref/version。工作台对应 /calendar/publishedVersion，动作 SELECT_CALENDAR。禁止回退最新。字段缺失为格式错误，收到非期望版本另报 RESOURCE_VERSION_MISMATCH。 |
| ACCESS_DENIED | 宿主当前授权失败或跨空间分别报 SCOPE_DENIED、SPACE_MISMATCH。服务对外应统一拒绝访问，清除 location、lookupRef 和受限状态。引用不能授权。 |

仅验证本地 Java 契约与向量，未执行生产迁移、浏览器、代理、实服务或真实持久化。C80 尚需验证授权、查版、存储、持有、续段和影响提示，FE18、C88、FE23 尚需使用同一候选联调，C95 负责用量分配和汇总。未写入主线，集成候选和合入后的主线均需复测受影响范围。
