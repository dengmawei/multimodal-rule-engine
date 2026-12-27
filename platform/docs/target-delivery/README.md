# 分目标交付、背压与原尝试查证 · #151

2026-12-27 北京时间，仓库 `dengmawei/multimodal-rule-engine`，工作区及本地分支 `m3-c85-target-delivery`，远端交付分支 `dengmawei/m3-c85-target-delivery`。启动时工作区干净、无同名远端分支，HEAD、origin/main 与远端 main 均为 `888911ac3c5c64b27b13b48f67d3eb2b4fb34644`。代码和测试提交 `a35d4f776941c47a238f78069e4caa520a36e8ce`，证据提交用 `git log -1 --format=%H -- platform/docs/target-delivery` 回读。尚无集成提交，协调端在同候选联调和主线回归后补记。

15:47 交付前回读远端 main 已前移至 `5cfb89c441e9a19828a03d2159e99fea39421ca6`。本分支保留启动基线，未纳入后续主线变动。

## 前置与范围

两项上游议题均已关闭，合入提交均经 `git merge-base --is-ancestor` 核对。

- [#141 独立交付日志](../delivery-journal/README.md) 实现 `0828b28beae463ae1c9b2de86f727da893ff8dcb`，含消费方修正后的证据 `b7b49c396be38ce192e4cb113ebcc52f4496671d`，合入 `610a41854bbc8a534d1332e2ca7180f0f65d01bc`。复用 [v2 向量](../../contract-json/src/test/resources/runtime/v2/)、原文、原尝试、按键顺序和 Kafka 重放。只增加交付代次复核和共用去重裁决的提交前预览，日志信封仍为 `worker-delivery-v1`，不改旧记录、SDK、契约、服务配置或旧分区交付路径。
- [#135 容量复算](../capacity-baseline/README.md) 工具 `03870ee7de950f5427f1244b2d4a22df48d07cd3`，证据 `22c61196ab66cd78a71bd292fa40ce2c0b9e7833`，合入 `a74acab52312b9817a48ae482e170b8ff985bf34`。离线复算截止差额 6,600，来源前 54、提交前 6,446、提交后 100。峰值 56,850 中提交后 200。8 项复算测试、6 项校准测试及四份原始归档重算通过。沿用[分目标和原尝试核账口径](../capacity-baseline/protocols.md)，按[慢 B 记录](../mixed-capacity/README.md)构造每批 20 笔、100 笔在途窗口的受控对照。旧小时轮仍未通过。

## 宿主接线

1. [TargetDelivery](../../worker-service/src/main/java/io/gewu/platform/worker/delivery/TargetDelivery.java) 每个来源分区独占一个已经重放的 DeliveryJournal。宿主从冻结修订装配完整 Binding 和 Route，校验真实端点、权限、迁移前驱与日志归属。停止旧领取并隔离旧写者后才交接，禁止新旧执行者双发。每个分区的共享条数、字节为运维总池的独占份额。每个绑定另设持久积压和在途的条数、字节。字节为每份责任的原始载荷长度，副本、索引、事务、保留期和停机排空余量由 `requireStorage` 独立核实。
2. 在当前计算写权和连续输入位置下，用权威 Authority 调用 `reserve(frame, authority)`。先核对候选和已扫描头，再检查去重后的整批预算。Full 携带受限绑定，空绑定表示共享边界。失败时整批不提交，输入、状态、定时器均停在原位。成功仅预留，宿主按原协议原子提交计算帧。调用 `scan(original)` 查原批，只有明确未提交才能退还预留，已提交才转成可领取的持久积压。一次只放行一个待决批，未决不换引用。重开须先核权威未决项、补扫到真实计算头。禁止跳过准入直接写新批。重建不按降低后的额度丢弃历史。
3. 宿主为各绑定独立提供调度槽、轮询和退避。同步 `poll(binding, SEND)` 或批量 HTTP 的 `pollBatch(binding, 1..50)` 仅取各业务键队首，查证另用 `poll(binding, LOOKUP)`。阻塞网络调用在锁外。状态中 backlog 含未发和在途，inFlight 含未结的原尝试及发送期间预占，unknown 为当前等待查证数。排队查证不占新发送额度。同键告警与恢复共用前驱，计量及告警逐份保留，无覆盖、过期删除或自动重发。已登记后撤权停止新请求，保留在途结果。明确否定仍须可信宿主通过原日志的排除证明流程处置后重建，普通未命中不能放行。
4. [HTTP 适配](../../worker-service/src/main/java/io/gewu/platform/worker/delivery/DeliveryEndpoint.java) 复用 sample-http-receipt-v1 和 sample-http-batch-v1。每次最多一个批请求，按效果核对每项证明。对原尝试 GET 不带正文。仅写端未知时保持未结。冲突、拒绝或能力不足由宿主告警并挂起，不据此补发。原文读取或摘要校验失败不登记。日志写入结果未知时必须重新隔离和重放。
5. [KafkaTarget](../../worker-service/src/main/java/io/gewu/platform/worker/delivery/KafkaTarget.java) 需要可信、受控写入且可回读的外部主题。冻结集群 ID、主题 ID、名称和分区数。按业务键分区，原文不变，消息头含 effectId、attemptId 和 payloadDigest。独立幂等生产者 `acks=all`，回执 `kafka:集群ID:主题ID:主题名:分区:偏移` 必须能完整放入 128 字符的 Identity。回执丢失后每次从原分区按 read_committed 查至多 256 条，核原尝试、键、效果和正文，重启从可读起点重查。只证明写入，业务消费者仍须按 effectId 去重。宿主先停调度并等待在途完成，再关闭 KafkaTarget 和日志。

## 环境及复跑

Windows 11 x64、Temurin 17.0.19、Maven 3.9.10、Python 3.11.9，离线依赖。Worker application.properties 的 Git blob 为 `9579db6a17f0d2ce7c7b545dd5bfcf534dc39936`，无新增部署键。Kafka 4.1.2 测试 JAR SHA-256 为 `965af2d9c19be0c169110eb18468a0bee24e24d14071a57c7f8a57bc4d3f990e`。按[独占 Kafka 依赖步骤](../partition-journal/worker/README.md#复跑)生成 libs。[JournalBroker](../../worker-service/src/test/java/io/gewu/platform/worker/commit/JournalBroker.java) 只启独占回环端口及临时卷，各集群单节点单副本，禁自动建主题，progress 一分区、alarm 三分区，delete 策略且时间和大小保留值均为 -1。集群与主题 ID、时间和端口每次变化。

在仓库根用 PowerShell 逐条执行并检查退出码与指定测试类。前四项在 platform 下执行，只读历史样本。

```powershell
Push-Location platform
$s = 'build-support/local-integration'
python -B -X utf8 "$s/capacity_baseline.py"
python -B -X utf8 "$s/test_capacity_baseline.py" -v
python -B -X utf8 "$s/test_capacity_calibration.py" -v
python -B -X utf8 "$s/capacity_calibration.py" docs/capacity-baseline/calibration --verify
Pop-Location
$env:GEWU_JOURNAL_KAFKA_LIBS = "$PWD/platform/worker-service/target/journal-lab/libs"
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
function Set-DeliveryTemp {
  $tempDir = New-Item -ItemType Directory -Path (Join-Path "$PWD/platform/worker-service/target" ("lab-" + [guid]::NewGuid().ToString("N")))
  $env:TEMP = $tempDir.FullName
  $env:TMP = $tempDir.FullName
}
Set-DeliveryTemp
mvn -B -ntp -o -f platform/pom.xml -pl worker-service,workbench-service,operator-examples/field-calculation,operator-examples/member-aggregation,operator-examples/result-output -am verify
mvn -B -ntp -o -f platform/pom.xml -pl worker-service -am test '-Dtest=TargetHttpTest,TargetDeliveryTest,TargetKafkaIT,DeliveryJournalIT,DeliveryJournalTest,KafkaBatchLogIT,HttpDeliveryIT,HttpDeliveryTest,PartitionJournalTest,RuntimeCommitVectorTest,PartitionSchedulerTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -X utf8 platform/operator-examples/result-output/package-operator.py
Set-DeliveryTemp
mvn -B -ntp -o -f platform/pom.xml -pl workbench-service -am test '-Dsampling.trial.joint' '-Dtest=TargetDeliveryTest,TargetHttpTest,DeliveryJournalTest,RuntimeCommitVectorTest,SamplingTrialsTest,SamplingTrialJointIT' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-Content platform/worker-service/target/target-*.txt
python -B -X utf8 platform/docs/target-delivery/verify_samples.py
python -B -X utf8 platform/docs/target-delivery/verify_samples.py platform/worker-service/target
```

## 本轮记录

[构建摘录](build-summary.txt) 按日志分开列示，重叠的测试不累加。前置的[离线复算摘录](baseline-check.txt)来自同工作区的上游原始样本。

- 15:31:59 首轮 14 模块 verify 失败。默认临时目录下 ProcessSupervisorTest.actualCoordinatorJvmCrashCanReattachAndCancelOriginalChild 在 JUnit 清理目录时发生 Windows 文件占用，plugin-verifier 报错 1，后续模块跳过。保留失败行，去除本机路径。复跑仅更改进程 TEMP 和 TMP，未改超时或断言。
- 15:35:42 候选专项 candidate.log 通过 64 项，失败、错误、跳过均为零。运行契约 5，Worker 59。Worker 含本次新增 12、独立交付日志 10、旧路径 37。下方四份交付样本取自该轮。两集群联验模拟丢失本地确认时主动关闭会话，另由 DeliveryJournalIT 验证事务提交前子进程实际退出。
- 15:45:42 相同模块复跑 reverify.log 成功，14 个模块 537 项，失败、错误、跳过均为零。其中 ProcessSupervisorTest 7、工作台 177、Worker 127。Worker 可执行 JAR SHA-256 为 `3085f74fa12bb66ce01d5806b5c2039edba186eb5e36e035d44347ee367c08ac`。本轮未执行全仓 23 模块构建。
- 15:47:05 消费方专项 joint.log 通过 31 项，失败、错误、跳过均为零。契约 5、Worker 20、工作台 6，含 3 项 SamplingTrialJointIT。结果输出 ZIP SHA-256 为 `ad573b5d141fba337bdb6ba6fc2a281dd99fe977240ee5ddcc122bf9ff0683d5`。读取 workbench-service/target 下的 trial-result.json，基准 PASSED，出现次数 5、4、2、5，故意更改候选后 FAILED 且比对 DIFFERENT。trial-short.json 为 INCONCLUSIVE。trial-isolation.json 前后提交号和下一位置均为 1，摘要同为 `sha256:1a53adc968d6c10338ba0809495f4c87b462c40fd28edb8c254240fe1d84d2c1`，其他回环请求 0。该试算原批无外发责任，验证试算隔离；真实双端发送由上面独立专项验证。
- [离线核账器](verify_samples.py) 从 v2 原帧与测试输入独立重算效果及第一次尝试，核对 HTTP 请求、Kafka 位置与窗口。三项均通过。另用内存副本将 GET 长度改为 12、Kafka 第二个偏移改为 0、窗口终态确认改为 120，三项均被拒绝。最后两条命令分别检查本目录归档及本次复跑输出。

## 观察与边界

[夹具](../../worker-service/src/test/java/io/gewu/platform/worker/commit/TargetFixture.java) 以本地样本提供计算权威答复、存储安全线、交付权和原文。HTTP 和窗口测试使用内存交付日志。Kafka 联验使用两个真实的独立本机集群。

| 测试和预期 | 实得 |
| --- | --- |
| [窗口](target-window.txt) 在途满只停 B，持久满停整批 | 12 字节每份。B 在途 100 后 A 仍到 120，B 积压 120。第 48 批暂停在 47，查回 20 笔后恢复。最终双方各确认 140，B 查证 100 个原尝试，140 个不同效果只发送 140 次 |
| [预算和授权](../../worker-service/src/test/java/io/gewu/platform/worker/commit/TargetDeliveryTest.java) 不能提前释放或丢弃 | 目标字节差 1、共享条数差 1、共享字节差 1、存储不安全均拒绝整批。未决只核原批。错绑定、错原文、登记丢响应、失权均未触发新发送。已登记后撤权留下未知，已发送后撤权可收原回执。跨键计量先确认，同键恢复等待，换代降额后仍逐笔结清 |
| [双 HTTP](target-http.txt) 慢端和回执缺失不造成重复发送 | B 阻塞时 A 确认 3，B 在途 1、积压 3，暂停第 45 批。B 已生效但返回 204，换代后首次 GET 故意给错效果，未释放。第二次 GET 核回原尝试，双方最终各 4 个 PUT 并结清到 45 |
| [批量回执](target-batch.txt) 缺项只查原尝试 | 首批两个键，仅第二项有证明。第一项 GET 无正文，确认后才发该键后继一笔，三项全部结清 |
| [外部 Kafka](target-kafka.txt) 核原位置再放行后继 | 错集群拒绝。告警已写入，故意不在本地确认就关闭会话。换代查回同一位置，恢复消息随后写入。第三代重放两笔均已确认，独立消费者仅见同一分区偏移 0 和 1，效果、尝试、原文逐项匹配 |

尚未接入生产宿主的计算原子提交、真实授权撤销、跨分区共享池分配、存储保留保护或正式调度。未验证长期积压、多副本切换、客户目标、生产网络、浏览器和代理。短测只验证隔离及核账语义，未测健康端保持率 95%、P99 或小时容量。后续 C96 按冻结协议对照，C99 接正式发布和原文，C100 接受限诊断，C102 核预算与迁移前驱，FE24 复核配置和确认层级。合入前还需在同候选重复上述失败路径并核对正式服务边界。
