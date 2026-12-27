# 逻辑分区与换键规划验证 · #142

2026-12-27，北京时间。仓库 `dengmawei/multimodal-rule-engine`，子工作区 `m3-c79-partition-planning`，分支 `dengmawei/m3-c79-partition-planning`。开工时工作区干净，远端无同名分支，HEAD、origin/main 和远端 main 同为 `04bd3a4ceb4551ecc1b81d8780301d3c348f6c0f`。

- 直接前置 #136 已关闭。代码 `cad97266a95968ffa6234d51e03a4021920d876a`、[协议复测](../contracts/RuntimeVerification.md) `9e3e5bead381f782f3693360fcdb278b6b2bd5fd` 已经 #187 合入 `bd615e588decdce776e8d1981d8c94adc9c8ed19`。该合入点是本分支祖先。运行 v2 原向量及提交契约到开工基线无差异。
- 本次代码、测试与固定样本提交 `87933809764a3631c857f0e0915a8672eaf03f7c`。本记录单独提交。尚无集成提交，协调端合入后补记同候选和主线回归。
- Windows 11 amd64，Temurin 17.0.19，Maven 3.9.10，项目 0.1.0-SNAPSHOT，Jackson 3.1.8。父 POM 与模块 POM 的 Git blob 分别为 `a320b60afbcf7c85489b029e3000d6c0f9226acf` 和 `1937de62054a5614736d893e43c036dc456b2eb8`，未修改服务配置、数据表、SDK 或原计划格式。

## 使用边界

[PartitionPlanner](src/main/java/io/gewu/platform/plan/PartitionPlanner.java) 在发布前接收已验证的带键阶段、固定成员、资源需求和各分区预算。既有采样图用 `Request.forSampling` 从图提取全部交换边和成员关系。单机组已授权快照可用 `Exchange.toGroup`。其他图由编译端提供同版键域、关系摘要与完整映射，调用 `request.requireGraph(plan)` 核对计划指纹、阶段顺序、键定义、节点资源下界和边覆盖。无键入口与终端沿用原计划。关系及测量的真实性、授权、窗口数量和额外状态开销由提供方核实。

1. `compare(request)` 给出稳定方案，有可信测量时再给出负载方案。稳定方案使用 `PlanningFingerprint.of("business-key-partition-v1", [键域, 键值])` 的前 64 位无符号数对阶段预算列表长度取余，编号从 p0 开始。无采样阶段只用稳定方案。采样缺项拒绝，不用零值补缺。
2. 负载方案按更新率 ×（每次计算纳秒 + 扇出 × 单份输出纳秒）降序安放整键，同成本按键的 ASCII 顺序。先排除能力、状态字节、计时器预算不足的分区，再取累计成本最低者，同载时编号小者优先。贪心无法继续时报告首个冲突键，不推断所有可能分配均无解。没有可冻结的部分路由。
3. 运维选定方案后用 [LogicalPartitionPlan](src/main/java/io/gewu/platform/plan/LogicalPartitionPlan.java) 的 `freeze(request, strategy)` 生成 `logical-partitions-v1`。内容含四种偏好之一、审定的并发数、键语义、交换关系、原始资源依据、完整逐键分配和用量。保存规范 UTF-8 载荷并在发布记录中独立持有摘要。装载时 `read(expected, payload)` 校验原文及同版重算结果，随后核对逻辑图。更改分区数或映射需另发版本。
4. 运行时仅查 `partition(stageId, key)`。宿主按逐笔计算下标和实际输出摘要调用 `handoff`，把交接放进同一个 RuntimeCommit。提交前用 `requireFrame` 核对归属、路由和顺序，另由运行协议核验写权、前驱和原文。未知时查原提交。确认后调用 `RuntimeJsonCodec.transfer`，按完整上游边界与交接序号去重。宿主仍负责输出完整性、同一目的的多个端口载荷、跨来源接管序及下游进度。

## 受控样本和实际结果

[规划测试](src/test/java/io/gewu/platform/plan/PartitionPlannerTest.java) · [交接测试](src/test/java/io/gewu/platform/plan/LogicalPartitionPlanTest.java)

| 路径 | 预期 | 实得 |
| --- | --- | --- |
| [规划快照](src/test/resources/partition-planning/v1/snapshot.json) | 默认均衡，二分区整键，摘要覆盖依据和结果 | BALANCED，计算并发 2、提交并发 3。P101→p0，P102→p1，二者都交给 G1→p0。SHA-256 为 `a9ce18eaab7dc7183b7c875966d90d599518220de067057b9377cfa0e3809394`，改路由后沿用原摘要、替换摘要和改未知版本均被拒绝 |
| [冲突计划](src/test/resources/partition-planning/v1/conflict.json) | 两键各占 32 字节和 1 个计时器，单分区仅有 64 字节和 1 个计时器 | P102 到达时稳定方案报 PARTITION_TIMER_LIMIT，负载方案报 NO_FEASIBLE_PARTITION，二者均无路由。另验能力不足、状态不足、扇出影响成本、运算溢出、关系重复和范围外新键 |
| 100 个键、8 分区、每秒 5,000 次等成本更新 | 均匀、八个热点、单热点的最忙分区分别为 650、635、2,030 | 三项相符，反转成员顺序得到相同方案。每次分配恰好 100 个不同键，合计 5,000。仅代表规划模型 |
| [运行向量](../contract-json/src/test/resources/runtime/v2/) | 原提交、原键和触发不变，未知时不能转交 | commit.json 中 temperature/p0 的 unit/U01 经规划得到 aggregate/p4 的 site/site-a。lookup.json 的 UNKNOWN 抛 UNCONFIRMED_COMMIT，确认后按序号 0 与 transfer.json 全字段一致 |
| 双泵实时均温 | 首报缺 P102 等待。接管次序相同时每次替换，身份与结果独立于分区和偏好 | [两泵快照](../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json) 与[前四份读数](../build-verification/src/test/resources/group-temperature/v1/readings.jsonl)，有效期 15 秒。1/2/4/8 分区 × 两种策略 × 四种偏好，同时调整并发，32 组均保持序号 1～4、等待后 25/30/35 ℃、三个独立且跨组相同的输出身份 |
| 同键有序和换键 | 源、目标均为 p0 时仍产生可靠交接 | 同泵两次触发在原帧按序登记，序号 1 保留原泵、第二次触发和 G1。调换交接顺序、伪造目的分区、错源、无边和未触发均拒绝 |
| [旧采样计划](../docs/sampling/compilation/frozen.json) | 保留原摘要，进出口均能到达关联节点，仅成员换机组 | 原 SHA-256 `d0c9e8379dcc843d0aff39f4da30270532353755b4f63283822507289de820c5` 回读和复冻一致。8 阶段 8 边，仅 group.member 把 P101 映射到 G1。缺边、漏报能力和低报状态上界均拒绝 |

## 本机复跑

在仓库的 `platform/` 执行，使用默认离线业务配置，未启用外部服务 profile。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn -B -ntp -pl execution-plan -am test
mvn -B -ntp verify
```

- 开发期间首轮 `mvn -B -ntp verify` 于 08:29:18 结束，使用补充旧图兼容用例之前的模块制品。前 22 个模块成功，最后一个模块 build-verification 的 58 项里有 1 项错误，整轮失败，未到制品集成测试。GroupTemperatureToolTest.queryingAnotherIdentityDoesNotProveTheFault 关闭 JUnit 扩展上下文时，Windows 报 A 目标的 `receipt-target-*.log` 被其他进程占用，无法删除临时目录。该类共 16 项，0 断言失败、1 错误、0 跳过。保留此轮记录，不放宽临时目录清理或业务断言。
- 代码提交上 08:30:07，第一条 Maven 命令成功。contracts 28、operator-sdk 15、contract-json 82、execution-plan 45，共 170 项，0 失败、0 错误、0 跳过。其中 PartitionPlannerTest 7、LogicalPartitionPlanTest 4，原有执行计划测试 34。各轮用例有重叠，计数不累加。
- 同一代码提交于 08:33:33 完成的 `mvn -B -ntp -T 2 verify` 失败。ProcessSupervisorTest 的 cancellationSurvivesSupervisorReconstructionAndNeverBecomesPass 和 deadlineKillsInfiniteConstructorAndRetainsOriginalAttempt 在 JUnit 关闭上下文时均因 Windows 目录占用无法删除临时目录。该类 7 项，0 断言失败、2 错误、0 跳过。下游跳过的模块不计通过。两轮失败均在系统临时目录，未定位占用方。后续改用工作区内的临时目录串行复测。
- 08:35:17，在独立 PowerShell 进程中将 TEMP、TMP 和 `-Djava.io.tmpdir` 指向本工作区 `platform/target/t` 串行执行 verify。ProcessSupervisorTest 的 cancellationSurvivesSupervisorReconstructionAndNeverBecomesPass 仍然报上述目录占用错误，整轮失败。未改仓库的插件验证器、JUnit 配置或清理策略。
- 08:42:46，代码提交 `8793380` 恢复系统默认临时目录后串行 `mvn -B -ntp verify` 用时 7 分 2 秒，23 模块全部成功。按各模块 Surefire 及 Failsafe 汇总，1,016 + 7 = 1,023 项，0 失败、0 错误、0 跳过。含 execution-plan 45、workbench-service 177、control-service 182、worker-service 107、build-verification 58 项及 7 项制品集成测试。ProcessSupervisorTest 7 项和 GroupTemperatureToolTest 16 项本轮均通过，不据此推断 Windows 文件占用已消除。测试报告在各模块 `target/surefire-reports` 和 `build-verification/target/failsafe-reports`。
- 首次推送回读的代码 SHA 为 `87933809764a3631c857f0e0915a8672eaf03f7c`。开发期间两次远端只读查询出现连接重置，重试成功。最终复测后远端 main 仍为开工基线。

## 联调范围

本轮为本地 Java 与受控样本。真实业务合并、生产发布与外部连接均未执行。C86 需将交接纳入真实提交与防重，按原接管顺序核对阻塞、重放和同键逐笔结果。C87 需用实际包、授权资源及历史测量生成并核对同版请求。C102 需绑定发布摘要和运行版本，核对换权、完整分区迁移和改分区数的停写转换。上述接线后在同一候选上复跑双泵及冲突计划，再核对真实日志、恢复前缀和目标责任。当前测试不覆盖真实持久化、跨 Worker 故障、代理、浏览器或性能容量签收。
