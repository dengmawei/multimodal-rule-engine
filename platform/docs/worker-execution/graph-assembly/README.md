# Worker 冻结采样图与派生交接联验 · #168

2026-12-27，独立分支 `dengmawei/m3-c97-worker-assembly`。起点工作区干净，与启动时 origin/main 同为 `9ab5eff90dbcf04e519a948e8b879f738616951b`。图宿主与转交实现 `0225c06b3f44b68fa2259b068a1dd662b65cb161`。按指定主线 `ec0535e50c125ee3e32141da2de9ec2cd08d7c29` 合入当前分支，双亲合并 `4f233bf8e9f6a536bb981f5cebcf6d4ebd3fb8c1`。四包探针 `b476d4c73b87e6ebd5431ac8af2b5ead45719b41`。两次代码推送均已回读。Git 多次提示共享 packed-refs.lock 存在，未动锁，核过父节点。用 `git log -1 --format=%H -- docs/worker-execution/graph-assembly` 在 platform 查证据提交。主线集成提交与合后回归待协调端补录。

## 使用的直接前置

以下提交均已核对为起点祖先，议题已关闭。版本取自本次检出的实现，链接为既有验证记录。

| 前置 | 使用位置 |
| --- | --- |
| [C83](../../worker-time/verification.md) a89bb319b6bbf08bd067d3643effbbcadc562b04 | ManagedTimeHost 严格进度、迟到、定时、快照恢复，新增受信来源检查 |
| [C84](../../runtime-recovery/README.md) 9ec489856f911026a2561612b41308cc9a8f5478 | 单独回归 RuntimeRecovery v2。采样图沿用 PartitionBatch 与 PartitionSnapshot 的原协议，两种日志不可混读 |
| [C86](../partition-verification/README.md) a3e64f7c5d8fa01eba3c72360fcf9b13dbf31dca | PartitionRoutes、SharedKafkaReader、IngressRun、StageInbox、共享调度和按分区查证 |
| [C87](../../../package-service/src/test/scenarios/plan-admission/Verification.md) f59b15d08d60564bcc05c5eb1f68f37aded12b5a | OperatorPlanAdmission 编译节点、材料、资源和逻辑分区 |
| [C90](../../../operator-examples/member-aggregation/verification/README.md) af9593c73283fc62f3ae7b5510f8f7519ac49c03 | 成员快照、关系分组及集合统计 3.0.0，配合字段包 2.0.0 和结果输出 1.0.0 |

## 采样图

[宿主](../../../worker-service/src/main/java/io/gewu/platform/worker/host/SamplingGraph.java)接收受信的完整准入结果、冻结命令、分区布局和本机写权。按本机 SDK 指纹、运行引用、校验尝试和精确摘要取包。每分区单独持有实例。源接 IngressRun 和资产快照，后续接独立 StageInbox，分别以 SamplingStage 作为计算日志 Access。调用 register 之前隔离旧写者，保留原尝试、检查点和完整后缀。会话需持续驱动交接和 advance，包括没有输入的轮次。停稳并释放日志及执行池后释放图。未新增配置、生产表或 RPC。

[实测入口](../../../worker-service/src/test/java/io/gewu/platform/worker/commit/SamplingGraphKafkaIT.java)使用本机真实单节点 Kafka KRaft 4.1.2、独立输入和事务日志、真实 Redis 5.0.14.1、两代写者。测试控制时间、空间许可、目录回执和本机 HTTP 取材服务，运行实际 ZIP 回调。每个样本首行记录 SDK、冻结载荷和准入摘要，后续给出 ZIP 摘要、Kafka 原报、端口回调事件标识、提交顺序、位置、批摘要与效果编号。重跑时流实例、尝试及提交摘要可变。

| 样本与期望 | 实际 |
| --- | --- |
| [压差](graph-pressure.txt) 同报双端口只接管一次，每报出值，变化分支抑制相邻重复 | 逐报 0.70、0.80、0.75、0.75、0.85，变化 0.70、0.80、0.75、0.85 |
| 第三报后无新接管，5000 ms 到期。模拟事务提交后回执丢失，再次空闲至 10000 ms | 第 4 批 UNKNOWN 时停止，位置仍为 3。第二代按同一尝试查得 COMMITTED，第 4、7 批 TIMER 分别 0.75、0.85，位置为 3、5。三分支共 11 个唯一效果 |
| [均温](graph-temperature.txt) 两成员跨键进入 G1，首报后重启，保留成员状态 | D1 和 D2 四报，首报未齐，随后 25、30、35，3 个唯一效果 |
| [受控换包](graph-replacement.txt) 保持首报、计算配置和规划逻辑，以测试工厂替换计算 ZIP | 0.70 变为 12.34，1 个效果。测试在内存重打包，复用原规划器，不代表新包已发布或通过目录验证 |
| 错包、重放、坏检查点、丢失 Redis 投影 | 摘要错拒绝且目录释放。重复入口请求不接管。join 检查点翻转一字节暂停，正确原件恢复。两代均实际删除测试投影并逐字段核对重建 |

## 受管派生边

[ManagedExchange](../../../worker-service/src/main/java/io/gewu/platform/worker/host/ManagedExchange.java) 只支持单通道、同业务键的显式跨阶段边。Grant 由受信控制方给出，绑定准入指纹、边、两端分区、生产者包与配置、分支和发布方式。Authority 应按实时写权与保存的截止依据验证授权、原前缀、策略和封闭值。上游从 producerStart 开计算日志，按真实 Emission 及触发内端口序号生成 send 消息，随原工作集提交。每条边独立使用 inboxStart 和 DerivedInbox.VERSION。advance 顺序扫描已确认原批，seal 只接受已追平前缀的证明。重开时提交前保留的原批交回构造器，未知暂停，明确未提交也沿用原接管时间。消费用 inbox.input，Binding 的 decode 参数直接传入 DerivedInbox 对象。普通解码器不得填写保留来源字段。

- [C95 接线与反例](../../../worker-service/src/test/java/io/gewu/platform/worker/ingress/DerivedInboxTest.java) 仅获授权的及时派生边选择 FIRST_TAKEOVER。传输时间取首次接管与原时较晚者，改时时生成新传输编号并关联原编号。evidence 可回查原件、批、序号、原时、接管时刻和前次截止证明。模拟 08:00:00.001 原件、08:05 封口、08:06 接管。原样仍迟到，授权两条按序进入后续封口，输出 6、7。覆盖回执丢失、明确未提交、伪造证明、错所有者、错端口、错摘要及伪造来源。该数值是探针标记，C95 精确计量包 254+6 需另行复测，未合其分支。
- [C93 实测](alarm.txt) 复用[四包探针](../../../operator-examples/event-count/src/test/probes/AlarmHandoffProbe.java)及 [CommittedRoute](../../../worker-service/src/test/java/io/gewu/platform/worker/ingress/CommittedRoute.java)。精确判断包在源回调内执行。持续告警、动作映射、事件计数分别运行真实宿主。后两条边使用 ORIGINAL，按真实生产者批确认前不可读、确认后核对原值和身份。告警第 9、18 批和映射第 7、13 批生成 sourceNodeId 与 sourcePortId。两边各在两次缓冲后重开接管日志、包和宿主，按原尝试查得 COMMITTED 后从内存快照排空。110 秒触发、200 秒恢复，窗尾仅一行，唯一 2、触发和恢复各 1，泵对象缺失，质量 UNKNOWN。错边和外部自填完全相同字段分别拒绝 DERIVED_GRANT_MISMATCH、MANAGED_UNTRUSTED_SOURCE。原隔离断言在测试算子入口注入样本，保留错误来源、七种错误动作字段及双份重投断言，双份输入 4、重复 2。正式链不使用此适配器。
- C93 与 C95 用真实 PartitionJournal 和内存存储、受控进度与授权。未验证其跨进程持久化、在线控制方签发、真实 Kafka 集群故障或生产吞吐。压差均温验证至已提交交付意图，未向外部 HTTP 目标发送。C103 仍需联接实际会话、权属与进度服务，持续轮询、保留未决批并接入交付和回收。未改主线或关闭议题。

## 复跑与失败记录

| tests.txt 轮次 | 版本与范围 | 实际结果 |
| --- | --- | --- |
| pre | 初始基线上的计划、包服务、字段与成员管道 | 35 项通过 |
| selected | 首次代码提交，Worker 59、计划 10、工作台 14、控制 1 | 84 项通过 |
| verify | Worker 及其依赖，启动于合入前，合入期间这些模块源码无变更 | 386 项通过，含 Worker 168 |
| alarm-packages 和 route | 指定主线合入后，四包、准入和宿主，分别运行 | 46 项和 18 项通过 |
| sample regressions | 四包探针、原泵级探针和独立参考样本 | 两探针退出 0，泵级 12 行逐行一致，参考测试 16 项通过 |
| candidate | 四包探针修改后的同一候选，含真实 Kafka 与 Redis | 84 项重新通过，三份 graph 文件取自此轮 |

以上 Maven 各轮均为零失败、零错误、零跳过。复跑命令把四包及受管宿主前置合在一次构建中，新增派生测试随最后一轮执行。

[测试摘要](tests.txt)按轮次独立计数。初次冻结测试将不支持的 DTO 交给指纹编码器而失败，改为显式线协议。派生测试最初导入有歧义，修正后伪造样本又因重复身份先遭拒绝，改用另一合法身份后单独验证原件冲突。首次四包正式交接通过后，原隔离测试在宿主层先返回 MANAGED_UNTRUSTED_SOURCE，未到达包内 ALARM_MAPPING_SOURCE。现在分开验证这两层，不放宽原断言。早期未接 Redis 的试跑不计入持久化证据。

Windows 11 amd64，Temurin 17.0.19+10，Maven 3.9.10，Python 3.11.9，平台 0.1.0-SNAPSHOT。Redis 可执行文件 SHA-256 为 `79cd623a9999d75e944e8d2509547ddeee67a2c6c7b88d11d1137eb57fec10a0`。在 platform 下用已准备的离线 Maven 仓库逐条运行，检查每条退出码。目标端口和存储由本机测试分配。临时产物位于各模块 target，图记录位于 worker-service/target/graph-*.txt。

```powershell
$libs = Join-Path $PWD 'target/assembly/kafka-libs'
$redis = Join-Path $PWD 'target/assembly/redis'
New-Item -ItemType Directory -Force -Path $libs,$redis | Out-Null
$broker = 'build-support/local-integration/broker.xml'
mvn.cmd -o -B -ntp -f $broker org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DoutputDirectory=$libs"
mvn.cmd -o -B -ntp -f $broker org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy '-Dartifact=org.slf4j:slf4j-jdk14:1.7.36' "-DoutputDirectory=$libs"
mvn.cmd -o -B -ntp -f $broker org.apache.maven.plugins:maven-dependency-plugin:3.8.1:unpack '-Dartifact=com.github.codemonstur:embedded-redis:1.4.3' '-Dincludes=redis-server-5.0.14.1-windows-amd64.exe' "-DoutputDirectory=$redis"
$env:GEWU_JOURNAL_KAFKA_LIBS = $libs
$env:GEWU_TEST_REDIS_SERVER = Join-Path $redis 'redis-server-5.0.14.1-windows-amd64.exe'
mvn.cmd -o -B -ntp -pl operator-examples/result-output -am package
python -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -o -B -ntp -pl operator-examples/member-aggregation -am '-Pfield-pipeline,member-pipeline' test '-Dtest=ArchiveTest,MemberPipelineIT,FieldPipelineIT,JointOutputIT,SamplingPackageTest,OperatorPlanAdmissionTest,AdmissionServiceTest' '-Dsurefire.failIfNoSpecifiedTests=false'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
mvn.cmd -o -B -ntp -pl worker-service -am verify
mvn.cmd -o -B -ntp -pl operator-examples/sustained-alarm,operator-examples/event-count,worker-service,package-service -am test "-Dtest=AlarmArchiveTest,AlarmLifecycleTest,ManagedTimeHostTest,ManagedPackageServiceTest,OperatorPlanAdmissionTest,ConditionTest,ArchiveTest,EventCountTest,AlarmEventMappingTest" "-Dsurefire.failIfNoSpecifiedTests=false"
python -B -X utf8 operator-examples/event-count/src/test/probes/run.py --alarm
$dir='build-support/local-integration/pump-samples/v2'
$module='operator-examples/event-count'
python -B -X utf8 "$dir/reference.py" *> target/assembly/reference.log
if ($LASTEXITCODE) {exit 1}
python -B -X utf8 -m unittest discover -s $dir -p test_reference_v2.py *> target/assembly/ref-tests.log
if ($LASTEXITCODE) {exit 1}
python -B -X utf8 "$module/src/test/probes/run.py" | Set-Content -Encoding utf8 target/assembly/pumps.log
if ($LASTEXITCODE) {exit 1}
if (Compare-Object (Get-Content "$module/evidence/worker.txt") (Get-Content target/assembly/pumps.log) -SyncWindow 0) {exit 2}
Write-Output 'pumps match'
mvn.cmd -o -B -ntp -pl worker-service,workbench-service,control-service -am test '-Dtest=DerivedInboxTest,SamplingGraphIT,SamplingGraphKafkaIT,ManagedTimeHostTest,RuntimeRecoveryTest,RuntimeRecoveryIT,PartitionProjectionIT,PartitionSchedulerTest,StageInboxTest,StageInboxIT,SharedIngressIT,SamplingPackageIT,SamplingSchedulerIT,SamplingCompilationTest,SamplingTrialsTest,SamplingGateTest,OperatorPlanAdmissionTest,PartitionJournalTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```
