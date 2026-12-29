# 采样图原生提交复测

固定 Worker 命令槽下的预留、原点、控制回调和两种丢确认查证见[固定会话复测](session.md)。以下保留首版接线及其当时的验证范围。

议题 #175 的 Worker 独立验证。基线 `ac13fb4cf9d29325b37eee0a81a5bbc546208007`，接线提交 `02249cce157cfb38f8dbe0cf8a5eefc826fb9699`，含点隔离和测试的候选 `d47790fd55d0160eeff6af4a940c2d374d3b5a76`。运行证据来自本工作区的 Windows 11、Temurin 17.0.19+10、Maven 3.9.10、Python 3.11.9。

## 实测及边界

[专项测试](../../java/io/gewu/platform/worker/commit/RuntimeSamplingGraphKafkaIT.java)使用独占 Kafka 4.1.2 单节点、随机回环端口、独立主题和临时归档。由真实来源主题读取五条整报，经过 SharedKafkaReader、IngressRun、精确 ZIP 取材、工厂加载、采样组回调、计算事务和独立交付日志。输入、同资产汇合、字段运算和结果发布共四个精确包。每次重装重新检查材料和 SDK。四个输出节点独立持有发布策略状态，使用同一 calc.row 结果。Kafka 回读使用新建 read_committed 消费者，检查物理绑定、零起点、连续前驱、原文摘要、许可代次和全部目标责任。

| 分区 | 已接管位置右端 | 计算帧 | 已确认效果 | 回读 MPa |
| --- | ---: | ---: | ---: | --- |
| source、join、calc | 各 5 | 各 5 | 0 | 原报两端口同组，calc 每报展开四份交接 |
| each | 5 | 5 | 5 | 0.70、0.80、0.75、0.75、0.85 |
| change | 5 | 5 | 4 | 0.70、0.80、0.75、0.85 |
| period | 5 | 7 | 2 | 5000 ms 为 0.75，10000 ms 为 0.85 |
| point | 5 | 5 | 5 | 0.70、0.80、0.75、0.75、0.85 |

- 周期第 4 帧在 Kafka 事务确认后、控制结算前故障。旧会话停写，交付仍持有预留且无可发送项。原代重开按原摘要回读 COMMITTED，再换代补扫，未重算第一个定时动作。恢复后下个动作到期时刻为 15000 ms。两个纯定时帧都没有输入段。
- 变化目标第一笔 PUT 仅返回 204。该键下一次 SEND 不能领取，换代后按原 effect、attempt、digest 查证一次 GET，再发送后续效果。合计 11 个唯一 HTTP PUT、1 个 GET、5 个点效果，期末未决 0。检查重复接管、错误上游、重复分区、旧写者、撤销计算和交付权、点绑定误接 HTTP 等拒绝分支。
- [原始对账行](pressure.txt)保留首轮含点测试的计算帧、输入、状态、交接、原批意向与查证、目标尝试与接收正文。[最初无点联跑](first-pressure.txt)为 6 分区 32 帧，单独保留。仓库文件统一 LF，JSON 正文未重新序列化。测试每次随机生成集群、主题及相关身份，复跑比较业务结果与引用链。
- 控制侧身份、租约、状态格式声明、持久意向接口、资源授权、包目录和接收时钟由测试夹具提供。HTTP 使用隔离回环接收器，POINT 使用独立受控内存接收器。没有向业务系统写点。未验证正式工作台发布、生产授权签发、点库、跨进程控制库恢复、五图、代理、浏览器、多节点或容量。图的持久状态采用完整分区快照，尚无增量快照、图内裁剪或跨版本转换。

## 正式会话接线

1. 控制侧须先核实已发布原修订、完整计划准入、同次取材命令、固定 Worker 会话、租户与资源、SDK、冻结逻辑分区和分配。仅交付同次 `OperatorPlanAdmission.Compiled`、`WorkerPreparation.Command` 和 `PartitionRoutes`。试算前缀、局部准备或 PARTIAL 草稿没有运行权限。原 SamplingActivation 使用旧 Permit 和 Unit 分区规则，不能把 unitId 改名为 p0 充当新许可。
2. 每个逻辑分区使用独占计算日志和受保护的 RuntimeArchive。由控制方提供冻结起点、最后已确认 Authority、同代原意向的未决 Boundary 和 RuntimeJournal.Access。check 复核当前命令、计划、工作会话、写者、代次、头与进度。reserve 锁定精确前驱并记录原尝试，settle 仅结算它。登记后 Kafka 事务仍会复核该前驱的授权。遇到结果未知应关闭旧会话，在原许可有效且旧事务已隔离时重开 RuntimeJournal 查证，再依授权换代。不能由 Worker 自行签发、只看序号或用 UNKNOWN 推断未写入。当前接缝要求一个自零起步的已接管输入通道，通道名由签发方冻结。原 Kafka 位点保留在来源原文中。
3. 每个 SINK 使用单节点单入边、独立 DeliveryJournal 和 TargetDelivery。DeliveryJournal.Binding 由 SINK 分区、上游节点和端口、目标 ID 与绑定修订组成。lookup 和 committed 按精确引用查询 RuntimeJournal，requireWriter 独立检查交付租约。TargetDelivery.Access 从同一受控归档按 payloadDigest 读取原文和长度，requireStorage 和 requireDelivery 复核实际额度、冻结端点、操作及实时授权。POINT 必须接入具备原效果查证能力的受信点接收器，拒绝误接内置 HTTP 或 Kafka 外发端点。实时点授权、生产依赖、绑定对象、持久化与排重由点接收器及控制侧负责。
4. 对每个本机分区准备 `new RuntimeSamplingStage.Binding(journal, archive, receipts, delivery)`，非输出分区后两项为空。调用 `SamplingGraph.openRuntime(workspace, materials, command, compiled, routes, bindings)`。图只持有加载器与实例，外层会话持有日志、端点和执行池。
5. 遍历 `graph.runtimeStages()`。来源用 `stage.connect(ingress, assets)`，或用 `RuntimeSamplingStage.Source.read(partition, position)` 返回已接管且可按位复读的 `Optional<BranchTimeline.Frame>`，每次核验读权。当前支持逐报 DATA。下游用 `stage.connect(upstreamBindings)` 传入冻结计划的全部直接上游。通过原批 Transfer 回读，单次计算对同一目的分区只交接一份整报。已确认图状态同时保存各来源的完整游标。
6. 宿主在有界执行池按分区调用 `stage.advance(nowMillis)`，无输入也要推进周期。一次最多确认一帧，`stage.current()` 返回已确认写权。独立交付池按绑定调度 `delivery.poll(binding, SEND)` 及原尝试 LOOKUP，按目标实施退避。未确认的计算批没有可领取责任。停机先停止调度，关闭图，再释放会话日志及端点。原文保留到全部恢复、接管和交付引用均已释放。

## 复跑

在本工作区 platform 目录执行，使用已缓存的依赖。下列命令仅写各模块 target，测试进程自行分配回环端口。每一步检查退出码和实际运行的测试类，准备失败不能计为业务通过。

```powershell
$lab = Join-Path $PWD 'worker-service/target/runtime-lab'
$libs = Join-Path $lab 'libs'
$redis = Join-Path $lab 'redis'
New-Item -ItemType Directory -Force -Path $lab,$libs,$redis | Out-Null
$env:GEWU_JOURNAL_KAFKA_LIBS = $libs
$env:GEWU_TEST_REDIS_SERVER = Join-Path $redis 'redis-server-5.0.14.1-windows-amd64.exe'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
$broker = 'build-support/local-integration/broker.xml'
mvn.cmd -o -B -ntp -f $broker org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DoutputDirectory=$libs"
mvn.cmd -o -B -ntp -f $broker org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy '-Dartifact=org.slf4j:slf4j-jdk14:1.7.36' "-DoutputDirectory=$libs"
mvn.cmd -o -B -ntp -f $broker org.apache.maven.plugins:maven-dependency-plugin:3.8.1:unpack '-Dartifact=com.github.codemonstur:embedded-redis:1.4.3' '-Dincludes=redis-server-5.0.14.1-windows-amd64.exe' "-DoutputDirectory=$redis"
mvn.cmd -o -B -ntp -pl operator-examples/result-output -am package
python -B -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -o -B -ntp -pl operator-examples/member-aggregation -am '-Pfield-pipeline,member-pipeline' test '-Dtest=ArchiveTest,MemberPipelineIT,FieldPipelineIT' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl worker-service -am test '-Dtest=RuntimeSamplingGraphKafkaIT' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 worker-service/src/test/scenarios/runtime-sampling/reconcile.py worker-service/target/runtime-sampling-graph.txt
mvn.cmd -o -B -ntp -pl operator-examples/field-calculation -am '-Pfield-pipeline' test '-Dtest=JointOutputIT' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl 'worker-service,workbench-service,control-service' -am test '-Dtest=RuntimeSamplingGraphKafkaIT,SamplingGraphIT,SamplingGraphKafkaIT,OutputBranchesIT,ManagedPublicationIT,RuntimeRecoveryIT,RuntimeRecoveryTest,PartitionProjectionIT,PartitionSchedulerTest,StageInboxTest,StageInboxIT,SharedIngressIT,SamplingPackageIT,SamplingSchedulerIT,SamplingCompilationTest,SamplingTrialsTest,SamplingGateTest,OperatorPlanAdmissionTest,PartitionJournalTest,TargetDeliveryTest,DeliveryJournalTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl worker-service -am verify
```

只核验仓库留存证据可运行 `python -B -X utf8 worker-service/src/test/scenarios/runtime-sampling/reconcile.py`。脚本按原始 JSON 行重算输入、状态、交接、前驱和正文摘要，匹配原批证明以及各目标尝试、PUT 和 GET。脚本不连接 Worker 和外部服务。

## 失败与构建记录

Worker 及其依赖的 Maven verify 通过 389 项，含 Worker 171 项，零失败、零错误、零跳过。本轮没有执行全仓 verify。专项采用的 Kafka 运行库 kafka_2.13-4.1.2.jar 的 SHA-256 为 `965af2d9c19be0c169110eb18468a0bee24e24d14071a57c7f8a57bc4d3f990e`，旧路径投影与恢复回归用 Redis 可执行文件 SHA-256 为 `79cd623a9999d75e944e8d2509547ddeee67a2c6c7b88d11d1137eb57fec10a0`。

输出包构建及依赖 131 项、字段与成员管道 10 项、旧版压差消费方 JointOutputIT 1 项通过。跨模块专项共 93 项，执行计划 10、工作台 14、控制 1、Worker 68，零失败、零错误、零跳过。首次回归筛选还列有不存在的 SamplingGroupRunnerTest，未计数，复跑命令已移除。采样组真实回调由压差图及管道测试覆盖。各轮有重叠，分别统计。

在新集群重跑专项后，对仓库与重跑的两份含点原文分别执行独立对账，均确认 37 帧和 16 个唯一效果。另在临时副本的首条来源原文中增加一个空格，对账脚本在 payloadDigest 断言处拒绝。未改动留存原文。

[分轮构建摘要](tests.txt)分别保留通过和失败轮次。最初两次包管道构建编译到正在开发的 Worker，第一次仍缺 RuntimeSamplingStage 和 domain 方法，第二次 PointUpdate 导入有歧义。补全实现、显式导入后重跑。首次多模块回归在 PowerShell 函数中未给模块列表加引号，Maven 将 workbench-service 当作阶段名，未执行该轮测试。已修正命令。构建原日志在本工作区 `worker-service/target/runtime-lab`，中文编译诊断受控制台编码影响，未重写原日志。
