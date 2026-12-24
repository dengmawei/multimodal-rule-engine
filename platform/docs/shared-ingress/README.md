# 共享读取与按运行交接

[议题 #84](https://github.com/dengmawei/multimodal-rule-engine/issues/84) · [来源解析](../acquisition/kafka-json-verification.md) · [分区事务](../partition-journal/worker/README.md) · [执行池](../worker-execution/README.md) · [联验逐条记录](shared-ingress.txt) · [构建摘录](build-summary.txt)

## 宿主接入

一份 [Subscription](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/SharedIngress.java) 固定一条流、授权摘要、运行用途、各来源分区起点、设备到业务键的映射及目标阶段。一个入口日志独占该运行的这组输入，各目标分区只接收这一个入口产生的有序输入。版本固定路由，宿主从已准入计划和快照提供映射与分区函数。授权摘要由宿主按有效主体、凭据绑定、资源及可读范围生成。只有具备完整原报读取和保管权限的运行才可接入。设备过滤只决定目标，未命中的原文仍会进入运行日志。

1. 在目标集群为每份订阅准备独占的 Kafka 日志，沿用分区事务的主题留存和写权要求。以 `subscription.start()`、`IngressRun.VERSION` 和新许可打开日志。宿主先查清未决原尝试，再构造 [IngressRun](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/IngressRun.java)。实时授权回调必须核对运行意图、用途、有效订阅及当前许可。入口的 `PartitionJournal.Access` 还须在发出前和 broker 收件后核对写权、授权及所保管的原批。拒绝或不可用时抛错。
2. 按运行的可用额度分别调用 `request(分区)`。用 `SharedIngress.group` 合并本轮请求。每个 Key 独占一个 [SharedKafkaReader](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/SharedKafkaReader.java) 及获准的客户端配置。每组调用一次 `pollGroup`，得到各运行的 Handoff，共享同一份解析结果。发起读取的请求撤权时移除该请求，用其余有效请求重新组成一组。空轮询不产生交接。解析失败、超限、越界或来源重建均不前移日志。只允许保持原位置和原文的来源，禁止压缩清理，保留期须覆盖停读与恢复。
3. 读取线程不等待提交。各运行在独立提交额度内调用 `handoff.commit(retain)`，每运行同时至多提交一笔。先持久保管批和完整尝试引用。提交同时保存一条原报及其零至多条 StageInput。已确认才推进该来源分区到原 offset 加一。重读命中相同原报返回 false，异文或不连续的读取起点拒绝。跳过中止事务和控制标记只依据从原起点实际读取的首条可见记录。慢运行可暂不领取，之后按自己的起点补读。物理消费组没有共享确认位点。
4. 每个目标由宿主用当前许可和独立日志注册调度器。目标日志的 `Access.requireAccepted` 调用 `run.requireAccepted(batch)` 复核每条 INPUT 的触发和原文，TIMER 由宿主另行检查。目标输入从零连续编号，按入口日志顺序和订阅内业务键顺序展开。事件携带原文，触发采用单报采样身份，等齐或跨报计算交给目标。每个 [IngressTarget](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/IngressTarget.java) 在独立交接线程调用 `offer`。空结果表示已无新输入，FULL 保留队首，其他拒绝按调度器原因处置。`reconcile` 逐批核对目标日志，返回目标已提交头。
5. 入队只推进内存队尾。入口或目标提交失联时保留原尝试，暂停对应写入，先隔离旧代次再用原引用查证。COMMITTED 从确认头恢复，NOT_COMMITTED 才可重做，UNKNOWN 或材料冲突保持暂停。目标调度器按原许可和查证结果调用 `resolve` 后重新注册。重开时只投递尚无匹配提交的后缀。停机时先停读、等提交和调度停稳，再由宿主关闭读取器、调度器和日志。

## 取证环境及复跑

基线 `4f7aff9`，受测代码 [4acb842](https://github.com/dengmawei/multimodal-rule-engine/commit/4acb842dc18665a8ee1a34ed47296cf1dcfad437)。2026-12-24 北京时间，Windows 11 x64、Temurin 17.0.19、Maven 3.9.10、Kafka 4.1.2。从仓库根目录逐条执行，使用本机已有依赖缓存。环境变量仅供显式 IT 定位独立 Kafka 运行依赖。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$lab = "$PWD/platform/worker-service/target/ingress-lab"
New-Item -ItemType Directory -Path $lab -Force
Set-Content -Encoding ascii "$lab/pom.xml" '<project><modelVersion>4.0.0</modelVersion><groupId>io.gewu</groupId><artifactId>ingress-lab</artifactId><version>1</version><dependencies><dependency><groupId>org.apache.kafka</groupId><artifactId>kafka_2.13</artifactId><version>4.1.2</version></dependency></dependencies></project>'
mvn -B -ntp -o -f "$lab/pom.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies '-DoutputDirectory=libs'
$env:GEWU_JOURNAL_KAFKA_LIBS = "$lab/libs"
mvn -B -ntp -o -f platform/pom.xml -pl worker-service -am test '-Dtest=SharedIngressTest,SharedIngressIT' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-Content platform/worker-service/target/shared-ingress.txt
mvn -B -ntp -o -f platform/pom.xml verify
```

## 样本与实际对账

全量 Maven `verify` 覆盖 23 个模块，909 项测试全部通过。专项复跑 5 项，其中 4 项单测与全量重合，另含 1 项双集群 Kafka 联验。两轮均无失败、错误或跳过。

[单测](../../worker-service/src/test/java/io/gewu/platform/worker/ingress/SharedIngressTest.java) 使用内存日志，检查授权撤销、解析修订隔离、起点分离、保管失败、同位置异文、错运行、缺口、目标队列满载及确认未提交后的恢复。满载时第二笔仍待交接，第一笔提交后按原顺序接续。更换订阅起点摘要或目标历史的原文均拒绝恢复。

[双集群联验](../../worker-service/src/test/java/io/gewu/platform/worker/commit/SharedIngressIT.java) 使用两个本机回环 KRaft 单节点、独立数据目录和随机主题。A 持有原报，B 持有三个运行入口和五个目标分区的事务日志。来源 JSON、授权、分区函数、运行许可、保管回调和计数处理器由测试提供。所有原报时间、温度相同。Kafka 发送、中止事务、读取、调度、提交、换代、重放和查证实际执行。在两次真实提交成功后分别注入异常，模拟应答丢失。

| 来源分区 / offset | 设备 | fast 和 slow 各自的目标 | limited 的目标 |
| --- | --- | --- | --- |
| 0 / 0 | D1 | p1 | 无 |
| 1 / 0 | D2 | p2 | p2 |
| 0 / 3 | D3 | p1、p2 | 无 |
| 1 / 1 | D9 | 无 | 无 |
| 0 / 4 | D1 | p1 | 无 |

- 分区 0 在位置 1 写入中止记录，位置 2 是控制标记。三个运行各自接管 5 条原报，下一物理位置均为分区 0 的 5 和分区 1 的 2。入口序号逐笔覆盖过滤项，目标只为实际命中项编号。
- fast、slow 同授权，5 条记录只需一次遍历。limited 的授权摘要和客户端独立，再读 5 条。对 5 条可见原报，常规读取放大为 10 / 5 = 2，同授权组为 5 / 5 = 1。故障注入多读 1 条，总放大为 11 / 5 = 2.2。三个运行分别读取的理论基线为 15 条。计数取消费客户端实际返回的条数，不含空轮询、网络重传或客户端内部预拉。
- fast 首笔提交丢确认后，原尝试返回 UNKNOWN。第 2 代查得 COMMITTED，逐字节相同的原报重读没有再保管、再提交。slow/p1 首笔目标提交同样丢确认，本地确认头保持 0，其他四个分区完成 8 笔。第 2 代接管后从位置 1 继续，最终 fast、slow 各有 5 笔，limited 有 1 笔。逐项核对目标顺序、计数和 11 个互异的 effectId。效果唯一性覆盖计算提交和交付责任登记，未向外部接收端发送。
- 首次生成样本时，中止事务返回后立即写下一笔，实际位置为 2，预期为 3。复测先等只读已提交的稳定末端包含事务标记，再写固定位置，保留原逐条断言。最终运行记录见[逐条对账](shared-ingress.txt)。

## 影响与后续

本次提供 Worker 宿主组件，复用已有手动分配读取器的 UTF-8 校验、分区写权及调度入口。没有新增服务开关、后台消费任务、数据库迁移或页面。已有单规则读取和原文备份路径保持原行为。入口一报一事务，运行和目标日志采用有界运行的全量回放，内存索引随历史增长，单笔扇出总量还受日志编解码和 Kafka 消息大小限制。没有验证长历史容量、跨机网络故障、多副本容灾、外部鉴权、持久保管服务、HTTP 接收端、浏览器或代理。

后续 C51、C70 接入正式宿主时要独立配置读写额度和保管介质，核对有效授权、代次、来源保留期与审计记录，按目标确认头查证恢复。长期运行还需验证索引回收与检查点衔接，不能依据最快运行的进度清理慢分支责任。
