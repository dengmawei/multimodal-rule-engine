# 五场景离线样本 v2

[输入目录](../../../build-support/local-integration/pump-samples/v2/) · [资产快照](../../../build-support/local-integration/pump-samples/v2/assets.json) · [独立复算](../../../build-support/local-integration/pump-samples/v2/reference.py) · [专项测试](../../../build-support/local-integration/pump-samples/v2/test_reference_v2.py) · [验证记录](verification.md)

每个案例从空状态开始，期初已开启的告警单独声明。输入是脱敏构造的报文和逻辑时钟，CSV 按下列手算式与固定序列展开。复算器只读输入，另行按接管顺序计算，用冻结表逐列检查。没有引擎、算子、页面或服务依赖。更新输入、预期或口径需另建版本，说明变更原因并复测消费方，保留 v1、v2 的证据。

## 窗口联调入口

用 [unit-temperature-late-reading.json](../../../build-support/local-integration/pump-samples/v2/unit-temperature-late-reading.json) 与 [同名预期 CSV](unit-temperature-late-reading.csv)。按时对照为 [unit-temperature-on-time.json](../../../build-support/local-integration/pump-samples/v2/unit-temperature-on-time.json) 与 [预期 CSV](unit-temperature-on-time.csv)。两份输入共享 `assets.json`，D1 对应 P101，D2 对应 P102，同属 U01。下表为迟到案例的预期索引，均温区间为 [0,10) 秒。

| 接管秒 | 对象 / 指标 / result | 预期及依据 |
| ---: | --- | --- |
| 0、0、9 | U01 / realtime / s1、s2、t9 | D1 先到待齐，D2 到后 (10 + 40) / 2 = 25 ℃，随后 (30 + 40) / 2 = 35 ℃ |
| 10 | U01 / held / timely-10 | 定稿 26 ℃。D1 为 (10 × 9 + 30 × 1) / 10 = 12，D2 为 40，两泵等权 |
| 10、12 | U01 / held / complete-10 | WAIT，值为空。第 12 秒已收齐读数，仍缺可信进度 |
| 12 | P101 / current / t9，U01 / cutoff / timely-10 | t5 在采样后 7 秒接管，当前值仍为 30 ℃，及时定稿仍为 26 ℃ |
| 13 | U01 / held / complete-10 | 可信进度到 10。D1 为 (10 × 5 + 20 × 4 + 30 × 1) / 10 = 16，D2 为 40，定稿 28 ℃ |
| 13、14 | U01 / receipt / complete-10 | 定稿修订 1。A 已确认，B 的 B-1 已发送、回执未知。只读查证原 B-1 后确认，发送仍为一次 |

泵级 `held.reason` 中 `t5@5-9` 表示 t5 覆盖 [5,9)。每泵的样本平均见 `samples`。及时分支 D1 两个样本均值 20，完整分支三个样本均值也为 20，两者与 D2 等权都得 30 ℃。按时案例在第 5 秒就接管 20 ℃，实时均温依次 25、30、35 ℃，两种截止在第 10 秒先后到达，时长均温都为 28 ℃。前值有效 15 秒，两个成员都必须整窗有效。

## 复跑和逐笔对照

在 `platform` 下用 Python 3.11 标准库。默认对全部案例和两个入口分别复算。可用 `--case` 限定案例，`--source` 选 `local` 或 `external`。以下 PowerShell 命令将对照用的临时文件写到系统临时目录。最后一行可将文件路径换为联调方按相同表头导出的实得 CSV。

```powershell
$dir = 'build-support/local-integration/pump-samples/v2'
$case = 'unit-temperature-late-reading'
python -B -X utf8 "$dir/reference.py"
python -B -X utf8 -m unittest discover -s $dir -p test_reference_v2.py -v
python -B -X utf8 "$dir/reference.py" --case $case --source local --replay
python -B -X utf8 "$dir/reference.py" --case $case --source external --replay
$actual = New-TemporaryFile
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
python -B -X utf8 "$dir/reference.py" --case $case --source external --csv | Set-Content -Encoding utf8 $actual.FullName
python -B -X utf8 "$dir/reference.py" --case $case --actual $actual.FullName
```

`--replay` 输出单来源 JSONL，保留设备、位置和归一对象，供后续接入适配。时钟、回执与查证是脚本动作，不消耗报文位置。`--csv` 仅在冻结预期核对成功后输出计算明细。示例以复算明细走一遍外部文件读取路径，不能证明真实接口已返回相同数据。若不传 `--case`，`--actual` 需要所有案例合并的一份表。

### 输入与对照约定

- 以 `assets.json` 的日期、Asia/Shanghai 时区和各案例 `start` 为零点。时间均为相对整数秒，区间左闭右开。`order` 是该案例的动作全序。`sample` 为采样或事件生效秒，`at` 为相应分支的接管秒。共享报文在两个分支同时接管，各按自己的截止或进度结算。同秒严格按脚本先后执行。
- 两入口共用一次采样的 `id` 和 `fields`。每条报文分别列独立登记与外部只读快照的 [设备标识, 位置]。由各入口自己的绑定解析业务对象。真实来源身份在样本内由来源、案例流、分区和位置组成，仅在业务对照时消去入口差别。重读原位置须保持原文，告警事件重发则可来自新的位置。
- `deadline.end` 固定截止，`progress.through` 是可信进度，`coverage.end` 证明计量依据截至何处。`timer` 检查持续时间，`period` 触发周期目标，`expire` 推进最后读数失效。时钟按案例和 order 定位，采样时间和物理位置不适用。
- CSV 以 `case + object + metric + target` 分组，键内保留观察顺序，允许跨键交错。对照 version、时间、对象、指标、result、revision、区间、目标、值、单位、状态与理由全部列，首差退出 1。结果身份在案例、对象和指标内解释。即时结果引用输入 id，周期目标沿用原 id，计划秒见 at。窗口用分支与窗尾定位，等待进度时修订为 0，定稿修订为 1。其他观察为该样本的第一版。非区间项的 start/end 留空。
- `business` 表示业务观察，含过程状态。外发目标另列。WAIT 待齐，UNKNOWN 表示缺量或回执未决，REPLAY 与 UNCHANGED 不增加业务效果。目标回执未知时保留已经确定的业务值。计数零写 0，物理量用十进制计算，仅最终展示按 ROUND_HALF_UP 保留两位，空值不作零。

## 其他手算依据

| 案例与逐笔预期 | 手算 |
| --- | --- |
| [pressure](pressure.csv) | P101 入口与 P102 出口先分别等待。P101 补齐为 1.20 − 0.50 = 0.70 MPa，P102 为 1.40 − 0.52 = 0.88。P101 同报 s5 只出一次 0.70，原位置重读无新增，s6 同值再出一次。reason 为出口采样减入口采样 |
| [pressure-targets](pressure-targets.csv) | 沿用[固定目标输入](../../../operator-examples/result-output/verify/joint/README.md)的 (0,10] 秒口径。0 秒预热，1、3、4、6、8 秒依次 0.65、0.80、0.75、0.75、0.85 MPa。位置 5 重读不计。变化跳过第 6 秒，周期第 5、10 秒取第 4、8 秒的值。三个目标分别为 5、4、2 笔 |
| [alarm-interruption](alarm-interruption.csv) | 输入为 U01 已有有效依据的均温状态变化，持续至下次变化。高于 85 ℃ 满 60 秒触发，≤ 80 ℃ 满 30 秒恢复。0 起计，40 缺测清零，50 重计，100 更新不重置，110 触发。120 的 83 不足恢复，130 起计，150 缺测打断，170 重计，200 恢复。A1 只有 E1、E2 两个事件 |
| [hourly-events](hourly-events.csv) | 独立泵级事件。期初 A0。首小时 6 份输入中 E1 重发，5 个事件含 3 触发、2 恢复、2 台触发泵，期末 A2、A3。整点 E5 归后窗，后窗 1 触发、3 恢复、1 台触发泵。两小时独立去重 9 事件、2 台触发泵，1 + 4 − 5 = 0 |
| [half-hour](half-hour.csv) | 10:00 至 10:30 的表底差 5 + 15 + 7.5 = 27.5 kWh，功率积分 (60 × 5 + 90 × 10 + 30 × 15) / 60 = 27.5 kWh。主路径选表计，只入账一次。有效期缩短至 10 分钟后，末段只确认 5，总计 25 kWh，缺 300 秒，完整量为空 |
| [two-minutes](two-minutes.csv) | 双泵每 5 秒同报四点。[0,120) 内各 24 报，共 48 笔 0.70 MPa。第 0 秒首次齐备 90 ℃，第 75 秒先 (79 + 90) / 2 = 84.5，随后 79。两分钟时长均温分别为 90 和 (90 × 15 + 79 × 45) / 60 = 81.75 ℃。60 触发、105 恢复，期末 0。每泵每分钟 60 × 60 / 3600 = 1 kWh，共四笔 4 kWh。120 秒 s49、s50 单列，135 秒失效 |

### M01 三班与直接日报

冻结日历按零点、08:00、16:00、次日零点切分，每班在班末后 300 秒截止。相邻同表的实测区间有连续性依据。班次只入账截止前取得且完整归属本班的区间，日报独立从原始区间累加。下表单位为 kWh。

| 案例 | 三班已确认 | 分配差异 | 直接日报 |
| --- | --- | --- | --- |
| [shifts-normal](shifts-normal.csv) | 1006 − 920 = 86，1120 − 1006 = 114，1180 − 1120 = 60 | 已分配 260 | 1180 − 920 = 260 |
| [shifts-missing](shifts-missing.csv) | 80、100、60 | 已分配 240，07:50 至 08:10 已知 20，跨班只记一笔未分配 | 260 |
| [shifts-late](shifts-late.csv) | 80、114、60 | 已分配 254，一班 08:05 定稿。08:06 收到 08:00 的 1006，单列 1006 − 1000 = 6 | 260 |
| [shifts-replacement](shifts-replacement.csv) | 80、100、60 | 旧表终值缺失，20 分钟未知。新表按 20、120、180 计算，不能推定未分配量 | 已确认 240，完整量为空 |
