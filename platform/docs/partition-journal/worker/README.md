# Worker 分区批量提交与原尝试查证

[议题 #58](https://github.com/dengmawei/multimodal-rule-engine/issues/58) · [日志与查证记录](journal-evidence.txt) · [单触发历史协议](../README.md) · [采样和交付身份](../../sampling/README.md) · [性能基线](../../point-load/staircase/README.md)

## 给调度和恢复的接口

[PartitionBatch](../../../worker-service/src/main/java/io/gewu/platform/worker/commit/PartitionBatch.java) 把一个执行分区的一批有序事件冻结为一条事务记录。每步保留阶段位置、原触发身份、原文、状态或定时器增删、点更新、下一阶段分区输入和全部目标交付责任。二进制字段沿用 `PartitionUpdate.encode`，交付正文与 `ResultDelivery.payloadDigest` 必须相符。按步骤顺序应用同键变化，删除用空引用，空字节串表示有值。每个 INPUT 占一个连续的阶段位置，TIMER 由宿主提供稳定计划身份，保持阶段位置。两者都可零输出。批次以一次提交递增一个 `commitSeq`。

| 时机 | 宿主操作与约束 |
| --- | --- |
| 接管 | 受信任宿主调用 [KafkaBatchLog.open](../../../worker-service/src/main/java/io/gewu/platform/worker/commit/KafkaBatchLog.java)，传入 Kafka 客户端参数、集群与主题实例及物理分区、受控序号零边界、状态版本、新许可和实时校验接口。每次重开须使用控制侧授予的更高代次。只向有权读取该分区的宿主开放会话。 |
| 提交前 | 宿主持久保留原输入及 `batch.reference()`。尝试号在分区内唯一，完整引用还含写权、完整前驱和覆盖内容的结果摘要。计划版本随分区固定。由提交池串行调用 [PartitionJournal.submit](../../../worker-service/src/main/java/io/gewu/platform/worker/commit/PartitionJournal.java)，保留原引用和代次供完成回调核对。 |
| 权限 | `Access.requireWriter` 核对当前身份、运行意图和写权，`requireAccepted` 依据权威交接记录核对批次的输入、原位置和顺序。异常即拒绝。新业务批在发送前及 broker 收件后均复核。控制面应串行化换权，等待实际隔离和未决查证完成才确认撤权。 |
| 成功 | `Decision(COMMITTED)` 后才安装候选。相同许可和完全相同批次重试可取回原决定。旧许可即使重交历史成功批也被拒绝。恢复从 `committed(seq)` 逐批读到 `head()`，按各自进度处理投影、下游和交付。 |
| 失联 | `Uncertain.attempt()` 保留原引用。原会话停写，查询只答 `UNKNOWN`，关闭会话。宿主冻结分区，先接管并调用 `lookup(original)`，禁止先提交后继。重开失败、日志有缺口或查证超时都须保留未决。 |
| 查证 | 完整引用命中 `COMMITTED` 直接恢复。旧代次已隔离、完整前缀没有原记录且前驱未变时才答 `NOT_COMMITTED`，允许新许可用原输入与原业务身份重新计算，另分配批次尝试号。查到同序号不同内容或前驱冲突时停止并排查。 |

每个逻辑分区独占一份新物理日志，固定事务身份由主题实例 ID 和物理分区决定，禁止其他程序写入或初始化该事务身份。主题须预建，`cleanup.policy=delete`、`retention.ms=-1`、`retention.bytes=-1`，禁止截断、重建或复用旧格式分区。客户端需要读写、事务初始化、主题元数据与配置读取权限。宿主提供连接与授权，本次未新增服务开关、地址或凭据。

重开先隔离旧生产者，冻结高水位，再以 `read_committed` 从起点读到该水位，验证主题实例、换权顺序、前驱、材料和状态版本。换权记录继承提交头，Kafka 事务标记与中止记录不占业务序号。阶段按提交头手动定位，不提交来源消费组位点。当前实现全量回放、内存保留已提交批及身份索引，仅适用于有界运行。合批需同时满足编解码与 Kafka 单记录大小限制。

## 验证范围

基线 `7664da56f1246830e239f63b919f144f192426d2`，受测代码和用例 [5cfa245](https://github.com/dengmawei/multimodal-rule-engine/commit/5cfa2456efd6d6c1a514853742cc32a1b517bd97)。2026-12-23 北京时间，Windows 11 x64、Temurin 17.0.19、Maven 3.9.10、Kafka 4.1.2。前置身份契约来自 `2dc2e52`，性能对照来自 `4c45493`。本次未复跑吞吐基线。

[单元测试](../../../worker-service/src/test/java/io/gewu/platform/worker/commit/PartitionJournalTest.java) 用内存日志模拟撤权、缺批、初始边界变化、错误目标触发、摘要冲突、重复输入、纯定时删除与零输出。位置 53 只写状态，新代次从 54 接续，验证同一计划内的代次交接。未执行生产版本回退。

[真实 Kafka 联验](../../../worker-service/src/test/java/io/gewu/platform/worker/commit/KafkaBatchLogIT.java) 使用独占回环 KRaft 单节点，随机端口和主题，每轮生成独立数据目录。原始位置 700～703、G1 温度、均温及两份目标责任是[预置样本](../../../worker-service/src/test/java/io/gewu/platform/worker/commit/JournalSamples.java)，控制许可由测试提供。提交、隔离、事务回读及子进程退出实际执行。决定后超时由测试在真实提交成功后抛出，未切断网络。

## 实测结果

[Maven 输出摘录](build-summary.txt)中，Worker 与依赖模块的 `verify` 覆盖 9 个模块、203 项测试。显式复测 13 项，其中 12 项与前述构建重合，另含 1 项真实 Kafka 联验。两轮均无失败、错误或跳过。未跑整仓构建。此前一次验证随 IDE 重启中断，表中数据取自重启后完整复跑。

独立消费者均读到位置 20。表中只列业务批，换权记录与事务控制标记另占 offset。对每个可见批逐项比较冻结材料和读回对象。使用错误的主题实例 ID 开启会话时得到 `JOURNAL_REPLACED`。

| 日志 offset | 代次与尝试 | 只读已提交 | 观测 |
| --- | --- | --- | --- |
| 2 | 1 / state | 可见 | 仅更新 P101，下一位置 21，点、下游、交付均为零 |
| 4 | 1 / halt | 不可见 | broker 收件后写入子进程退出 73。第 2 代按原尝试查得 NOT_COMMITTED，仍从 21 计算 |
| 8 | 2 / timeout | 可见 | 决定后注入超时，原会话停写并答 UNKNOWN。第 3 代按同一摘要查得 COMMITTED，下一位置 22 |
| 12 | 3 / old | 不可见 | 收件后第 4 代接管，旧提交被 broker 以 ProducerFencedException 拒绝。新会话查得 NOT_COMMITTED |
| 16 | 4 / winner | 可见 | 同批保留 30、35 两次均温样本，2 次状态变更、2 条点更新、2 份下游输入和 4 份交付责任。重复提交未追加。第 5 代重开确认序号 3、下一位置 24 |

## 复跑

从仓库根目录执行。测试专用环境变量 `GEWU_JOURNAL_KAFKA_LIBS` 必填，指向独立的 Kafka 4.1.2 运行依赖目录，无默认值。下例使用本机已有 Maven 缓存，单独生成测试用 classpath。每条命令成功后再继续。

```powershell
$lab = "$PWD\platform\worker-service\target\journal-lab"
New-Item -ItemType Directory -Path $lab -Force
Set-Content -Encoding ascii "$lab/pom.xml" '<project><modelVersion>4.0.0</modelVersion><groupId>io.gewu</groupId><artifactId>journal-lab</artifactId><version>1</version><dependencies><dependency><groupId>org.apache.kafka</groupId><artifactId>kafka_2.13</artifactId><version>4.1.2</version></dependency></dependencies></project>'
mvn -o -f "$lab/pom.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies '-DoutputDirectory=libs'
$env:GEWU_JOURNAL_KAFKA_LIBS = "$lab/libs"
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn -B -ntp -o -f platform/pom.xml -pl worker-service -am verify
mvn -B -ntp -o -f platform/pom.xml -pl worker-service -am test '-Dtest=KafkaBatchLogIT,PartitionJournalTest,SamplingCommitTest,PointCommitTest' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-Content platform/worker-service/target/journal-evidence.txt
```

## 联调边界

代码可独立合并，未替换现有调度或控制服务日志。正式宿主仍要接入写权复核、输入交接及未决原引用持久保存，核对回调代次，恢复到确认头后再开放领取。后续由 C47 消费下游交接、C49 按目标登记外发尝试和回执、C65 验证检查点及增量恢复。Kafka 中的交付责任只证明已登记。未验证外部 HTTP 实效、Redis、MySQL 控制事务、跨集群、集群故障切换、长历史恢复、浏览器或代理。
