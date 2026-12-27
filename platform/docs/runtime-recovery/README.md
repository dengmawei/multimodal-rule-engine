# 分区检查点与 Redis 恢复 · #150

2026-12-27，北京时间。dengmawei/multimodal-rule-engine 的独立工作区 `m3-c84-checkpoint-restore`，分支 `dengmawei/m3-c84-checkpoint-restore`。启动时工作区干净、无远端同名分支。首次读取 GitHub 连接被重置，使用 HTTP/1.1 复核远端 main 和本地 HEAD 同为 `7b6dc061432ad235b2d6dd41af00d2dd9921a860`。GitHub 插件需重新认证，本机 gh 核对本任务 OPEN，直接前置均 CLOSED。代码提交 `a77bf6595b8164402c24f17d80aebf7a7f1ec684`，本目录单独提交证据，集成 SHA 与合入后主线复测由协调端在同一候选上补录。15:45 再查远端 main 为 `5cfb89c441e9a19828a03d2159e99fea39421ca6`，在 Worker 的 commit 包中，该次主线变化仅把本次依赖的 SchedulerKafka.settings() 方法改为 public，没有并入本分支。

| 已合入前置 | 代码与上游证据 | 本次使用 |
| --- | --- | --- |
| #140，#190 合入 f05d052 | 82d1a1c、7ecc78e，[证据 fdbc947](../../plugin-verifier/ManagedVerification.md) | 按 ManagedFrame 的节点、键、时域、原截止和登记代次复核 |
| #141，#191 合入 610a418 | 0828b28，[证据 b7b49c3](../delivery-journal/README.md) | 原 42 号双目标向量、独立 DeliveryJournal、未结 B 的旧尝试与补确认 |
| #145，#194 合入 7b6dc06 | 83a842a，[证据 ba990d3](../commit-latency/verification.md) | 复用物理日志身份和事务前缀核验，v1 两种写法继续换权回读 |

## 接入与保留

- 只改 worker-service 的 commit 包。宿主先隔离旧计算写者、冻结授权和准确头。v2 计算记录使用独占 Kafka 分区，每条是 RuntimeJsonCodec 的规范 RuntimeCommit，状态正文由原摘要定位并受保护。不得混入 v1 批、交付事件或外发回执。沿用 KafkaBatchLog 的集群与主题 ID、无限保留、起始 offset 0、禁止自动建题和 read_committed 检查。只读恢复不创建计算生产者。现有 v1 的 PartitionSnapshot、投影键、默认批编码、交付日志字节与调用入口保留。
- 以已核实的 Authority、对应原帧、完整工作集和当前交付日志调用 RuntimeCheckpoint.capture。工作集由原包编码，包含乱序缓冲、去重、可信进度、计时载荷和登记计数。retain 在宿主提供的受控目录按摘要写临时文件，强制落盘、原子改名、规范回读后返回 Proof。宿主独立持久发布清单，不能从 Redis 推导。新清单未发布或缺件时保留旧清单、原文及连续增量。无自动清理。单份正文上限 2,200,000 字节，状态 Base64 单字段上限 1,048,576 字符。
- 以受信 Proof 调用 load，再将基点的 delivery() 传给 DeliveryJournal.open。只保留交付前缀引用、扫描头、未决原批和连续释放边界。按原事件序号累积摘要，在写新交付授权前核对基点，随后按原日志继续恢复，保持交付代次独立。即使交付已结清，当前版本仍需完整原日志，释放位置不授权截断。交付未决时只查原引用。
- RuntimeRecovery.restore 要求 Access 每次核实当前授权、固定绑定、头和各通道位置。未知原批必须查原代次、序号和摘要。UNKNOWN 暂停，COMMITTED 核对最终头，NOT_COMMITTED 只返回重新检查资格。逐帧核对完整前驱、CodecRef、位置、状态摘要及动作，纯计时不消耗输入。宿主在调度前按原包解码，用 requireManaged 核对动作。恢复不重新执行历史算子、不派发外部请求。
- RedisRuntimeProjection.publish 按完整分区身份摘要使用同槽正文与独立写权标记，比较完整 64 位代次、许可、计算序号和交付顺序，脚本比较实读旧标记并一次 MSET，回读且复核权限。任何冲突或连接失败均不能宣告追平。副本和标记都丢失时，仍须宿主隔离过期会话并提供实时授权。投影无 TTL。默认服务配置无改动，无新增地址、凭据、Nacos 键或 DDL。

## 复跑环境

Windows 11 amd64，Temurin 17.0.19，Maven 3.9.10，Jedis 7.0.0。工作区下临时卷、单节点 KRaft 单副本、随机回环端口，禁自动建题，cleanup.policy=delete，retention.ms、retention.bytes 均为 -1。Redis 5.0.14.1 使用随机临时口令、禁快照及 AOF，每轮独立启动，关闭时删除口令文件。没有访问共享实例。

| 文件 | 版本 |
| --- | --- |
| worker-service application.properties | Git blob 9579db6a17f0d2ce7c7b545dd5bfcf534dc39936 |
| JournalBroker / SchedulerKafka | Git blob 535cbc4cd439f86d62ded491a392f9f9a86567fe / 910ac546653af08eecf41dbc462e62bba98f15bd |
| ProjectionRedis | Git blob 2a16a65d828ccce9a597efac662a698a91c65e96 |
| kafka_2.13-4.1.2.jar | SHA-256 965af2d9c19be0c169110eb18468a0bee24e24d14071a57c7f8a57bc4d3f990e |
| redis-server-5.0.14.1-windows-amd64.exe | SHA-256 79cd623a9999d75e944e8d2509547ddeee67a2c6c7b88d11d1137eb57fec10a0 |

从仓库根按[分区日志说明](../partition-journal/worker/README.md#复跑)先生成 journal-lab/pom.xml 与 libs。Redis 测试包首次离线提取失败，Maven 报本地没有 embedded-redis 1.4.3。按[本机联验说明](../local-integration/README.md)在线取同版后成功。再进入 platform 执行下列命令，每步需检查退出码。每次 Maven 回归都使用独立的 TEMP 与 TMP 目录。

```powershell
$lab = "$PWD/worker-service/target/journal-lab"
mvn.cmd -B -ntp -f "$lab/pom.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:unpack '-Dartifact=com.github.codemonstur:embedded-redis:1.4.3' '-Dincludes=redis-server-5.0.14.1-windows-amd64.exe' "-DoutputDirectory=$lab/redis"
$env:GEWU_JOURNAL_KAFKA_LIBS = "$lab/libs"
$env:GEWU_TEST_REDIS_SERVER = "$lab/redis/redis-server-5.0.14.1-windows-amd64.exe"
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
function Set-RecoveryTempDirectory {
  $env:TEMP = (New-Item -ItemType Directory -Path "$lab/tmp-$([guid]::NewGuid())").FullName
  $env:TMP = $env:TEMP
}
Set-RecoveryTempDirectory
mvn.cmd -o -B -ntp -pl worker-service,workbench-service -am test '-Dtest=RuntimeRecoveryTest,RuntimeRecoveryIT,ManagedFrameTest,RuntimeCommitVectorTest,DeliveryJournalTest,DeliveryJournalIT,PartitionProjectionTest,PartitionProjectionIT,KafkaBatchLogIT,PartitionJournalTest,PartitionSchedulerTest,PointSubscriptionTest,SamplingCompilationTest,NodeSamplePlanningTest,PointTrialsTest' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-Content worker-service/target/runtime-recovery.txt
Set-RecoveryTempDirectory
mvn.cmd -o -B -ntp verify
```

## 回归记录

[专项摘录](selected.txt)保留 Maven 计数和各轮完成时间。基线 31 项通过，开发中首轮新增 8 项通过。补齐交付引用自身约束后，在代码提交上于 15:46:50 复测 77 项通过，失败、错误和跳过均为 0。其中 SDK 3 项、v2 契约 5 项、工作台编译和试算 17 项、Worker 52 项。Worker 包括 5 项显式进程联验，覆盖交付中断、两种原批编码的隔离和换权、旧投影及新增恢复。跨轮用例重叠，不相加。
15:52:55 [全量 verify 摘录](verify.txt) 的 23 个模块全部成功。按 Surefire 和 Failsafe 模块汇总行统计 1,056 项，失败、错误和跳过均为 0，包含 Worker 124 项、EngineeringGuardsTest 8 项和 PlanningProcessTest 6 项。显式 Kafka 和 Redis 进程联验结果见专项，默认构建不替代它们。

## 验收对照

样本使用 [v2 固定向量](../../contract-json/src/test/resources/runtime/v2/)、[增量夹具](../../worker-service/src/test/java/io/gewu/platform/worker/commit/RecoverySamples.java)、[单元测试](../../worker-service/src/test/java/io/gewu/platform/worker/commit/RuntimeRecoveryTest.java) 与[持久化联验](../../worker-service/src/test/java/io/gewu/platform/worker/commit/RuntimeRecoveryIT.java)。[本轮原始对账](runtime-recovery.txt)保留集群、主题、事务可见位置、基点及最终摘要。集群、端口和主题名每次不同。

| 项目与预期 | 实际结果 |
| --- | --- |
| 真实事务只读已提交帧，固定双目标引用 | 先中止一条无效记录，再提交 42、43、44。清空内存原帧后两次 read_committed 各读出 3 条，物理 offset 为 2、3、4。42 的原摘要与上游一致，交付日志第 6 条对应基点，扫描到 42、连续释放到 41 |
| 副本删除后由完整基点和后续提交恢复 | DEL 返回 1，按原证明读到缺件。交付会话换代重开，核实 42 的基点、43 双输入零输出、44 无输入定时批。新计算代次 10 恢复到原代次 8 的 44 号批，data=11、progress=19，与删除前头、状态字节和两项动作逐项相同。状态摘要 `18ec59e4…`，事件时间截止 20000、登记 1，运行时钟截止 30000、登记 2 |
| 断链、失权应停下且不写缓存 | 独立故障主题只有 42 和 44，实得 PARTITION_REPLAY_GAP，副本仍缺失。再次 DEL 后即使模拟旧写者仍持有效授权答复，代次 9 仍被 Redis 标记拒写，实得 RUNTIME_MIRROR_FENCED。代次 10 重建并回读成功 |
| 未结项续查原尝试，不重发已确认项 | A 已确认、B 未知，各有一次尝试。B 再领取被 QUERY_ORIGINAL_ATTEMPT 拒绝。以原 B 尝试的查证样本补确认，连续释放从 41 到 44。过时交付切点不能再用于投影。新旧两份基点均回读成功 |
| 受控失败不能越过缺件或更换历史 | 非法格式、包摘要变化、输入错位、异许可、同代改截止、工作集摘要不符、前驱缺批、重复、尾部截短、错原批、未决、恢复中换权或交付变化均拒绝。相同扫描头少一次预留或换掉末事件，在新交付授权前拒绝。原尝试已排除时仅交回重新核验资格 |

## 范围与待接线

真实进程验证限于上述隔离 Kafka、Redis 和本地文件。计算写入由测试事务生产者写入规范 v2 帧，工作集由受控本地文件提供。授权、原批判定、SDK 工作集解码样本与外部目标回执受控。没有宣称正式 Worker 图、生产目标、跨机存储、故障时限、持续吞吐、代理或浏览器通过。现有 C82 的 v1 批无 v2 多输入和双时钟证据，单独复测兼容路径，不做隐式转换。尚需正式宿主绑定 v2 写入、受保护原文、控制许可、独立清单的发布和保留策略，按相同样本复测真实接管与恢复后的调度和目标查证。集成与主线结果留待协调端记录。
