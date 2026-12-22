# 输入、提交与交付身份验证

[事件字典和四张对照表](README.md) · [编解码测试](../../contract-json/src/test/java/io/gewu/platform/json/SamplingEventJsonCodecTest.java) · [重放测试](../../execution-plan/src/test/java/io/gewu/platform/plan/SamplingCommitTest.java) · [独立复算](../../build-support/local-integration/sampling_reference.py)

2026-12-22 北京时间，Windows 11 x64，Temurin 17.0.19，Maven 3.9.10，Python 3.11.9。基线 `c212a94`，受测 Java 代码和固定样本 [2dc2e52](https://github.com/dengmawei/multimodal-rule-engine/commit/2dc2e52ec812e37a8b1edb12e3d07513a39dbec3)。复算脚本随本文交付。使用本地缓存和合成报文。

## 复跑

从 `platform` 运行。前两条 Python 命令复核前置泵样本。第三条从原始报文和冻结规则独立重建事件、帧和采样回执，打印 A 的效果和两次尝试 ID。对照固定文件和 Java 断言，程序不写回预期。Maven 的第一条命令可单独复跑相关模块，全量命令包含这些用例。

```powershell
python -X utf8 build-support/local-integration/pump_reference.py
python -X utf8 build-support/local-integration/test_pump_reference.py -v
python -X utf8 build-support/local-integration/sampling_reference.py
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp -pl execution-plan -am verify
mvn.cmd -o -B -ntp verify
```

## 独立预期及实测

每个策略从空状态开始，原始文件的行序是到达顺序。手算 9 次读取减 3 次重投为 6 个新位置。逐报策略首报缺出口，同刻等齐策略两次单入口均要等待。另用 [#42 混合样本](../../contract-json/src/test/resources/source-catalog/v1/hybrid/)核对来源与读数身份。

| 检查及独立预期 | 实测与差异 |
| --- | --- |
| 前置 [#40](../pump-samples/README.md) 表格和反例 | 13、22、216 行逐行一致，12 项测试通过 |
| 逐报提交 6、触发 6、结果 5，同刻等齐提交 6、触发 4、结果 4 | 逐步状态、0.70 MPa 和提交序号一致。均到位置 26。每个结果的 A/B 两份责任在采样回执中仅列一次，重投无新增 |
| 位置 10 未齐先提交，换主后 11 补齐 | 独立复算两份事件与两份回执逐字段一致。按声明顺序编码原帧，第一帧摘要 `fc051ac8…`，第二帧 `2eb4e5ec…`。从首帧事件恢复后直达同一完整组 |
| 同位置变值或换解析版、原来源重建、报文损坏、不同设备或时刻、同点歧义 | 均拒绝。位置 12 与 13 同刻同值仍有独立结果。反转两条成员的顺序不改事件编码 |
| 未齐组附带输出、原帧不符、旧写权续写、确认头过期 | 均拒绝。提交未知暂停查证，查实已提交走恢复，第 9 代确认历史帧仍记第 8 代写入 |
| 未决尝试、确定未生效、补确认 | 未决不能再发。确认未生效才增加尝试号。拒绝旧尝试答复。第二次查询命中后重复回执不增加尝试。效果及两次尝试 ID 均与独立脚本一致 |
| 反向检查 | 临时复制样本并清空第二帧 `outputIds`，复算报 `receipt-2.json` 差异。原文件未改 |

全量离线 `verify` 用时 10 分 20 秒，20 个模块成功。按 XML 报告汇总，Surefire 776 项、Failsafe 7 项，失败、错误和跳过均为 0。含本次 4 项 JSON 契约测试、5 项采样提交测试及原分区恢复、结果交付和工程约束检查。

独立复算采用与样例相同的起点材料 `initial` 和增量材料（本报原文），两者仅用于验证摘要链。重放夹具使用进程内位置索引，先按采样规则判断，再用冻结测试值模拟压差输出。回执编码和状态恢复样例不替代服务侧持久化证明。

## 验证边界和交接

- C43、C44 接入 `Rule.accept` 时按原来源位置查账，固定解析与绑定版本，同时持有待齐组和原输入引用。查证不可用时暂停。多设备配对、跨源关联、待齐超时和迟到处理需按业务规则另验。
- C45 按分区许可与完整前驱提交，待齐和已触发零输出都要恢复。C62、C63 复用输出、绑定和尝试对照，按原效果查证，勿用目标数反推逻辑结果数。
- FE09 可分别展示待齐、已触发无结果、已确认输出和目标未决。收件人订阅游标独立，目标回执不代表订阅消费。
- 本次限基础工程验证。没有接入生产服务、真实 Kafka、MySQL、Redis、外部目标、浏览器或代理。未验证跨进程故障下的原子提交、并发争用、保留期或实际投递次数。任何连接失败均需单列阻塞。
