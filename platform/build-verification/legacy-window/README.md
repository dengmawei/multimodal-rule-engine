# 旧版一分钟窗口复测

2026-12-19 在本机回环环境复测 [#3](https://github.com/dengmawei/multimodal-rule-engine/issues/3)。**8 个设备的首窗全部通过，万设备两档均超时。** 万设备的水位线排在分区最后，观察结束时尚未被接管。此时应发、实际生效和目标确认均为零，不能据此评价目标吞吐或判为交付失败。以下只度量一次突发和停发后的追赶。

## 供给与计量

| 样本与逐次原始记录 | 启动准备 s | 位置数 | value 字节 | 停止供给 s | broker 全确认 s | 实际提交 / 全确认速率（位置/s） |
|---|---:|---:|---:|---:|---:|---:|
| [8 键](smoke.jsonl) | 79.465 | 9 | 4,051 | 0.035680 | 0.131828 | 252.24 / 68.27 |
| [万键，调度 5,000/s](rate5000.jsonl) | 82.240 | 10,001 | 4,997,879 | 2.014618 | 2.029761 | 4,964.22 / 4,927.18 |
| [万键，调度 10,000/s](rate10000.jsonl) | 86.173 | 10,001 | 4,997,879 | 1.009830 | 1.030132 | 9,903.65 / 9,708.46 |

按表序串行执行，各用新进程、空间、运行和主题。小样本先验证功能并预热共享中间件，每场业务预热 **0 条**，无丢弃的预热窗口。准备从夹具启动到安装、保存图、执行授权、控制服务重启、来源登记、激活、编码及获取生产者分区元数据完成。业务 JVM 冷启动后的首次执行仍在计量内。

取单调时钟，发送第一批前为 t=0。每 50 条按计划时刻调度，最后一笔 send 返回即停发，按原顺序等待并核对每条分区和 offset。实际速率用含水位线的总位置数分别除以 `submitUs`、`brokerUs` 对应秒数，两个耗时共用起点。8 键均落在首批。每档均全数确认。之后最多观察 90 秒，每次读完等 1 秒再采。表中时刻取采样完成时间，只说明此时已观察到，无法精确反推单条延迟。若读数跨过截止，单列保留且不判追平。

## 结算与积压

`outside = verified − admitted` 是已获生产回执、尚未接管的数量。`unsettled = admitted − settled` 是已接管、连续位置还未结算的数量。前缀均从 0 开始，值为下一个位置。`retained` 还含已结算、未安全回收的材料。组位点先读，随后读取同一保管快照中的输入、各 Unit 和效果，再读交付、目标与 Worker。不同来源的计数存在采样时差，不能用组位点代替接管量。-1 表示本次查询尚无组提交。

| 档位 | t 秒 | 组位点 | 接管 | 结算 | 未接管 | 已接管未结算 | 保管 | Worker DATA 候选 | 可靠提交帧 / 恢复确认帧 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 5,000 首读 | 2.494 | 64 | 128 | 0 | 9,873 | 128 | 128 | 8 | 0 / 0 |
| 首次见满额 | 21.536 | 4,094 | 4,096 | 384 | 5,905 | 3,712 | 4,096 | 384 | 384 / 384 |
| 约 60 s | 60.396 | 5,056 | 5,056 | 1,072 | 4,945 | 3,984 | 4,096 | 1,072 | 1,072 / 1,072 |
| 截止内末次 | 90.134 | 5,584 | 5,584 | 1,520 | 4,417 | 4,064 | 4,064 | 1,528 | 1,520 / 1,520 |
| 跨截止读完 | 92.473 | 5,616 | 5,616 | 1,552 | 4,385 | 4,064 | 4,096 | 1,552 | 1,552 / 1,552 |
| 10,000 首读 | 1.842 | -1 | 64 | 0 | 9,937 | 64 | 64 | 8 | 0 / 0 |
| 首次见满额 | 21.315 | 4,096 | 4,096 | 392 | 5,905 | 3,704 | 4,096 | 392 | 392 / 384 |
| 约 60 s | 60.431 | 5,184 | 5,184 | 1,152 | 4,817 | 4,032 | 4,032 | 1,160 | 1,152 / 1,152 |
| 截止内末次 | 90.102 | 5,680 | 5,680 | 1,616 | 4,321 | 4,064 | 4,096 | 1,616 | 1,616 / 1,616 |

5,000 档截止 t=92.029761 s，最后一次读从 91.139 到 92.473 s。10,000 档截止 t=91.030132 s。两档各有 31 次采到保管满额，样本总数分别为 68、65。满额后回收再接管，两档末次保管中均有 32 个位置已经结算。每档所有采样的应发、捕获、PUT、生效、目标确认均为 0。两档分别在 3.937、3.531 秒首次采到提交和恢复确认，首读已见 Worker 候选。批量调用截至末次分别为 194、202 次，代理成功批量往返累计 2.598476、2.456482 秒，单条 DATA 响应均为 0。这是代理到 Worker 的计时，排除了控制服务签出和持久化。

### 小样本怎样关闭窗口

| t 秒 | 已接管 / 已结算位置 | 提交 / 恢复确认帧 | 应发 / 捕获 | PUT / 生效 / 确认 | 未知 |
|---|---:|---:|---:|---:|---:|
| 0.516 | 0 / 0 | 0 / 0 | 0 / 0 | 0 / 0 / 0 | 0 |
| 1.894 | 9 / 8 | 8 / 0 | 0 / 0 | 0 / 0 / 0 | 0 |
| 3.032 | 9 / 8 | 13 / 12 | 1 / 1 | 1 / 1 / 0 | 1 |
| 4.172 | 9 / 8 | 19 / 19 | 3 / 3 | 2 / 2 / 2 | 0 |
| 7.407 | 9 / 9 | 40 / 40 | 8 / 8 | 8 / 8 / 8 | 0 |

最后一个位置是水位线。接管它之后，定时器可逐键产生结果，整条进度记录仍可能尚未结算。帧计数取各 Unit 的累计前沿之和，包含时间控制工作。`effects.produced` 计已提交的应发效果，`captured` 计累计捕获，`released` 仅表示明细回收。独立目标按效果身份计落盘文件，平台按交付摘要计确认。首笔落盘后按旧夹具返回 502，随后查证原身份。最终 9 次查询、8 次 PUT、8 条生效，已释放 6 条捕获明细。逐键解码验证 D0 至 D7 无重发，均为 [0, 60 s) 内 count=1、avg=20.00，7.610 秒时已验证 STOPPED。

### 实时均温独立判定

按 [G1 回放步骤](../README.md) 在同一隔离 Kafka 的新主题、分区 0、10 条/s 调度下另跑 `GroupTemperatureToolIT` 的 exercise。取各分支 report.json 的实际值、确认状态和故障序号形成[脱敏摘要](g1.jsonl)。7 个分支均无首次差异、无未决。normal 为 25、30、35，replay 仅新位置再出 35，beforeExpiry 与 expiryRefill 分别追加 36、37，lostSecond 和 lostThird 各查证恢复到三条，addB 的 B 只收到 35。该工具用独立复算驱动双目标，不证明旧窗口支持实时均温，也不并入上述吞吐统计。

## 积压从哪里开始

最早可见的排队在 broker 确认与平台接管之间。两档首读尚有 9,873 和 9,937 个位置未接管，接管后也已经有 128 和 64 个位置等待结算。约 21 秒时平台保管满额，已接管未结算达到 3,712 和 3,704。之后新增接管受结算、恢复确认和安全回收共同限制。两档控制服务均记录了 `TIME_INPUT_RETENTION_QUOTA` 和 `TIME_RETENTION_CHECKPOINT_PENDING`。采样从生产回执齐全后才开始，无法给出首次排队的精确时刻。

[每次最多拉取 64 条](../../control-service/src/main/java/io/gewu/platform/control/domain/KafkaIngress.java)，[接入、执行、交付三个线程](../../control-service/src/main/java/io/gewu/platform/control/application/KafkaSourceRun.java)各自完成一轮后再等待 100 ms。即使轮轮取满，接管 10,001 个位置也至少要 157 轮，轮间计划等待共 15.6 秒，尚未计算拉取、事务、重试及[满额后 500 ms 的延后检查](../../control-service/src/main/java/io/gewu/platform/control/application/KafkaSourceIntake.java)。每轮执行预算 16 帧，纯 DATA 满批时可运行两个 8 帧批次。

### 另跑一次 5,000 档拆分事务耗时

[附加诊断记录](timing.jsonl)与上述基线分开。60 秒 JFR 从 15:04:30 UTC 开始，位于停发后的追赶期，含采集开销。该轮 t=91.060 秒采到接管 5,280、结算 1,216、确认效果 0，最终超时。下表取[事务明细汇总](transactions.tsv)中正常返回的调用。锁定读包括获取锁和读取本身，读后包括业务逻辑和事务结束，不能把整段归因于锁等待。P95 按各段分别取最近秩，不能相加。

| 动作 | 次数 | 锁定读累计 ms | 锁定读 P95 ms | 读后累计 ms | 读后 P95 ms |
|---|---:|---:|---:|---:|---:|
| 接管批次 | 73 | 3,321.738 | 111.344 | 9,034.568 | 257.661 |
| 读取批次路由 | 103 | 10,519.782 | 801.363 | 560.833 | 8.635 |
| 签出批次 | 103 | 7,788.654 | 221.136 | 8,604.115 | 124.186 |
| 提交状态批次 | 103 | 4,511.477 | 152.801 | 9,388.028 | 149.040 |
| 恢复确认 | 104 | 1,180.721 | 69.420 | 5,451.899 | 82.880 |
| 压力下回收 | 13 | 873.292 | 123.276 | 11,867.129 | 1,694.925 |
| 裁剪重放帧 | 41 | 1,651.957 | 97.095 | 6,313.140 | 207.372 |

共 725 个事务事件，其中 14 次接管和 3 次回收异常返回保留在 TSV 的 FAILED 行。截取区间两端可能跨越批次，不能将 103 次提交与 104 次恢复确认逐次配对。[调度等待](scheduler.tsv)仅统计达到 80 ms 且栈含 `ScheduledThreadPoolExecutor$DelayedWorkQueue.take` 的 ThreadPark。接入线程 170 次共 16.854 秒，执行线程 52 次共 5.141 秒，交付线程 525 次共 52.012 秒，三者中位数约 99 ms。交付此时无到期输出。三个线程并行，时长不能相加作为端到端时延。

[首次诊断尝试](missing-trace.jsonl)未及时启动长录制，补录时服务先退出，JFR 为空。仅保留其 t=92.211 秒接管 4,992、结算 928、恢复确认 920 帧和超时事实，不以缺失的计时作判断。

### 可比范围和待验证假设

- 对比 M1 时固定事件、分区、键数、持久化语义、目标和故障行为，按相同停发点、90 秒预算和位置前缀对齐。帧数随实现变化，比较业务结果时以已结算位置和逐键确认数为准。[旧版历史两档](../../../docs/implementation/S7首期综合验收与运行保障.md)可对照负载形状和积压顺序。制品、环境及采样时刻有差异，不能由单次差值推断优化幅度。
- 先检验保管回收是否延长路由锁定读。按相同负载对齐回收事务区间与路由读取长尾，复核数据库锁等待，并对照未满额时段。单次累计量无法证明阻塞来源。
- 再单独改变接入轮次上限或轮间等待，对比首次满额时间、已结算增量和保管量。若只是更早满额，继续分开测签出、提交与恢复确认的批量成本。保留原授权、锁顺序和提交边界。
- 本次没有稳态长压、热点、跨机或迁移实验。实际供给速率不能作为持续处理能力，5,000/s 只是一档发送计划。首窗超时保持失败，M0 的验收依据是可复跑、可定位的测量。

## 固定环境与复跑

- 业务源码 `af58286c02c79d3b653267ca8bed3eaa78baa170`，使用本目录同版测试代码。四个服务 0.1.0-SNAPSHOT，Spring Boot 4.0.10。Windows 11，Ryzen 7 PRO 4750U（8 核 16 线程），物理内存约 15.4 GiB，Temurin 17.0.19，Maven 3.9.10。未限 CPU 或开启紧凑 JVM 模式。单机共享磁盘、后台负载及冷启动均可影响时延。
- 各一个包服务、工作台、控制服务、固定 Worker。真实安装端点包与 0.2.0 一分钟温度聚合包，固定事件时间，图版本 2，KEY_BY、REBALANCE，持续模式。一个 Worker 测试转发器记录批量返回，一个独立文件落盘 HTTP 目标。无浏览器、Nginx 转发、Nacos 或跨机验证。未更改服务配置默认值或执行路径。
- 回环 Kafka 4.1.2 KRaft 单节点、复制因子 1，组初始重平衡等待 0 ms，客户端 4.1.2。每场新主题、单分区 0、起始 offset 0、单消费组。MySQL 8.0.46 InnoDB 新库 `gewu_it`，utf8mb4_0900_bin，Connector/J 9.7.0。MinIO 本地新卷、测试专用桶及前缀，只用于包材料。
- 1 个运行，键额度 10,000，保管 4,096 个位置，段长 16，自动回收输入和已确认捕获，捕获额度 3。每轮预算 16 帧，Worker DATA 每批最多 8 个。事件原点 2026-01-01 00:00:00 UTC。按 D0 到 D(N−1) 各发 1 条 +1 s、20.00、GOOD 的 DATA，随后仅发 1 条 +60 s WATERMARK，无 INPUT_END。value 为旧 JSON 信封 `kind/watermark/eventPayload`，内层事件按原编码器序列化。DATA 494–500 B，小样本均 494 B，水位线 99 B。未计 Kafka 协议开销。

同一批次制品的 SHA-256 如下。复跑应留存本次构建的摘要，同一次对比期间不能重打包。重新构建的快照 JAR 可能因构建时间改变。

| 文件 | SHA-256 |
|---|---|
| control-service | `dad5b0e5df90429a00ac9b6d17b9fc1fc63d436bf24b733c0606fbba3176c50b` |
| worker-service | `95b520076f5a6347c1988480bc552545393cb462eaad14132f811a94fbd575cb` |
| package-service | `b1abe5b394ea4988a083276574a9b63bf17ebe8504b2beec90f00650d7db1c6a` |
| workbench-service | `12d049f0c059454cfa898c0676a49d075f4442bdb2061999107485d9e62c1008` |
| point-temperature-endpoints.zip | `e519193d4d0b3521e7098e1ca3e968a5341e8e83fc996c6496aa5e668bc5a02d` |
| period-aggregate-operator.zip | `6116d3a997f845d9fa9af5f7fd9b572c48d45a28071120ec76dd8a95b35dceff` |
| MinIO DEVELOPMENT.GOGET（go1.26.5 windows/amd64） | `a1a0d03a5152b83577e1f6590eafaefb4a98112c55d5c99077a3f2654f882b95` |

### 在仓库根目录执行

若要复现这次构建，使用 `git log --diff-filter=A --format=%H -- platform/build-verification/legacy-window/smoke.jsonl` 查到首次提交这些记录的任务提交，在独立工作树检出该提交。它以上面列出的业务版本为基础，包含测量夹具。直接在更新的 main 运行属于新制品复测。

1. 先启动独享的回环中间件。新建空白授权测试库，分别按文件名前缀升序应用 `platform/{package,workbench,control}-service/src/main/resources/db/migration`。本次为包服务 V001 和 V003–V020、工作台 V001–V006、控制服务 V001–V043。包服务 V001 已含 holder_id、purpose，V002 仅供缺列旧库，本次初始尝试重复添加列报错（1060），核对后从 V003 继续。PowerShell 调用 mysql.exe 时用完整引号参数 `'--host=127.0.0.1'`，初次主机参数解析错误（2005）发生在连接前。两次环境准备失败均不计入业务测量。
2. 预建 MinIO 桶，按[连接模板](../../config-examples/connections.properties.example)在仓库外写实际属性值，限定测试专用前缀。将 `GEWU_IT_CONNECTIONS` 设为文件绝对路径，`GEWU_IT_BROKER` 设为实际的 `127.0.0.1:端口`，`GEWU_NGINX` 为共享夹具要求的 nginx.exe 路径。Kafka 需允许新建主题及消费组。此模式通过 HTTP 保存图，不启动代理。准备 Python 3、JDK 17、Maven 3.9.x，在 Windows PowerShell 执行。这里省去本机缓存已备齐时使用的 Maven `-o`。

```powershell
$env:JAVA_TOOL_OPTIONS = '-Dfile.encoding=UTF-8'
mvn -f platform/pom.xml verify
if ($LASTEXITCODE) { throw 'verify failed' }
python -X utf8 platform/operator-examples/period-aggregate/package-operator.py
if ($LASTEXITCODE) { throw 'packaging failed' }
$pkg = (Resolve-Path platform/operator-examples/period-aggregate/target/period-aggregate-operator.zip).Path
$out = (New-Item -ItemType Directory -Path (Join-Path $env:TEMP ([guid]::NewGuid().ToString()))).FullName
$common = @('-f','platform/pom.xml','-pl','build-verification','-am','test',
  '-Dtest=PeriodApplicationsIT#measureLegacyWindow','-Dsurefire.failIfNoSpecifiedTests=false',
  '-Dt07.continuous=true','-Dt07.prepared-test-schema=true','-Dwp17.kafka-chain=true',
  '-Dwp17.kafka-sustained=true','-Dwp17.kafka-capacity-window=true',
  '-Dwp17.kafka-auto-compact=true','-Dwp17.kafka-auto-release-captures=true',
  '-Dwp17.kafka-data-batch=true',"-Dt02.connections=$env:GEWU_IT_CONNECTIONS",
  "-Dkafka.fixture.bootstrap=$env:GEWU_IT_BROKER","-Dt04.package=$pkg","-Dt09.nginx=$env:GEWU_NGINX")
function Measure-LegacyWindow([string]$name,[int]$devices,[int]$rate) {
  $record = Join-Path $out "$name.jsonl"
  mvn @common "-Dlegacy.window.devices=$devices" "-Dwp17.kafka-offered-rate=$rate" `
    "-Dlegacy.window.record=$record" -l "$out/$name.log"
  $code = $LASTEXITCODE
  $last = Get-Content -LiteralPath $record -Tail 1 -ErrorAction Stop | ConvertFrom-Json
  Write-Host "$name exit=$code" $last.event $last.phase $last.reason
  if ($code -ne 0) { throw "Run failed. Inspect $out/$name.log and $record" }
  if ($last.event -ne 'VERIFIED') { throw 'Missing window verification' }
}
Measure-LegacyWindow smoke 8 5000
```

3. 核对日志只执行指定方法 1 项、跳过 0，末行 VERIFIED 且 checkedWindows 为 8 后，再**分别**运行以下两条命令。每条独立保留退出码和异常，首档超时后需单独启动第二档。

```powershell
Measure-LegacyWindow rate5000 10000 5000
Measure-LegacyWindow rate10000 10000 10000
```

行序为 SETUP、PUBLISHED、逐次采样、VERIFIED 或 FAILED。重新运行须换新文件。失败的 elapsedMs 从 SETUP 起算。PUBLISH 中断时 verified 只计已核对的连续前缀，不能认定其余请求未生效。连接失败、缺数、停机失败与 DRAIN_TIMEOUT 分列。没有完整尾行、测试跳过或错误退出均不能验收。详细日志和服务摘要位于本地 `platform/evidence/wp17/kafka-chain-*/` 与 `$out`，不要提交原目录。超时后夹具退出自有进程，未证明业务停止或释放。保留隔离运行和主题用于核查，不复用其位点或清空共享库。

### 复核诊断计时

在第一个终端另跑 `Measure-LegacyWindow timing 10000 5000`。第二个终端也在仓库根目录，将 `$out` 设为本轮输出目录。确认本次新建的 kafka-chain 目录内第二份 control-service 日志中 PID 对应的确是本次重启后的控制服务，将其赋给 `$controlPid`。在 timing.jsonl 出现 PUBLISHED 后立即录制，等满 60 秒再读取文件。保留 JFR 在本机，仅共享脱敏汇总。

```powershell
$config = (Resolve-Path platform/build-verification/legacy-window/advance.jfc).Path
jcmd $controlPid JFR.start name=legacy "settings=$config" duration=60s "filename=$out/timing.jfr"
# 录制结束后
jfr summary "$out/timing.jfr"
java platform/build-support/RunAdvanceTimingReport.java "$out/timing.jfr"
java platform/build-support/SchedulerWaitReport.java "$out/timing.jfr"
```

只想复核仓库中的五份归档及异常分类时，可直接执行以下命令。预期 `LegacyWindowBaselineTest` 运行 3 项。通过表示归档前缀守恒、判定与输入结构符合预期，不会将归档中的超时计为业务成功。

```powershell
mvn -f platform/pom.xml -pl build-verification -am test '-Dtest=LegacyWindowBaselineTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```
