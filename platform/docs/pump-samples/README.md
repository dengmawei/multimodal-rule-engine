# 泵业务样本与独立预期 v1

[任务 #40](https://github.com/dengmawei/multimodal-rule-engine/issues/40) · [输入与时间脚本](../../build-support/local-integration/pump-samples/v1/) · [复算器](../../build-support/local-integration/pump_reference.py) · [反例测试](../../build-support/local-integration/test_pump_reference.py)

从 `platform` 目录运行，只需 Python 3.11 标准库。复算器先按输入独立计算，再逐行核对冻结表，无写回路径。全部案例相互隔离，均温的 G1 与压差的 G1 不共享成员。

```powershell
python -X utf8 build-support/local-integration/pump_reference.py
python -X utf8 -m unittest discover -s build-support/local-integration -p test_pump_reference.py -v
```

| 场景 | 输入 | 独立预期 |
| --- | --- | --- |
| 机组实时均温 | [原始报文、位置和绑定](../../build-verification/src/test/resources/group-temperature/v1/)及[动作表](../../build-support/local-integration/pump-samples/v1/temperature.json) | [读数年龄、状态和均温](v1/temperature.csv)及[目标和订阅明细](v1/effects.csv) |
| 同泵压差与双泵平均压差 | [两泵交错采样](../../build-support/local-integration/pump-samples/v1/pressure.csv) | [逐步计算表](v1/calculations.csv)的 pressure 段 |
| 泵负载率 | [实测功率](../../build-support/local-integration/pump-samples/v1/load.csv)及[额定功率](../../build-support/local-integration/pump-samples/v1/pumps.csv) | 同表 load 段 |
| 百泵机组平均压差 | [对象清单](../../build-support/local-integration/pump-samples/v1/pumps.csv)、[补绑与范围确认](../../build-support/local-integration/pump-samples/v1/scope.json)、[采样顺序](../../build-support/local-integration/pump-samples/v1/hundred.csv) | 同表 hundred 段 |

## 五笔均温，两种计数

使用原有位置别名及 `properties.de`。D1、D2 分别对应 P101、P102，按到达顺序各保留一份最近读数。以当前报文时间减成员时间，只有两者年龄均在 [0, 15000) ms 时才等权输出。下表的秒数相对首报，步骤含控制动作。

| 步 | 时间 s / 位置 | 动作或新读数 ℃ | 结果 ℃ |
| ---: | --- | --- | --- |
| 1 | 0 / 100 | D1 报 10 | 缺 D2 |
| 2–3 | 0 / 101 | D2 报 40，输出后加入 B | 第 1 笔 (10+40)/2 = 25 |
| 4–5 | 5 / 102 | D1 报 20，恢复订阅者确认后离线 | 第 2 笔 30 |
| 6–8 | 9 / 103 | D1 报 30，重读原位置，再加入 C | 第 3 笔 35，重读无新增 |
| 9–11 | 10 / 104 | D1 新位置报 30，首次订阅者加入，离线者恢复 | 第 4 笔 35，恢复时补第 3、4 笔 |
| 12 | 15 / 106 | D1 报 32 | D2 恰满 15000 ms，等待 |
| 13 | 16 / 107 | D2 报 42 | 第 5 笔 (32+42)/2 = 37 |

独立分支 `beforeExpiry` 从空状态读 100～103，再读 105。第 14.999 秒 D1 报 32，D2 的年龄 14999 ms，得到 (32+40)/2 = 36 ℃。此分支只核对计算，不计入主线。

| 计数对象 | 有效结果序号 | 次数 |
| --- | --- | ---: |
| 目标 A / B / C | 1～5 / 2～5 / 4～5 | 5 / 4 / 2 |
| 常驻 resident | 1～5 | 5 |
| 首次 first | 加入时从尾部开始，只收 5 | 1 |
| 恢复 restored | 离线前 1、2，按原游标补 3、4，再收 5 | 5 |

两类各 11 次。目标按生效次数计，订阅按每位订阅者实际消费的不同结果计。恢复补读不重新交付目标。结果序号与原位置一起对账，同值的 103 和 104 不能合并。启用时机、断线点和首次起点是本样本的时间安排。

## 压差和负载率

CSV 文件行序是到达顺序，`position` 是案例内的原始位置别名，允许跳号。`timeMs` 是相对采样时间。相同位置原文重读记 REPLAY，内容变化报错。新位置的时间小于**同一点**最近时间记 LATE，保留新读数。同值新位置仍参与计算。以下单位、额定值和迟到处理是 v1 的测试约定。

- 同泵出口减入口。P001 入口 0.30 MPa 和 P002 出口 1.40 MPa 不能配对。P001 出口 1.00 到达才得 0.70，重读无新增。P002 入口 0.52 后得 0.88。两泵等权均值 (0.70+0.88)/2 = 0.79 MPa。
- P001 出口在 200 ms 已报 1.00，随后到达的 150 ms 旧值 1.30 不覆盖。400 ms 新报 1.00 再得 0.79。P002 出口变为 1.50 后，均值变为 (0.70+0.98)/2 = 0.84 MPa。
- 负载率按实测有功功率 / 同泵额定功率 × 100% 计算。P001 额定 100 kW，前三笔有效功率 80、50、80 kW 对应 80%、50%、80%。重读位置 2 和迟到位置 3 不输出。位置 5 再报 80 仍得 80%。P002 额定 200 kW，实测 100 kW 得 50%。额定值非正拒绝计算。

## 百泵范围与缺员恢复

1. 清单中 P061 缺出口。P062 只直报压差，始终不参与进出口配对。初始 98 台成对加 1 个入口，共 197 个生产绑定。先补 P061 的 D061.outlet，再显式确认 P001～P061、P063～P100 共 99 台，生产绑定 99 × 2 = 198。直报和功率点都不计入这 198 个。只补绑未确认范围不能重放。
2. 消费侧 G1 为 P001～P060，G2 为 P061～P100，范围端点均包含。每台只占一个席位，按组独立等齐。奇数泵贡献 0.70，偶数泵贡献 0.88（含直报）。位置 120 首次满足 60/60，(30 × 0.70 + 30 × 0.88)/60 = 0.79 MPa。
3. 已补绑的 P061 在位置 121 只收到入口 0.81。P063～P100 贡献 38 份，位置 201 的 P062 直报使 G2 达到 39/40，重读仍等待。位置 202 的 P061 出口 1.51 补齐，(20 × 0.70 + 20 × 0.88)/40 = 0.79 MPa。位置 203 的 P062 同值新报再得 0.79。删去位置 202 时，203 仍只能到 39/40。

## 独立复核与交接

2026-12-22，Windows x64 10.0.26300，Python 3.11.9。基线 [f8b88ca](https://github.com/dengmawei/multimodal-rule-engine/commit/f8b88ca4d24b6422a7df4e4a982179e6a0da4b84)，样本和程序 [66cc704](https://github.com/dengmawei/multimodal-rule-engine/commit/66cc7048532465c283fb111c8b20fafc557a9ec2)。冻结表按上述手算和奇偶泵规则展开，未调用引擎或读取其输出。

| 检查 | 结果及差异 |
| --- | --- |
| 文首两条命令 | 均温 13 行、交付及订阅 22 行、压差和负载 216 行，逐行差异 0。专项测试 12/12 通过 |
| 反例 | 串绑、重复成员、范围错选、重读变值、漏发、多发和同值替换均被检出。额外用临时副本把 A 第 4 笔的 104 换成 103，程序在 effects.csv 第 12 行退出，退出码 1 |
| 联调目录离线回归 | 系统 Python 初次缺少 PyMySQL 等依赖，4 个旧模块导入失败。按下列步骤在隔离环境重跑，含上述专项共 35/35 通过 |

```powershell
python -m venv target/pump-tests
$python = ".\target\pump-tests\Scripts\python.exe"
& $python -m pip install -r build-support/local-integration/requirements.txt
& $python -X utf8 -m unittest discover -s build-support/local-integration -p 'test_*.py'
```

后续可在文首第一条命令后追加 `--observed <目录>`，对照实测导出的三张同名 UTF-8 CSV。按上表字段、数值格式和动作步归一化，同一步内按样本收件人顺序排列，保留每个收件人的原始顺序与所有重复项。无输出的栏位留空。MISSING 表示输入不齐，WAIT 表示已有单泵压差但组内仍缺员。对照逐行严格匹配，缺文件或差异均非零退出。临时副本只验证核对入口。

C37、C38 可复用原始位置和对象范围，C59 可按三张表逐笔核实，FE01 可展示缺绑、直报、等待和恢复。范围仅含样本、离线脚本和文档。未运行 Maven 全量构建，未验证真实服务、消息与持久化、订阅恢复、浏览器或代理。后续联调需另存观测和差异，连接失败记为阻塞，不能据此判定业务通过。
