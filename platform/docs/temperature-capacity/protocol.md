# 单规则容量复跑与对账

[结果与限制](README.md) · [负载生成和业务期望](../../build-support/local-integration/TemperatureLoad.java) · [消费、提交和双目标](../../build-support/local-integration/TemperatureCapacity.java) · [环境](../../build-support/local-integration/temperature_capacity.py) · [离线复核](../../build-support/local-integration/temperature_report.py)

## 设备、计划与结果

- 根据仓库的 [v1 快照](../../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json)冻结 100 个机组，G0 至 G99 每组 100 个成员。D0 至 D9999 各绑定一台泵的 de 点。一个 PointRouter 持有一条均温计划、一个来源和一份读权范围，每个机组有独立的 15 秒事件时间有效期。一个执行分区承载全组，按组和资产持有状态。
- 输入是合成 UTF-8 JSON。Kafka 物理偏移 k 的事件时间为 1767225600000 + floor(k/5) 毫秒，de 为 20 + k mod 37 ℃，nde 固定 41 ℃。每组各成员等权。每个完整结果向 A 和 B 原样投递，目标版本均为 1。没有变化过滤、窗口或重采样。
- 每轮独立 JVM、回环单 broker、两个新主题各一个分区、副本 1、两个独立 HTTP 接收端。先发 10,000 条预热报文，按设备编号顺序填满最近值。每组前 99 次只提交状态，最后一次产生均温。10,000 次输入提交且每端 100 次效果确认后再留 1 秒进入计量。预热曲线见 batches.csv 的 warm 行，预热开始与计量开始见 start.json。预热已覆盖同一条执行路径，但不保证 JIT 或磁盘缓存达到稳态。
- 计量索引 i 从 0 开始，原偏移为 10000 + i。均匀档每 100 条轮转全部机组，设备为 100 × (i mod 100) + floor(i/100) mod 100。两秒覆盖一万台。热点档固定 G0、设备 i mod 100，全部负载落在同一组键，其余机组不触发。两档均不会在触发时缺员，计划每条各应发一次。无输入时不注入定时器。
- 发送线程以单调时钟每 10 ms 发 50 条。消息体生成、发送和回调都在实测内。发生调度迟滞时按原计划补发，不等待消费。acks=all，开启幂等。逐条核对 Kafka 回调偏移连续，最后核对 read_committed 末端。broker.csv 为回调耗时毫秒下界分桶，60000 桶含更大值。curve.csv 是每秒采到的累计值，含截止、冷却和最终切点。发送线程的 issued 在调用 send 前更新，broker 在回调更新，二者可能跨过采样切点。
- 消费路径使用 KafkaConsumer、PointRouter、PointUpdate、Worker 的 PartitionJournal 和 KafkaBatchLog。每批 100 条，确认前不读下一批。每端限 100 笔、65536 字节。两个目标并发各推进一笔，核对这对回执后才领下一对。提交、预留和回执都走真实事务日志。该驱动一次排空一批再继续计算，队首慢会让另一端等候。冷却到期停止新领取，等待已发的一对结束，末读可能稍晚。结束时不跳过任何未决，也不以清理临时卷抵扣积压。
- 诊断档每个计量批提交后读回原批，校验边界，生成末事件的百成员 RunDiagnostics.Frame，编码、解码、取原文并核对。试算档每批以独立 PointGroup 从空状态重放末事件所在组的 100 条预热报文，检查前 99 次等待和最终均值。两档都校验计算头和 HTTP 请求不变。extraUs 是该批附加耗时。这里计量诊断帧与均温试算内核，未包括鉴权、浏览器、跨服务调用和通用算子装载。实际限时取样和双版本隔离试算见[依赖联调](README.md#依赖联调)。
- 身份、绑定、输入选择、授权和分区许可由本机夹具提供。接收端为 Worker 测试中的 ReceiptPeer，使用真实回环 HTTP 和内存效果表。压测不启动 MySQL、Nacos、代理或正式服务集群。仅在临时目录内创建 Kafka 存储，退出后回收。不接受共享 broker 地址。禁止将此入口接到生产环境。

## 如何读数据

每轮目录的 environment.json 保留 git 提交、探针和基础样本 SHA-256、JVM 和可见资源。host.csv 记录进程启动至退出的整机 CPU、可用内存、探针和 broker 子进程 RSS。CPU 均值为所有采样点算术均值，包含启动与回收。otherRuns 是按指定兄弟工作区路径匹配的 Java、Python 和 Node 进程数，无法发现所有后台任务。首个 CPU 样本接近零，主机与业务曲线使用不同采样线程。

正式轮仅对 Kafka 入口启用 LZ4，sentBytes 为压缩前 value 字节数。临时 broker 的事务状态段设为 512 MiB，broker.json 记录配置，host.csv 的 transactionBytes 记录事务主题两个分区日志段的合计文件大小。该字段为空表示读文件失败。普通 IT 继续使用无参启动和默认段大小。测量后不把该配置应用到线上。需要单独评估滚段、压缩清理、日志恢复和磁盘预算。

- 每端差额 = 计划 − 已确认 = 未提交输入 + 已提交待确认。发送计量期末和冷却后分别计算。无预热输出混入。限时确认只计算 ackUs 不超过计划截止的记录。秒曲线按实际取样时间记录，可能比精确截止多几毫秒。
- receipts.csv.gz 可直接解压。index 是计量索引，sendUs、commitUs、ackUs 是相对起发的单调时钟微秒。Java 逐条校验上游原文、整数增量均值、效果与尝试 ID、目标实收正文、摘要和收据。离线脚本另用 100 个最近值直接求均值，并按来源、原始偏移、计划运行 ID、节点、端口、目标及绑定版本重算效果身份。脚本检查相邻偏移、队列、累计值、末端和阶段耗时。事件明细仅包含已确认记录，未消费尾部由输入生成式与原偏移范围界定。
- P99 采用升序第 ceil(0.99 × n) 个值，耗时为原始微秒之差。端到端、发送至提交和提交至确认均取该端已确认子集，包括冷却期。未确认记录为右删失，禁止用子集宣称全量延迟。batches.csv 的 computeUs 含校验和组装，commitUs 含事务提交，deliveryUs 含预留、请求、回执事务和逐笔复核。最后一批可能只部分交付。受限阶段按计量批耗时总和最大项列出，不能由此归因于某一具体网络或存储操作。
- 驱动成功退出说明观测完成。capacityPassed 只在非短测、启用错峰检查且无重叠的完整一小时均匀档，发送完成且 A、B 都在截止内确认全部 1800 万笔时才可为真。对照档不判小时达标。日志缺失、连接失败、断号、未知回执或数值不符会使执行或复核失败。先封存现有文件和 probe.log，查清原因再用新目录重跑，不能把截断轮次拼成一小时。

## 复跑

按[本机联调说明](../local-integration/README.md)准备 JDK 17、Maven、Python 3.11 和依赖、MySQL 8.0、Node、Chrome。以下在 platform 执行。用专用盘、独占时段和全新输出目录。Windows 多工作区运行时，将 excluded 换成实际的并发工作区目录名。命令使用本机缓存，首次构建需要先准备依赖。

~~~powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
$s = 'build-support/local-integration'
$libs = "$pwd\target\kafka-libs"
$excluded = 'm2-c54'
mvn.cmd -o -B -ntp verify
mvn.cmd -o -B -ntp -f "$s/broker.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DoutputDirectory=$libs"
mvn.cmd -o -B -ntp -f "$s/broker.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy '-Dartifact=org.slf4j:slf4j-jdk14:1.7.36' "-DoutputDirectory=$libs"
python -B -X utf8 "$s/test_temperature_report.py" -v
python -X utf8 operator-examples/result-output/package-operator.py
Push-Location workbench-ui
npm.cmd ci --prefer-offline --no-audit --no-fund
npm.cmd run build
Pop-Location
python -B -X utf8 "$s/pressure_release.py" --mysql $env:MYSQLD --kafka $libs --output target/release
python -B -X utf8 "$s/pressure_release.py" --transfer --mysql $env:MYSQLD --kafka $libs --output target/transfer
foreach ($mode in 'steady','hot','diagnosis','trial') {
    python -B -X utf8 "$s/temperature_capacity.py" --kafka $libs --exclude $excluded --scenario $mode --seconds 90 --cooldown 10 --output "target/check/$mode"
    if ($LASTEXITCODE) { throw "load failed $mode" }
    python -B -X utf8 "$s/temperature_report.py" "target/check/$mode" --archive "target/report/$mode"
    if ($LASTEXITCODE) { throw "audit failed $mode" }
}
python -B -X utf8 "$s/temperature_capacity.py" --kafka $libs --exclude $excluded --scenario steady --seconds 3600 --cooldown 30 --output target/check/hour
python -B -X utf8 "$s/temperature_report.py" target/check/hour --archive target/report/hour
python -B -X utf8 "$s/temperature_report.py" docs/temperature-capacity/hour
~~~

同机其他任务可能在开跑后启动。若 host.csv 有重叠，保留该轮并在空闲时重跑。读归档只需 Python 标准库，不连接数据库或 Kafka。

单独复现本机 Windows 滚段问题时，在本机 Kafka 依赖目录添加上面的日志实现，执行下列故障探针。仅改变独占测试集群的事务状态段到 1 MiB。原机冷却期间出现错误且驱动非零退出，查看 broker.log 和 probe.log。别的文件系统或负载可能不会触发。勿和正式档并行，勿把运行失败当作业务通过。

~~~powershell
python -B -X utf8 "$s/temperature_capacity.py" --kafka $libs --smoke --small-segment --seconds 10 --cooldown 40 --output target/roll
~~~
