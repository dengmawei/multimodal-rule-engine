# 时序变化、表计差值验收记录 · #154

2026-12-27 北京时间。仓库 `dengmawei/multimodal-rule-engine`，独立分支 `m3-c88-meter-delta`。开工工作区干净，HEAD 与远端 main 同为 `888911ac3c5c64b27b13b48f67d3eb2b4fb34644`，无同名远端分支。代码和原始预期提交 `80a30d98c8c383cb2ff00393314e4d0c5c63d5f7`。本记录与精确 ZIP 为后续证据提交，可用 `git log -1 --format=%H -- platform/operator-examples/measurement-change/verify/README.md` 在仓库根目录查证。15:35 复核远端 main 已至 `7b6dc061432ad235b2d6dd41af00d2dd9921a860`，#194 对本模块、SDK 和前置契约无改动。未切换主线。尚无 #154 集成提交，待同候选联调后由协调端追加。

## 直接前置

GitHub CLI 核对 #154 开放，以下三项关闭。三份交付均用 `git merge-base --is-ancestor` 核对，返回 0。

| 交付 / main 合并 | 本次消费及复测 |
|---|---|
| #134 `72953a43767030b94e0ab96084cbfbb4c0735378` / #186 `84d4a2b8c82e83f4c6c3c4853bf9d627791eea4c` | [泵样本 v2](../../../build-support/local-integration/pump-samples/v2) 双来源原始报文、[手算 CSV](../../../docs/pump-samples/v2) 的 delta 行及独立校验程序 |
| #137 `1a705ee2d3f1ff368ccd0692a9dba85aef9233e7` / #185 `c75218560a7a68ae3469765221b0d6e754a5455c` | [计量范围 v1](../../../contract-json/src/test/resources/metering-calendar/v1/scope.json) 通过 ReadScope 与 MeteringResourceJsonCodec 读取后装配受控资源，复核 M01、原倍率和适用期 |
| #140 `fdbc947f7a45fd061f1464828842822595e33de0` / #190 `f05d052f527fe799f65860e6b61eaa3cc96ed526` | [受管回调](../../../operator-sdk/managed-callbacks.md)、子 JVM 规划、原发行包兼容探针 |

## 交付件

Windows 11 amd64，Temurin 17.0.19+10，Maven 3.9.10，Python 3.11.9。平台 0.1.0-SNAPSHOT，node-planning-v1，清单 1.1-candidate，后端 SDK / 前端桥 1，public-value-json 格式 1。沿用宿主兼容检查，无 Nacos、数据库、服务配置或旧包改动。父 POM 仅登记一个模块。[配置契约和接线](../README.md)。

| 交付原件 | 字节 | ZIP SHA-256 | backend/operator.jar SHA-256 |
|---|---:|---|---|
| [表计差值](gewu-meter-delta-1.0.0.zip) | 34087 | `1f242461c7d93dbdbbdbcf945e6ab5ba99fa2250315f901aaa70f85b7ab06f27` | `f5e9b25dd58e51e2dd452744e63823a3ff0f74ea15ba2f04a29c049528ea663e` |
| [时序变化](gewu-time-change-1.0.0.zip) | 25430 | `e8f3d022d2243df8937598d1a46b904d6eda20f68fee46b0bb0c3195d03fd4b6` | `a909d91861c11d3dff97a48280a3d80470d96f4dcf5c49c77dff572b6cd2c16d` |

[隔离包测试](../src/test/java/io/gewu/examples/change/ArchiveTest.java) 用 ZIP 原文及内部 JAR 的不同摘要，执行端口发现、节点解析、清单与目标组合复核。两个包均 OK，各自加载器不可见另一个算子。组合为 `MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE.MAP`，只给旧时钟、按键和 MAP 返回 MANAGED_COMBINATION_MISSING，无节点。快照 UPSERT 均返回 INPUT_EVENT_INCOMPATIBLE。静态校验器三包均通过，静态阶段推迟的能力未视为宿主授权。

## 独立预期和实得

C72 固定输入按样本起点换算相对毫秒，分别用 local / external 地址映射到 P101 或 M01。测试资源为 plant/workshop/1、IMPORT、kWh、SOURCE、原倍率 10，计量点与业务键相同。此处特设适用期覆盖相对时刻，另用 C75 原始绝对时间向量单测，不把两份时间轴混用。明确采用 DECLARED_NO_WRAP、间隔上限 86400000 ms、无模数。每笔在 W=T 重投，重建适配器和算子，从编码重新解出状态及载荷，W=T+1 结算后再投原笔。每段经 IntervalCoverageContract.read 和 Prefix 校验闭合顺序。独立手算表给出原始端点和用量，另[固定半小时身份与边界](raw-intervals.csv)，用独立 Python hashlib 按公开规则计算标识。

| 案例 | 预期原始段，单位 kWh | 实得，两来源逐笔相同 |
|---|---|---|
| half-hour | 5、15、7.5 | 5、15、7.5，合计 27.500000，closedThrough 为 300000、900000、1800000 ms，身份逐笔吻合 |
| shifts-normal | 80、6、14、100、60 | 80、6、14、100、60，合计 260 |
| shifts-missing | 80、20、100、60 | 跨界唯一区间 [28200,29400) 秒为 20，合计 260 |
| shifts-replacement | 80、未知、100、60 | 同段 MISSING_TERMINAL，quantity 为空，已确认 240 |
| shifts-late | 80、6、14、100、60 | 原始区间合计 260，未用班次截止提前封闭上游，未验证下游班报定稿 |

[回调反例](../src/test/java/io/gewu/examples/change/AdjacentTest.java) 直接调用 SDK。以下结果与各用例独立常量一致。

| 试验与预期 | 实得 |
|---|---|
| 60、63、66、65、65 ℃，间隔 30、90、60、10 秒 | 首笔 BASELINE，差值 3、3、−1、0 K，速率 6、2、−1、0 K/min。其他字段和沿用值不刷新基准，1500 ms 上升 3 得 120 K/min |
| 缺 10:15，比较 15 / 30 分钟上限 | 15 分钟为 5 后 GAP_EXCEEDED，30 分钟为 5 加 22.5。进度等于右端时均仅有 5 |
| 998→5，模数 1000、明确一次回绕、RULE 倍率 2.5 | 17.5。多次、前一笔不符、缺次数、越界分别为 UNSUPPORTED_ROLLOVERS、UNPROVEN_CONTINUITY、UNPROVEN_CONTINUITY、OUT_OF_RANGE |
| 旧表 998 到 999，新表 2 到 5 | 终值齐时 1、3，缺终值为未知、3。半小时换表例为 5、未知、7.5，已确认 12.5 |
| 1000→10→1001，随后同值、超限、坏值 | SUSPECT_DROP、REBUILD，无 991。真实同值为 0，超限后恢复差值 1，坏值两侧未知 |
| 乱序、同刻冲突、重开、旧值回插、等量独立段 | CONFLICT、REBUILD、1、1，迟到两笔无新增区间。挪动样本时刻、串键和第 33 笔待定输入拒绝 |
| 收到边界时注入回调失败 | 原帧重演两笔输出内容及身份完全一致，消费后旧动作失效。5、20、27.5、27.5 快照修订均被拒绝，无状态和输出 |
| 计量范围与精度 | 原向量 M01 的 100→101 只计 1，越界、跨空间、错版、资源摘要变化、方向 NET、倍率责任不符、错误单位或缺资源拒绝。0.000001 乘 0.1 精度不足抛错，无输出 |

## 复跑

在 `platform/` 的 PowerShell 执行。

```powershell
$dir = 'build-support/local-integration/pump-samples/v2'
python -B -X utf8 "$dir/reference.py"
python -B -X utf8 -m unittest discover -s $dir -p test_reference_v2.py -v
mvn -B -ntp -pl operator-examples/measurement-change -am verify
mvn -B -ntp -pl package-service,execution-plan,operator-examples/field-calculation,operator-examples/meter-shift -am verify
python -B -X utf8 operator-examples/meter-shift/package-operators.py
Push-Location plugin-verifier
java -cp "target/runtime/*;target/runtime/lib/*" src/test/resources/compatibility/LegacyRuntimeProbe.java
Pop-Location
Set-Location operator-examples/measurement-change
$report = Get-Item ../../package-service/target/surefire-reports/TEST-io.gewu.platform.packages.validation.StaticPackageValidatorTest.xml
[xml]$suite = Get-Content -Raw -Encoding utf8 $report.FullName
$cp = ($suite.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
if (!$cp) { throw 'Missing package-service classpath' }
[IO.File]::WriteAllText("$PWD/target/probe.args", ('-cp "' + $cp.Replace('\','/') + '"'), [Text.UTF8Encoding]::new($false))
java '-Dfile.encoding=UTF-8' '@target/probe.args' verify/CheckPackages.java target/packages/gewu-meter-delta-1.0.0.zip target/packages/gewu-time-change-1.0.0.zip ../meter-shift/target/packages/gewu-counter-delta.zip
Get-FileHash target/packages/*.zip,verify/*.zip
```

- C72 独立复算返回 0，16 项通过，三种故意错误均按预期报出首差。15:34:16 新模块 verify 通过，contracts 28、operator-sdk 18、contract-json 82、plugin-verifier 31、本模块 14，共 173。15:34:17 消费方 verify 通过，前四模块重复，另 execution-plan 45、package-service 217、field-calculation 7、meter-shift 13，共 441。两轮失败、错误、跳过均为 0。
- 旧 counter-delta 0.1.0 重建 ZIP 摘要 `c72db98e88803e23581f8faeba912f6db5229624325ede1fcab7f977914ec31d`。旧样例继续要求回绕次数，未替换契约。C77 固定 periodic-asset 2.0.0 原包摘要 `369f271c604584cfd0a9d7c8c090ec802253d880cdb35bf47e0fc9746b3c4478`，本轮发行目录 SDK 指纹 `ce7440e3db3793caa230046a3c7e16d8da1ae355b68b754260eb234f7e44bb8c`。原件 ENTRY_OK，构造 2 个入口。损坏副本 JAR_INTEGRITY、错误 SDK 为 SDK_BINDING，均构造 0，加载器关闭且无残留线程。重建后需按实际 SDK 指纹核验。
- 失败保留。新增静态复核程序一度放入生产源码树，因无包服务依赖编译失败。移到独立 verify 目录后复跑成功。PowerShell 本地策略拒绝执行独立 ps1 包装脚本，未更改策略。改为上面列出的命令调用同一校验器，最终两份交付件和旧包均返回 static OK。

## 联调留项

本轮为本机定向构建、真实规划子进程、隔离类加载和受控 SDK 回调，无数据库写入。未跑全平台 verify、真实 Worker、Kafka、Redis、浏览器、代理、吞吐或持久接管。宿主需接通原采样字段与计量点、授权资源快照、目标整组能力和严格越过右端的调度。按同一候选核对输入位置、代次与载荷、解释边界、输出责任原子提交及结果未知查证，故障接管后对照原区间身份。C95 使用同一原始流分支复核班日、缺口及截止差额，FE23 核对单位、单主路径和未知展示。待协调端补集成提交、主线回归与签收。本记录不代表已完成真实宿主联验。
