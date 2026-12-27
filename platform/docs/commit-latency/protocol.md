# 双目标计算提交复跑 · #145

## 版本和范围

2026-12-27 北京时间。开工工作区 `m3-c82-commit-latency` 干净，分支 `dengmawei/m3-c82-commit-latency`，origin 为 dengmawei/multimodal-rule-engine，远端无同名分支。首次远端查询遇连接重置，重试回读 main 与本地 HEAD 均为 `888911ac3c5c64b27b13b48f67d3eb2b4fb34644`。

- #135 已关闭，`a74acab52312b9817a48ae482e170b8ff985bf34` 含 `03870ee` 和 `22c6119`。沿用[旧双目标计量协议](../capacity-baseline/protocols.md)、逐笔核账器与干扰判据。历史小时轮原回执缺件，差额 6,600 与峰值 56,850 的[复算](../capacity-baseline/README.md)不等于逐笔复验。
- #136 已关闭，`bd615e588decdce776e8d1981d8c94adc9c8ed19` 含 `cad9726` 和 `9e3e5be`。复测[身份、前驱、查证与双时间域向量](../../contracts/RuntimeVerification.md)。旧版单分区日志仍按自身身份和时间语义执行，未将发送或 Kafka 回调当成新版来源接管。
- 基线已含 #141 合并 `610a418`。本轮用旧日志中的双端责任，未换成独立交付投影。与 `b47cce4` 的历史流水轮相同，TemperatureLoad.java 和 snapshot-1.json 的 SHA-256 分别以 063847de 和 a6f2b1e6 开头。计时代码 `e50907e9ca20719005eaaa6ce2129baa2febb8a4`，对比代码 `83a842a8a651b66b2b6186899f465bcbeed4ba23`。证据提交可用 `git log -1 --format=%H -- docs/commit-latency` 在 platform 回读。候选集成与合入 SHA 待协调端登记。

## 控制条件和开关

下午独占预约 15:00 至 15:11，开测前按独立校准规则检查并发数。与 #130 相同的 Windows 11 build 26300、8 核 16 线程、约 15.37 GiB、Temurin 17.0.19、探针可见 4 核、2 GiB 堆、Kafka 4.1.2 单节点临时卷、单来源与单执行分区。输入 LZ4，日志 LZ4、128 KiB、linger 0。两端为回环 HTTP 与内存实效，每端限 2,000 条与 2 MiB。预热万台各一笔、每端确认 100 笔，再留一秒。计量首偏移 10,000，独立线程每 10 ms 发 50 条，每批 100 条，每 100,000 条清零两端后切段。保留 30 秒冷却，只有计量区间缩至 60 秒，每轮 300,000 条，每端各应发 300,000 条。每次启动新 JVM、新日志和新运行身份。独立比较，禁止拼接。保留 3,600 秒历史判定，完整小时复跑属于 C109 工作范围。

只在打开会话时显式选 `KafkaBatchLog.BatchEncoding.REUSE_CANONICAL`。旧重载和默认值均为 `STANDARD`。探针传 `--reuse-canonical` 即启用，移除后新会话回退。无服务配置、DDL 或日志格式升级。失败不能中途更换批身份或用另一种编码重试。先封存并以新许可重放原日志，再用原引用查证。

优化复用不可变原批计算摘要时生成的规范 JSON。仅内部编码器产生可嵌入的字段，未接收外部原始片段。按完整 Entry 回读，构造器检查写者与头并从回读批重算摘要，再与原批和原头比对。释放回读副本，内存仍安装原批。准备不发起事务，锁内复核许可、前驱、输入、状态版本、点权限和全部目标额度。提交前复核与未知封存沿用旧路径。消费线程只提前算一个候选，上一批决定前不会提交下一批。

## 读数

- `supply.csv.gz` 按计量首条偏移 first 记录计划、首末实发、末条 Kafka 回调。回调可能晚于取齐，末条发到取齐含 broker、读可见等待和消费端排队。首条发到取齐还含凑批。最长前驱等待取 `previousNs.max`，线程池排队取 `executorNs.max`。分开列示。
- `stages.csv.gz` 配对成功提交批。pollNs 把自上次取齐以来的 poll 调用时间记给本批，同次取多批不重复计时。fetchedNs 和 savedNs 为相对单调时标。额度、候选、等前批与检查、线程调度、切段、组装、引用、内存帧校验、编码回读、等锁、锁内校验、事务写入、安装均为耗时。drainNs 属于 rotationNs，kafkaNs 与 recheckNs 属于 writeNs。prepareNs 是单批 referenceNs、entryNs、codecNs 之和，复用时独立 entryNs 为零，头校验已计入 codecNs。
- `batches.csv`、`segments.csv`、`curve.csv`、`host.csv` 沿用原表。summary.json 的 costs 分开记录交付预留、结算、连续轮组合事务耗时，含编码和事务。pollA/B 含异步等候、HTTP 和日志，不能与提交相加。逐端发送至确认、提交至确认按实效证明逐笔排序取最近秩 P99，含冷却。双端截止按各自连续前缀取短者，用 60 秒作分母，秒采样不替代截止。
- 计时使用同进程 System.nanoTime，原表时延以微秒表示。采集整机 CPU、可用内存、探针及 broker RSS、磁盘余量和其他构建压测进程数。独立校准规则只排除本进程、探针和其子进程。采样间隙和桌面活动不保证排除。未测跨机时钟、持久外部目标、真实控制授权、集群、代理、备份、多分区或跨段崩溃。

## 复跑

在 platform 用全新目录执行。Maven 3.9.10，Python 3.11.9 和 psutil 7.2.2。按[旧环境说明](../temperature-capacity/protocol.md)准备 Maven 缓存，沿用 broker.xml。JAVA_TOOL_OPTIONS 用于构建，探针启动时清除注入的 JVM 参数。

~~~powershell
$s = 'build-support/local-integration'
$libs = "$pwd\target\kafka-libs"
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
mvn.cmd -o -B -ntp -f "$s/broker.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DoutputDirectory=$libs"
if ($LASTEXITCODE) { throw 'broker' }
mvn.cmd -o -B -ntp -f "$s/broker.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy '-Dartifact=org.slf4j:slf4j-jdk14:1.7.36' "-DoutputDirectory=$libs"
if ($LASTEXITCODE) { throw 'logging' }
mvn.cmd -o -B -ntp verify
if ($LASTEXITCODE) { throw 'verify' }
$env:GEWU_JOURNAL_KAFKA_LIBS = $libs
mvn.cmd -o -B -ntp -pl worker-service -am test '-Dtest=HttpDeliveryTest,DeliveryBlockTest,SamplingCommitTest,PartitionJournalTest,PartitionSchedulerTest,HttpDeliveryIT,KafkaBatchLogIT,RuntimeCommitVectorTest,RuntimeSamplingVectorTest,RuntimeWindowVectorTest,RuntimeWindowTest' '-Dsurefire.failIfNoSpecifiedTests=false'
if ($LASTEXITCODE) { throw 'selected' }
foreach ($file in 'test_temperature_report','test_capacity_calibration','test_capacity_baseline','capacity_baseline') {
    python -B -X utf8 "$s/$file.py"
    if ($LASTEXITCODE) { throw $file }
}
python -B -X utf8 "$s/capacity_calibration.py" docs/capacity-baseline/calibration --verify
if ($LASTEXITCODE) { throw 'calibration' }
~~~

等待同机其他构建、压测及准备进程全部退出，独占执行。先对照再回退，最后复开一次检查重复性。出现干扰时保留该轮，另开目录重测。结束后单独做离线核账，避免与计量争用。

~~~powershell
$runs = 'before','reuse','rollback','repeat'
foreach ($name in $runs) {
    $mode = @()
    if ($name -in 'reuse','repeat') { $mode = @('--reuse-canonical') }
    python -B -X utf8 "$s/temperature_capacity.py" --kafka $libs --batch --stages --exclude all-builds --output "target/afternoon/$name" --seconds 60 --cooldown 30 @mode
    if ($LASTEXITCODE) { throw $name }
    if (Import-Csv "target/afternoon/$name/host.csv" | Where-Object { [int]$_.otherRuns -gt 0 }) { throw "overlap $name" }
}
foreach ($name in $runs) {
    python -B -X utf8 "$s/temperature_report.py" "target/afternoon/$name" --sample-archive "target/audit/$name"
    if ($LASTEXITCODE) { throw $name }
}
~~~

逐笔原件保留在本工作区 `platform/target/afternoon/<轮名>/receipts.csv`，原文件摘要与字节数在各轮 summary.json。仓库 sample.csv 仅含前后各 200 条，不能代替完整核验。归档回读还需检查各轮 environment.json 中 commit、四个 classes、inputs 和硬件配置一致，flags 仅允许复用开关不同。若主线更新、机型、日志绑定参数、目标协议或批量变化，须另起同机基准与对照。
