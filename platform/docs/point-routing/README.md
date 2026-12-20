# Kafka 多分区与 Worker 机组均温验证

[议题 #18](https://github.com/dengmawei/multimodal-rule-engine/issues/18) · C14 · 2026-12-20 · [本次 Kafka 批次和逐组结果](kafka.json) · [真实链路测试](../../worker-service/src/test/java/io/gewu/platform/worker/ingress/KafkaPointReaderIT.java)

Windows 本机使用 Java 17、Kafka 4.1.2 单节点 KRaft。四个独立 Worker 会话同时读取同一个新建主题，使用相同来源、起点和两份已核对摘要的[资产绑定快照](../asset-binding-snapshot.md)。四次的触发位置、组内序号、成员明细、等待原因和均值逐项相等。G1 更新 10 次、输出 8 次，G2 更新 13 次、输出 12 次。

| 每次最多拉取 | 计算线程 | 本次各非空批条数 | 重读原位置 | 重读新增结果 |
| ---: | ---: | --- | ---: | ---: |
| 1 | 1 | 16 批，各 1 条 | 16 | 0 |
| 1 | 2 | 16 批，各 1 条 | 16 | 0 |
| 4 | 1 | 4、4、3、2、1、2 | 16 | 0 |
| 4 | 2 | 4、4、3、2、1、2 | 16 | 0 |

原始记录以 `分区/offset` 表示。JSON 中的 `polls` 保留每个非空批次的位置，同批按分区列出。两组结果列分别给出组内序号、触发位置与均值或等待原因。每批实际条数可因 Kafka 返回时机而变化。四次的 `resultsDigest` 比较这两列，完整成员明细另由测试直接比较。

## 逐条对账

[原始八条报文](../../build-verification/src/test/resources/group-temperature/v1/readings.jsonl)中 D1 和 D2 分别进入分区 0、1。共享泵 P101 的 D1 驱动端同时进入 G1 和 G2。第二成员分别为 P102 和 P103。表中时间相对首个设备时间，温度均为 ℃。只选 `properties.de`，D4 只保留来源。

| 位置 | 时间差 ms | 泵及读数 | G1 序号与结果 | G2 序号与结果 |
| --- | ---: | --- | --- | --- |
| 0/0 | 0 | P101 10 | 1 等 P102 | 1 等 P103 |
| 1/0 | 0 | P102 40 | 2 → 25 | — |
| 2/0 | 0 | P103 80 | — | 2 → 45 |
| 0/1 | 5000 | P101 20 | 3 → 30 | 3 → 50 |
| 1/1 | 6000 | D4 99 | — | — |
| 2/1 | 7000 | P103 84 | — | 4 → 52 |
| 0/2 | 9000 | P101 30 | 4 → 35 | 5 → 57 |
| 2/2 | 9000 | P103 84 | — | 6 → 57 |
| 0/3 | 10000 | P101 30 | 5 → 35 | 7 → 57 |
| 2/3 | 12000 | P103 88 | — | 8 → 59 |
| 0/4 | 14999 | P101 32 | 6 → 36 | 9 → 60 |
| 0/5 | 15000 | P101 32 | 7 等 P102 | 10 → 60 |
| 1/2 | 16000 | P102 42 | 8 → 37 | — |
| 2/4 | 16000 | P103 90 | — | 11 → 61 |
| 0/6 | 17000 | P101 32 | 9 → 37 | 12 → 61 |
| 0/7 | 17000 | P101 32 | 10 → 37 | 13 → 61 |

前 14 条读完后，四个原会话各经历一次空拉取。再向分区 0 连续写入两条字节相同、时间相同的报文。两个新位置都触发均温。随后保留计算会话，重新打开读取客户端，从三个分区起点重读 16 条，逐条核对位置和重复标记。

## 调度与失败边界

- [KafkaPointReader](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/KafkaPointReader.java) 由宿主传入已授权连接、主题、分区起点和当前读权。手动分配，关闭自动建主题与自动提交，按 `read_committed` 拉取。打开和计算前核对集群与主题实例。来源不符、报文损坏或计算失败时停止本次读取，禁止越过错误。
- [PointMerge](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/PointMerge.java) 在首个非空批次后固定各分区可见末端，首轮为 6、3、5，均不含末端。各分区沿 offset 推进，未读完的分区须先取得队首，再按事件毫秒、分区号、位置归并。某分区需要补齐队首时暂停已有缓存的分区。以消费游标判断到达末端，覆盖中止事务和控制记录留下的空位。越界追加留给下一轮。
- [PointRouter](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/PointRouter.java) 从快照正文、独立引用与有效期固定路由。每条报文解析一次。每组一个串行任务，组间可并行。全部成功才一起替换[逐泵最近值](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/PointGroup.java)、组内序号和会话游标。每次更新先覆盖该泵，全员年龄满足 `0 ≤ age < 15000 ms` 才按泵等权计算。组内序号包含等待，独立于来源位置。
- 顺序保证针对相同的已提交输入前缀。输入应在分区内按事件时间有序。Kafka 没有跨分区全局时钟，归并不会等待未来追加的更早事件。触发时间在组内倒退时拒绝推进。重读识别依赖同一主题实例、按位置连续消费及已消费前缀不可变，游标处还会比对完整读数。
- 本次执行[固定均温规则](../group-temperature-plan.md)的计算部分。宿主在测试 JVM 内构造授权和冻结快照，计划摘要绑定有序快照引用和各组有效期。未启动工作台发布、远程调度或外部交付，不提交 Kafka 消费组进度。跨进程恢复、阶段交接与事务提交分别由后续议题验证。

## 复跑

仓库根目录使用 JDK 17、Maven 3.9.x。真实联验另需 Windows、Python 3.11、[联调依赖](../../build-support/local-integration/requirements.txt)和指向 Kafka 4.1.2 完整 libs 目录的 `$kafkaLibs`。脚本仅在临时目录启动独占回环实例，核对监听进程与集群身份，结束后回收。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -ntp -f platform/pom.xml -pl worker-service -am test `
  '-Dtest=PointGroupTest,PointRouterTest,PointMergeTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B platform/build-support/local-integration/point_routing.py --kafka "$kafkaLibs"
mvn.cmd -B -ntp -f platform/pom.xml verify
```

全量 Maven verify 的 20 个模块构建成功，701 项测试通过，失败、错误、跳过均为 0。其中路由单测 11 项，覆盖两泵输入的全部 64 种分批方式、并发屏障、单组失败整批不前移、同位置冲突、撤权和空读。Worker 可执行包包含 Kafka 客户端 4.1.2 和路由实现，不含资产服务、MyBatis 或 MySQL 驱动。

真实 Kafka 测试另行执行 2 项，均通过，覆盖四种组合及归并途中追加、事务中止、来源错配、非法 UTF-8 停读。核对 `platform/worker-service/target/point-routing.json` 和同模块 Surefire 报告。每次新建主题都会改变来源、快照与计划摘要，逐组结果摘要应保持一致。
