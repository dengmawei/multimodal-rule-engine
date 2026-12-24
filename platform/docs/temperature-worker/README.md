# 冻结均温计划的 Worker 单规则替换

[议题 #86](https://github.com/dengmawei/multimodal-rule-engine/issues/86) · [实测原文、包摘要、控制隔离和对端账本](temperature-worker.txt) · [验收用例](../../worker-service/src/test/java/io/gewu/platform/worker/commit/TemperatureWorkerIT.java) · [构建摘录](build-summary.txt)

2026-12-24 北京时间。基线 `9576e4c4ff8500b003642e23c1bd79478685cdf7`，受测提交 [7b29a35](https://github.com/dengmawei/multimodal-rule-engine/commit/7b29a35f3255f08e212f85dcbd0a429ce8e8b38b)。Windows 本机、Java 17.0.19、Maven 3.9.10，独占回环 Kafka 4.1.2 KRaft、Redis 5.0.14.1。一个来源分区、两个独立 Kafka 事务日志分区、一个 HTTP 目标 A R7。

## 对照与结论

全量 Maven verify 的 23 个模块成功，925 项测试通过，失败、错误、跳过均为 0。控制归属和打包专项 3 项与全量重合，另有 1 项显式实机联验通过。Python 独立核对 4 份 ZIP、3 次写入和 3 份收据通过。硬前置 [#53](https://github.com/dengmawei/multimodal-rule-engine/issues/53)、[#71](https://github.com/dengmawei/multimodal-rule-engine/issues/71)、[#72](https://github.com/dengmawei/multimodal-rule-engine/issues/72)、[#69](https://github.com/dengmawei/multimodal-rule-engine/issues/69) 均已关闭。联验范围限于旧均温图所用的解析、冻结计划、恢复及单目标交付路径。

[原始报文](../../build-verification/src/test/resources/group-temperature/v1/readings.jsonl) 前四行来自 M1。[旧运行记录](../point-transfer/README.md)只供对照。本次用旧 PointGroup 在独立内存中重新求值，不驱动旧控制会话。原样本编号 100～103 在新建主题中对应 offset 0～3。两泵最近值等权，样本有效期为 15000 毫秒，右端点排除。只选 properties.de，忽略同一报文中的 nde。

| offset | 更新 | 独立预期（℃） | M1 重算（℃） | A 实收（℃） |
| --- | --- | --- | --- | --- |
| 0 | D1 = 10 | 缺 D2 | 无 | 无 |
| 1 | D2 = 40 | (10 + 40) / 2 = 25 | 25 | 25 |
| 2 | D1 = 20 | (20 + 40) / 2 = 30 | 30 | 30 |
| 3 | D1 = 30 | (30 + 40) / 2 = 35 | 35 | 35 |

[测试宿主](../../worker-service/src/test/java/io/gewu/platform/worker/host/TemperatureFixture.java)取本轮物理来源标识重冻 R1 快照，沿用流修订 1、解析修订 3、组 G1、规则 V3。用独立 ZIP 中的 Planner 生成节点，按旧图三条边组装 ExecutionPlan，经 ExecutionPlanCodec 冻结和读回。目录授权、验证尝试、持有与控制许可由夹具提供。运行时 [TemperatureChain](../../worker-service/src/main/java/io/gewu/platform/worker/host/TemperatureChain.java) 复核 SDK、快照、节点、目标及包摘要，逐包加载 1.0.0 的 point-input、member-association、set-mean、result-output 工厂。样本包摘要不参与校验。替换均值包为 1.0.1 或把 A 改绑到其他对端均在取数前被拒。

[TemperatureWorker](../../worker-service/src/main/java/io/gewu/platform/worker/host/TemperatureWorker.java) 在测试 JVM 内使用真实 Worker 读取、状态句柄、调度池、提交和交付组件。一个会话独占一个 SharedKafkaReader，固定分区手动定位，关闭消费组提交。入口交接日志保存原文和下一位置，计算日志同时提交组状态、进度和交付责任。每个位置至多一项在途计算，批量 1、额度 65536 字节，投影最多落后 2 批，交付最多积压 2 笔、1024 字节。每次达到预期提交头后主动核对 Redis。A 只授予 LOOKUP，最多一次写入。

| 代次 | 故障及交接 | 实测 |
| --- | --- | --- |
| 1 | 第 1 批写入本地检查点和独立清单。第 3 批对应的 30 ℃ 在对端生效后丢响应，随后撤权 | 3 条取数、2 次 PUT、1 已确认、1 未决。撤权后取数被拒 |
| 2 | 删除本轮 Redis 键，重开 Kafka 全前缀并查证原尝试。恢复基点 1 和增量 2、3 | 无来源重读。只对 30 ℃ 原效果、原尝试发 1 次 GET，命中原回执。随后接管 offset 3 并持久保管候选，在计算提交前注入失败。入口下一位置 4，计算头仍为 3 |
| 3 | 查明原批未提交，使用入口保存的原文重做，核对完整候选 | 来源取数 0，计算头到 4，35 ℃ 一次 PUT |
| 4 | 再次从检查点与 Kafka 重开，主动轮询输入和目标 | 取数 0，计算头 4，累计写入 3、确认 3、未结 0。对端 3 个效果、3 份回执 |

[真实控制制品](../../worker-service/src/test/java/io/gewu/platform/worker/commit/TemperatureControl.java)单独启动，指向同一 broker 和主题，故意保留旧生命周期开关为 true，执行归属设为 worker。种入前、撤权后、最终接管后分别核查同一进程。Spring 条件报告排除 PointLifecycleConfiguration 与 PointLifecycleController，旧会话、恢复、驱动和提交路径未创建。线程采样未见 PointSessions 和 Kafka 客户端线程，独占 broker 无消费组。手动分配也可以没有消费组，因此以装配排除为主证据。控制 JVM 未接入生产数据库。另有[开关测试](../../control-service/src/test/java/io/gewu/platform/control/config/PointExecutionOwnerTest.java)覆盖归属缺失、未知、空值和旧模式显式启用。

## 复跑

在仓库根目录使用 JDK 17（含 jcmd）、Maven 3.9.x 和 Python 3.10 以上。按[分区日志准备步骤](../partition-journal/worker/README.md#复跑)设置 GEWU_JOURNAL_KAFKA_LIBS，按[投影准备步骤](../partition-projection/README.md#复跑)设置 GEWU_TEST_REDIS_SERVER。两个变量只指向已授权的本机依赖，不填共享地址。以下命令使用已有 Maven 缓存，每步成功后再继续。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -o -ntp -f platform/pom.xml -pl operator-examples/group-temperature,control-service -am package '-Dtest=PointExecutionOwnerTest,PackageArchivesTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -B -o -ntp -f platform/pom.xml -pl worker-service -am test '-Dtest=TemperatureWorkerIT' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-Content -Encoding UTF8 platform/worker-service/target/temperature-worker.txt
mvn.cmd -B -o -ntp -f platform/pom.xml verify
python -B platform/docs/temperature-worker/check_receipts.py platform/operator-examples/group-temperature/target/packages
```

[独立脚本](check_receipts.py)读取归档记录，按原文重新计算均温，核对请求、效果、原尝试、正文摘要与回执。最后一个参数可省略，省略时只验归档。有参数时用本机重建的 ZIP 逐个核对归档摘要。重新联验的物理主题、端点、计划摘要、效果身份和进程号会变化。连接失败或无本轮成功报告均不能计作通过。显式 IT 单独执行，全量 verify 不启动此环境。

## 影响与交接

- [升级说明](../../config-examples/README.md#单机均温换版和固定回执目标)列出控制归属变更。旧控制模式须显式配置，Worker 启动失败不会回落。该设置只隔离控制侧，不会创建 Worker 授权。未修改数据库、SDK、其他 Kafka 任务和多规则调度。
- 后续 C70 接入真实授权宿主时须持有同一计划、包、来源和目标，按两份分区许可复核实时写权。每次提交前独立持久保管原尝试。先停领、等待释放再换代，查清未决后接续，定期刷新投影、发布已核实的检查点，保留前缀日志。M1 和新链路的触发、输出身份和存储格式有差异，禁止用旧位点直接续新日志或对生产已生效区间重放。
- 本轮用例只覆盖单分区、单组和单目标。目标在回环 HTTP 服务内保存本轮效果，Worker 在同一 JVM 内关闭并重新装配四代会话。未验证跨机断电、真实生产授权、生产数据库迁移、第三方目标跨进程持久性、长时压力、多规则、代理或浏览器。
