# 持久交付责任与独立进度 · #141

2026-12-27，北京时间。工作区 `m3-c78-delivery-ledger`，分支 `dengmawei/m3-c78-delivery-ledger`，仓库 dengmawei/multimodal-rule-engine。启动时工作区干净，远端无同名分支。起点和当时远端 main 均为 `04bd3a4ceb4551ecc1b81d8780301d3c348f6c0f`。实现与测试提交 `0828b28beae463ae1c9b2de86f727da893ff8dcb`。证据随本目录单独提交。集成提交尚无，待协调端记录同候选复测与主线结果。

直接前置 [#136](https://github.com/dengmawei/multimodal-rule-engine/issues/136) 已关闭。代码 `cad97266a95968ffa6234d51e03a4021920d876a`、[上游证据](../../contracts/RuntimeVerification.md) `9e3e5bead381f782f3693360fcdb278b6b2bd5fd` 经 #187 合入 `bd615e588decdce776e8d1981d8c94adc9c8ed19`，是本分支祖先。沿用 [v2 契约](../../contracts/runtime-v2.md) 和 [commit、lookup、handover、targets 四份向量](../../contract-json/src/test/resources/runtime/v2/)，测试直接读上游文件。规范帧摘要 `sha256:4f7cfe56b851ae4fe91ec665a64cd3e21aa6932f6dd8489a85c5d37874805b21`。样本中 p0 的 41 是已结清起点，42 是待核的第一个批，起点之前没有迁入责任。

## 接线和恢复边界

- [DeliveryJournal](../../worker-service/src/main/java/io/gewu/platform/worker/commit/DeliveryJournal.java) 的实例对应一个来源分区，一个独占的 Kafka 交付日志分区。宿主以可信的集群 ID、主题 ID、分区、固定起点和新交付代次调用 `open`。同一来源的全部绑定共用该交付日志。新代次先隔离旧事务，按 `read_committed` 从头重放，再写交付授权。禁止与计算日志复用物理分区。沿用 KafkaBatchLog 的保留与身份检查，未改旧记录格式或启用双发。
- 宿主从权威计算记录顺序驱动 `scan`。先持久固定原引用，`Access.lookup` 必须证明原代次、原序号、原摘要。未决时只查 `unresolved()`。排除迟到落地后才可返回 NOT_COMMITTED，原扫描头不动。COMMITTED 时 `Access.committed` 提供完整原帧，核摘要、前驱和责任，扫描决定提交后一起安装全部待办与扫描头。中断时用同一条决定重建。零输出批及未命中既有绑定的批也推进扫描。登记只存引用，计算日志与载荷在全前缀恢复期间必须一直可回读。
- [DeliveryIndex](../../worker-service/src/main/java/io/gewu/platform/worker/commit/DeliveryIndex.java) 按空间、运行、版本、阶段、分区、节点、端口、目标及绑定修订隔离。责任按批号与批内从零开始的序号排序。按 effectId 去重并保留最早位置。可用 `items` 分页核对未结项、后续已结项和每次尝试。待发数与在途数互斥，两者之和为未结数。无已知绑定时仍可查 `scanned()` 和 `unresolved()`，未知绑定不伪造零积压。
- 领取使用 `reserve(effectId, payload)` 核实原文字节与同键前驱，持久登记后返回原尝试。宿主须在外发前再核交付权和目标授权，核实响应来源后调用 `reconcile`。未知项只查原 attemptId。默认禁止否定重试，只有宿主核实原尝试未生效并排除迟到写入后才能 `exclude`，保留证明引用，下一次领取才增号。交付日志写入结果未知时旧会话停止，须以新代次重开。
- 每个绑定的 `firstOpen` 表示最早未结责任，之前的项已连续结清。绑定的 `releaseThrough` 只算完整批，分区的同名方法再跨绑定取最保守边界。该位置可用于逻辑结算，不能据此物理清理 Kafka、原文或恢复基点。不同来源分区不能直接比较位置。

## 复跑

Windows 11 x64，Temurin Java 17.0.19，Maven 3.9.10，Kafka 4.1.2，离线 Maven 缓存。服务配置未变，`worker-service/src/main/resources/application.properties` Git blob 为 `9579db6a17f0d2ce7c7b545dd5bfcf534dc39936`。无新增部署键。采用 [JournalBroker](../../worker-service/src/test/java/io/gewu/platform/worker/commit/JournalBroker.java) 独立回环端口和临时卷，单节点单副本，禁自动建主题，交付主题 `cleanup.policy=delete`、`retention.ms=-1`、`retention.bytes=-1`。测试用 kafka_2.13-4.1.2.jar SHA-256 为 `965af2d9c19be0c169110eb18468a0bee24e24d14071a57c7f8a57bc4d3f990e`。

从仓库根按[独占 Kafka 依赖准备步骤](../partition-journal/worker/README.md#复跑)生成 `platform/worker-service/target/journal-lab/libs`。逐条检查退出码及指定测试类，连接失败不算通过。集群、主题、端口和耗时每次不同。

```powershell
$env:GEWU_JOURNAL_KAFKA_LIBS = "$PWD/platform/worker-service/target/journal-lab/libs"
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn -B -ntp -o -f platform/pom.xml verify
mvn -B -ntp -o -f platform/pom.xml -pl worker-service -am test '-Dtest=DeliveryJournalIT,DeliveryJournalTest,KafkaBatchLogIT,HttpDeliveryIT,HttpDeliveryTest,PartitionJournalTest,RuntimeCommitVectorTest,PartitionSchedulerTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -X utf8 platform/operator-examples/result-output/package-operator.py
mvn -B -ntp -o -f platform/pom.xml -pl workbench-service -am test '-Dsampling.trial.joint' '-Dtest=DeliveryJournalIT,DeliveryJournalTest,RuntimeCommitVectorTest,SamplingTrialsTest,SamplingTrialJointIT' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-Content platform/worker-service/target/delivery-replay.txt
```

## 构建记录

各轮 Maven [测试与构建摘录](build-summary.txt) 按日志名区分。只保留测试结果、构建状态与必要的错误说明，未附本机目录或全量配置。

- 开发期专项首轮包含 RuntimeCommitVectorTest 5 项和 Worker 45 项，失败、错误和跳过均为 0。含 KafkaBatchLogIT 1、HttpDeliveryIT 4、HttpDeliveryTest 13、PartitionJournalTest 7、PartitionSchedulerTest 12 及当时的交付单测 7 和中断联验 1。之后将查询原批的登记提前至调用前，新增查证中断和扫描丢应答两项单测。各轮有重叠，不累加。
- 代码提交上的 `mvn -B -ntp -o -f platform/pom.xml -T 2 verify` 在 08:23:50 失败。PlanningProcessTest.timedOutChildCannotProvideAPlanningResult 结束后 JUnit 清理临时目录报 FileSystemException，`timeout/plugin.jar` 正被占用。该轮 Worker 等模块被跳过，不作通过证据。复跑去掉并行参数，未改超时、断言或兼容检查。
- 08:35:26 串行 `verify` 全部 23 模块成功。汇总各模块 Surefire 和 Failsafe 的结果行共 1,021 项，失败、错误、跳过均为 0。含 PlanningProcessTest 6 项，Worker 116 项（其中本次新增 9 项），EngineeringGuardsTest 8 项。默认构建不启用工作台的可选试算联验。
- 附加消费方验证 `sampling.trial.joint` 08:36:49 构建失败。试算输出包 ZIP SHA-256 为 `ad573b5d141fba337bdb6ba6fc2a281dd99fe977240ee5ddcc122bf9ff0683d5`。该轮契约 5 项和 Worker 10 项（含进程中断）通过，工作台在 testCompile 失败，试算联验未执行。[SamplingTrialJointIT 第 207 行](../../workbench-service/src/test/java/io/gewu/platform/workbench/graph/application/SamplingTrialJointIT.java#L207) 仍传四参，[PreparationController](../../worker-service/src/main/java/io/gewu/platform/worker/api/PreparationController.java) 已要求第五参 `Optional<BackupWorkers>`。使用 `git show 04bd3a4:<文件路径>` 和 `git diff 04bd3a4 HEAD -- <两文件路径>` 核实基线已存在该差异，两文件未改。需消费方明确该试算的备份依赖并适配后复跑最后一条 Maven 命令，不能以默认构建通过替代。

- 08:38:55 在同一代码提交单独复跑 Worker 专项（candidate.log）。RuntimeCommitVectorTest 5 项、Worker 47 项全部通过，0 跳过。Worker 包含新增 DeliveryJournalTest 9 项、DeliveryJournalIT 1 项及旧路径 37 项。下方中断记录来自该轮。

### 工作台试算联验补测

2026-12-27 在原分支 `c2e41b9bcc5da9184320a71061f3d09126f51fb3` 上追加夹具修订 `dcbab08c0745be44f05c4311c05a677fde6043a1`。上述 08:36 的编译失败保留在 [joint.log 摘录](build-summary.txt)。未启用备份的试算夹具给诊断控制器显式传入 `Optional.empty()`，只补第五参，生产代码、配置、测试断言与超时均未改。复用本工作区前轮产出的六个算子 ZIP 和 Kafka 4.1.2 依赖。沿用上文环境变量，分别在独立临时目录中执行以下命令，每次执行 Maven 前重新调用临时目录设置函数。

```powershell
function Set-TrialTempDirectory {
  $tmp = New-Item -ItemType Directory -Path (Join-Path "$PWD/platform/worker-service/target" ("trial-" + [guid]::NewGuid().ToString("N")))
  $env:TEMP = $tmp.FullName
  $env:TMP = $tmp.FullName
}
Set-TrialTempDirectory
mvn -B -ntp -o -f platform/pom.xml -pl workbench-service -am test '-Dsampling.trial.joint' '-Dtest=DeliveryJournalIT,DeliveryJournalTest,RuntimeCommitVectorTest,SamplingTrialsTest,SamplingTrialJointIT' '-Dsurefire.failIfNoSpecifiedTests=false'
Set-TrialTempDirectory
mvn -B -ntp -o -f platform/pom.xml -pl workbench-service,worker-service -am test '-Dtest=SamplingCompilationTest,NodeSamplePlanningTest,PointTrialsTest,PreparationLedgerTest,InitialUnitPreparationTest,KafkaRawBackupTest,PointSubscriptionTest,PartitionJournalTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```

[本轮测试摘录](consumer-retest.txt) 中两轮均无失败、错误或跳过，原构造器兼容问题已解决。

| 时间 | 验证范围 | 实得 |
|---|---|---|
| 08:42:46 | 原 `sampling.trial.joint` 命令 | 21 项通过。契约 5 项，Worker 交付日志 10 项（含 Kafka 进程中断），工作台 6 项（含 SamplingTrialJointIT 3 项）。实际加载 ZIP 并经回环调用，诊断读取、激活后取样、会话关闭后拒绝订阅、坏包返回 503 均符合预期 |
| 08:43:36 | 相关消费方默认配置 | 39 项通过。工作台编译、取样规划和点试算 17 项，Worker 原分区日志、点订阅、原文备份、单元与会话准备 22 项 |

回读 `platform/workbench-service/target/trial-result.json`，基准四项次数为 5、4、2、5，状态 PASSED。故意改变候选输出后状态 FAILED，比对为 DIFFERENT。截断样本 `trial-short.json` 为 INCONCLUSIVE。`trial-isolation.json` 的试算前后提交号与下一位置均为 1，原帧摘要均为 `sha256:1a53adc968d6c10338ba0809495f4c87b462c40fd28edb8c254240fe1d84d2c1`，其他回环调用为 0。该试算的原批交付清单为空，证明试算隔离。双目标责任和原尝试仍由独立交付日志联验核对。本次未启用真实备份服务、浏览器或代理，未重跑全量构建。

## 验收对照

[受控样本](../../worker-service/src/test/java/io/gewu/platform/worker/commit/DeliverySamples.java) 提供只读计算帧、权威答复和目标回执。[单元测试](../../worker-service/src/test/java/io/gewu/platform/worker/commit/DeliveryJournalTest.java) 使用内存日志注入失败。[中断联验](../../worker-service/src/test/java/io/gewu/platform/worker/commit/DeliveryJournalIT.java) 使用真实 Kafka 事务与独立子进程。详见[本轮重放记录](delivery-replay.txt)。

| 项目 | 预期 | 观测 |
|---|---|---|
| 原批未决、查证中断、同号异摘要 | 固定原引用，不生成待办 | 41 保持不动。换代后未决仍是 42，错答、跳批、换分区被拒。排除原提交后可改查新候选。提交答复丢失重开后 A、B 各一份 |
| 目标互不覆盖、后续批无输出 | A 可独立结清，B 空洞限制分区释放 | 42 同一结果发 A/7 和 B/3，B 的 43、45 先确认，44 与 42 同键。46 零输出。A 结清到 46，B 已确认 2、在途 1、待发 1，连续仅到 41 |
| 恢复后查原尝试 | 后续已确认不重发，同键不超越 | 四条 B 的重放明细与中断前相同。补 42 原回执后释放到 43，44 成为队首，确认后到 46 |
| 重复、冲突、失权及缺口 | 错误不能更改已有证明或越过缺口 | 重复帧未增项，改绑另计，冲突批无部分新增。错原文、跨目标答复、矛盾回执、旧代次、原帧摘要不符、进度日志缺记录均被拒 |
| 尝试和确认丢响应 | 旧会话停止，重开核原日志 | 在途仍为 B-1，已确认查回同一份回执。仅受控排除证明允许 B-2，保留 B-1 的证明引用，旧答复不能替代新尝试 |
| 实际进程中断 | 未提交的 B 确认不能生效 | 子进程退出码 74。物理可见 11 条，已提交 10 条。offset 14 的确认只见于 read_uncommitted。换代后 A 已确认，B 的原尝试 1 未结，释放到 41。查同一次尝试补确认后再换代至 4，结清到 42，两目标合计仅两次登记 |

## 尚未覆盖

本次交付的是独立进度日志和恢复入口。生产宿主尚未接入 v2 计算帧、原文保护、控制许可或真实目标查证。旧 HTTP 联验验证既有路径兼容性。切换前必须隔离旧领取，核清冻结起点及存量未结责任，禁止让新旧执行者同时发送。无安全移交时需先排空。当前从完整前缀重建，索引保留历史，未验证长历史容量、回放时限、多节点故障或吞吐。后续 C84 需联验检查点及 Redis 基点保护，C85 需接通受限领取、背压、授权复核、真实 HTTP 查证和外部 Kafka 证明。本轮未验证生产网络、浏览器、代理、同候选集成或主线。
