# 共享接入与分支时间复测 · #144

2026-12-27，北京时间，Windows 11 x64，Temurin 17.0.19，Maven 3.9.10，Python 3.11.9，Kafka 4.1.2。仓库 `dengmawei/multimodal-rule-engine`，分支 `dengmawei/m3-c81-shared-ingress`。开工时工作区干净，无同名远端分支，HEAD 与远端 main 均为 `888911ac3c5c64b27b13b48f67d3eb2b4fb34644`。代码、[接线说明](branch-time.md)和测试提交 `73a172d1dd2e3437669411b02d83183da638a655`。本记录和对账单独提交，集成提交及主线回归待协调端记录。

## 上游和范围

- #134 代码 `21902e8`、[复核记录](../pump-samples/v2/verification.md) `72953a4`，经 `84d4a2b` 合入。直接读取 [two-minutes.json](../../build-support/local-integration/pump-samples/v2/two-minutes.json) 和 [unit-temperature-late-reading.json](../../build-support/local-integration/pump-samples/v2/unit-temperature-late-reading.json)。
- #136 代码 `cad9726`、[复核记录](../../contracts/RuntimeVerification.md) `9e3e5be`，经 `bd615e5` 合入。直接使用 [RuntimeWindow](../../contracts/src/main/java/io/gewu/platform/contracts/RuntimeWindow.java)、RuntimeJsonCodec、RuntimeIdentities 和 [v2 迟到向量](../../contract-json/src/test/resources/runtime/v2/unit-temperature-late-reading.json)。两项上游均已关闭，基线对相应样本、向量和窗口契约无差异。
- 影响 control-service 入口规划、execution-plan 共享的入口参数类型、worker-service 入口与测试夹具。无新增部署配置和表结构。v1 仍按原入口字节恢复，v2 使用独立起点指纹、`shared-ingress-v2` 日志和显式首收证明。测试中的流修订为 1、解析修订为 2，按毫秒取时。原始备份实现未改。

## 预期与实测

| 核对项 | 预期 | 实得 |
| --- | --- | --- |
| 样本与旧契约 | 两来源对照一致，重放不重复 | Python v2 双入口各 12 案例、278 行，16 项测试通过，三组故意改错均检出。Java 入口使用 local 位置，外部入口仅做 Python 对照 |
| [分支计划](../../control-service/src/test/java/io/gewu/platform/control/ingress/IngressPlannerTest.java) | 只能缩小有路由证明的依赖 | D1 限分区 1，D2 保留 0 和 1。同设备两点合并，重复角色去重。缺证严格模式、异来源、未声明点、缺分区被拒，传输往返一致 |
| [压力同报](../../worker-service/src/test/java/io/gewu/platform/worker/ingress/BranchTimelineTest.java) | 120 秒内 48 报，边界另 2 报，四点只触发一次压力采样 | 两泵各 24 报，边界后总计 50 个独立触发，50 次原位重读无新增，下一位置 51。压力文本转 JSON 数值，保留温度和功率，目标依赖只有两压力点 |
| 迟到温度 | 及时分支 3 条，完整分支 4 条 | 接管 4 在 10 秒截止，两个设备对应的 Kafka 下一位置均为 4。第 5 秒读数在 12 秒接管，只有及时分支记迟到。接管 6 在 13 秒核准 W=10 秒。跨截止和进度两次重开后，队列、读数、标记与上游向量一致。26/28 ℃ 由 RuntimeWindowVectorTest 独立复算 |
| 停滞和空闲 | 同分区的设备不能互证，时钟不推进 W | A 单独到 60，联合分支定位到 B 未推进。B 空闲后联合到 60，全空闲保持。B 恢复后 59 迟到、60 接纳，55 不回退，70 推进。另验跨分区截止 [2,0] 不含已读未交接记录，之后前缀 [2,1] 取 160、110 中的 110 |
| 防错与恢复 | 失败不得跳位或借用历史 | 进度乱序、错前缀、混用来源保证、异常未来采样、错解析修订、生产者时间冒充首收、原位首收冲突、空闲未恢复、保管失败和撤权均拒绝。提交后丢确认则停写，换代重放恢复 W=80。延误截止显式标识。有界乱序按设备 90/80 各减 2，联合 W=78，A 的 83 违反来源保证但未越过分支前沿 |
| [隔离 Kafka](../../worker-service/src/test/java/io/gewu/platform/worker/ingress/backup/BranchIngressIT.java) | 两运行共享读取，独立位点，计算受阻不挡备份 | [实测位置与原文摘要](branch-ingress.txt)。分区 0 的位置 0 共读，及时分支迟到、完整分支接纳。位置 1 的 D9 零分发，位置 2 解析失败。两运行下一位置分别为 2 和 1。计算停止后独立组仍提交到 3，三条逐字节一致。换代重开恢复位置 2、W 和截止各 10 毫秒 |
| 既有共享读取 | 跨集群事务过滤，确认丢失后恢复 | SharedIngressIT 双 KRaft，5 条唯一来源，含重读及隔离读取合计 11 条，15 条逻辑输入，11 个唯一效果。入口和目标失联均从 UNKNOWN 查到 COMMITTED |

## 复跑

从仓库根目录运行。使用本机 Maven 缓存。[Kafka 依赖准备](README.md#取证环境及复跑)使用相同版本的独立临时目录。日志仅放本工作区 target。

```powershell
$dir = 'platform/build-support/local-integration/pump-samples/v2'
python -B -X utf8 "$dir/reference.py"
python -B -X utf8 -m unittest discover -s $dir -p test_reference_v2.py

$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$lab = "$PWD/platform/worker-service/target/ingress-lab"
New-Item -ItemType Directory -Path $lab -Force
Set-Content -Encoding ascii "$lab/pom.xml" '<project><modelVersion>4.0.0</modelVersion><groupId>io.gewu</groupId><artifactId>ingress-lab</artifactId><version>1</version><dependencies><dependency><groupId>org.apache.kafka</groupId><artifactId>kafka_2.13</artifactId><version>4.1.2</version></dependency></dependencies></project>'
mvn -B -ntp -o -f "$lab/pom.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies '-DoutputDirectory=libs'
$env:GEWU_JOURNAL_KAFKA_LIBS = "$lab/libs"
mvn -o -B -ntp -f platform/pom.xml -pl worker-service,control-service -am test '-Dtest=BranchTimelineTest,IngressPlannerTest,KafkaRawBackupTest,SharedIngressTest,KafkaIngressTest,RuntimeWindowVectorTest,BranchIngressIT,SharedIngressIT' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-Content platform/worker-service/target/branch-ingress.txt
Get-Content platform/worker-service/target/shared-ingress.txt
mvn -o -B -ntp -f platform/pom.xml verify
```

## 执行记录和未覆盖条件

- 09:20:31 旧入口专项通过。其后 Orca 在等待同机独占时重启。14:56:10 新专项首次编译 Worker 测试失败，BranchIngressIT 同时通配导入 PartitionCommit 与入口类型，Input 和 Action 引用不明确。当轮 8 项上游和控制端测试通过，Worker 未运行。改用显式导入 Partition 和 Permit。15:09:44 重跑通过。进一步让对账从实测对象输出，15:11:50 在代码提交上复跑通过。专项共 28 项，contract-json 2、control-service 6、worker-service 20，含 2 个显式 IT，失败、错误、跳过均为 0。
- 15:20:28 全量 Maven verify 通过，23 个模块，按各模块 Surefire 与 Failsafe 汇总 1058 项，失败、错误、跳过均为 0。包含 execution-plan 45、control-service 184、worker-service 124、workbench-service 177、build-verification 58+7。与专项重叠，不累加。工程检查 EngineeringGuardsTest 8 项通过。
- 构建结束后回读远端 main 已到 `7b6dc061432ad235b2d6dd41af00d2dd9921a860`（#194）。相对启动基线无同文件改动，但该合入修改了入口使用的 KafkaBatchLog 和 PartitionJournal。本分支未并入该提交，协调端需在集成候选上重跑上述新旧 Kafka 专项及全量回归。
- 独占临时 KRaft 的 Kafka 读写、事务日志重开、组位点均为真实操作，使用本机随机回环端口和进程临时目录。新联验来源主题使用 LogAppendTime，解析失败独立留给备份处理。归档端采用内存替身，旧备份回归另有本机 HTTP 夹具。未接真实 ClickHouse、外部来源或生产授权，未验证跨机故障或吞吐。日志首收取 broker 追加时间只适用于明确作为平台入口的主题。外部来源仍须提供可信首收查证。
- 运行与控制授权、可信进度证明及原尝试保管由测试宿主提供。正式发布链路待 C83、C86、C100 等消费方沿[接线说明](branch-time.md)在同一候选上联调。复测重点为授权和分支绑定、换代后原尝试查证、跨阶段积压前缀、迟到隔离及真实归档。现有温度宿主继续走 v1。未做主线写入、合并或关闭。
