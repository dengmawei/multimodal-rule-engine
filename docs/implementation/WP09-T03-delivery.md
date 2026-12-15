# WP09-T03 窗口状态、定时器与可恢复提交

## 交付范围

依据 [S3 工程落地规划 §8.3–8.4](S3工业事件时间与四模板工程落地规划_V0.1.md)，Worker 实现了按业务键隔离的命名空间 VALUE 状态、一次性事件时间定时器和分轮推进。控制面沿用运行父锁核对 RunSpec、Unit 归属、执行代次、许可和提交分支。通常先提交输入位置或待处理水位线，再提交水位线回调、各个到期定时器和发布水位线。定时器轮次可以在原数据流没有新增业务记录时提交。

Worker 每轮使用从已提交帧恢复的工作集。候选帧同时携带状态增量、定时器注册/取消/消费、输入结算、时间进度和待发输出。回调抛错则丢弃该轮工作集；控制面提交失败则整笔事务回滚；返回结果未知时按原触发身份查帧。控制面持久化帧、Unit 前沿、适用的 Lane 结算和最小审计。只有恢复确认前沿 R 覆盖帧后，才可读取该帧待发输出。

同一阶段已有水位线推进原因时，后续分片进度可以接纳并排队，不能提前结算。最后一个相关 Unit 发布时重新核对目标水位线并在同帧结算原 Lane。阶段水位线输出还须等对应的所有 Unit 发布帧均已恢复确认。

## 存储、协议与能力边界

- 先应用 [V017](../../platform/control-service/src/main/resources/db/migration/V017__task_time_input.sql)，再应用 [V018](../../platform/control-service/src/main/resources/db/migration/V018__task_time_execution.sql)。后者新增 `task_time_execution_head` 和 `task_time_execution_frame`。既有迁移、旧样本执行和旧计划编码保留。
- 控制服务新增 `gewu.time-execution.enabled`，需要同时开启 `gewu.time-input.enabled`。仓库默认关闭，Nacos 模板列明依赖。本次复验没有发布 Nacos 配置。运行已经取得执行权后，停用功能开关不能绕过释放证明。
- Worker SDK 的 `OperatorContext.timers()` 在未准入的宿主默认拒绝。首批支持声明的 VALUE 状态、稳定命名空间和一次性事件时间定时器。操作上下文限本线程的当前回调。控制面的当前实现按 Unit 验证完整帧前缀；每 Unit 上限 4096 帧、16 MiB 帧材料，每 Unit 定时器及代次墓碑计入 256 项上限。限额来自本轮有限运行 profile。
- T04 承接部署后的时间路由、生产形态的一分钟算子包、迟到及坏值的有据结算、有限区间收尾和实际输出交付。T05 承接丢失 Worker 本地材料后的新 owner 接管、旧分支回调拒绝及目标 ACK 故障验证。本轮恢复测试从另一 JVM 读取并验证真实数据库材料，测试归属由生产 Mapper 建立，Worker 算子回调另用宿主测试验证。

## 独立复测

用 JDK 17。在隔离的 `platform` 源码副本执行，避免覆盖演示中使用的制品。真实数据库测试读取已授权仓库外连接配置、使用 T01 真实 Planner 冻结的计划，并在专用数据库新增隔离测试运行。

```powershell
$mvn = 'C:\example\tools\apache-maven-3.9.10\bin\mvn.cmd'
$fixture = '<原工作区绝对路径>\platform\evidence\wp09\t01\point-plan-after.json'
$connections = 'C:\example\config\wp01-t02\connections.properties'
& $mvn -B -ntp -o -pl worker-service -am '-Dtest=ManagedTimerTest,TimeOperatorRunnerTest,OperatorExecutionContextTest,ExecutionRoundTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
& $mvn -B -ntp -o -pl control-service -am -Pcontrol-external '-Dtest=InputProgressTest,SampleIngressTest,SampleCommitPermitTest,SampleRecoveryFencingTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dit.test=TimeExecutionExternalIT,TimeInputExternalIT' "-Dt02.connections=$connections" "-Dtime.input.plan=$fixture" verify
& $mvn -B -ntp -o verify
```

| 验收对应 | 此次复测证据 |
| --- | --- |
| A06-S3-01／E05 | Worker 宿主里验证两业务键、两命名空间、回调失败重试及定时器代次 |
| A09-S3-01/02／E05–E07 | 在 MySQL 写入候选帧后注入审计失败并验证整帧回滚；按原触发身份查询及重试；在 R 前后均由独立 JVM 校验所恢复的帧及前沿 |
| A10-S3-04/05／E05–E07 | 恢复时跳过已完成的水位线回调；定时器以独立触发结算；阶段水位线等待两个 Unit 的发布与确认 |

跨分片回归先在未修复版本复现。Unit A 尚在推进 W60 时，另一分片的 IDLE 被 Unit B 提前结算。修复后，该输入在 A 推进中以及 A 已发布但 B 尚未开始原推进时均被拒绝抢先结算，原推进继续完成。原始失败日志〔本地归档〕

定向 Worker 与协议验证分别通过 6 项和 11 项测试。MySQL 专用复跑通过 21 项定向测试及 2 项真实库集成测试。T03 操作为 `ref-3cfb50bdbece`，两次独立 JVM 分别读到 `stateSeq=4, R=1` 与 `stateSeq=5, R=5`。验证最终完成两个 Unit 的 5 帧和 4 帧。全量 Maven `verify` 通过 445 项测试。Worker 日志〔本地归档〕 · MySQL 日志〔本地归档〕 · 全量构建〔本地归档〕 · 制品摘要〔本地归档〕

QA 用真实 Worker 回调生成候选帧并交给控制面。在三个故意中断点后依次换 JVM，从 MySQL 恢复同一运行。两个设备各执行一次 W 回调，各有两条独立窗口定时器结果，样本值为 31、32、71、72。共核对四个数据效果和两个水位线效果。该联验也在最终控制代码上复跑，操作为 `ref-f7513de75a39`。独立联验〔本地归档〕 · 最终复跑〔本地归档〕 · 末轮输出〔本地归档〕

联验复跑使用 QA 脚本〔本地归档〕 及同目录的两个 Java 夹具。在独立副本以控制模块的 Failsafe XML 和 Worker 的 Surefire XML 提供测试 classpath。原脚本在 `surefire-reports` 查找控制测试报告，复跑时在临时目录给脚本提供该 Failsafe XML 的副本。Windows 中文路径使用直接进程参数；夹具的 permit 与 branch 加入 operationId，保证多次复跑在同一库中仍满足全局唯一性。原始 QA 材料保留。

2026-12-04 补齐一次轮次提交许可。短期许可只留在控制面，将本次 Work 摘要及数据库时钟期限绑定。重复签发不会改变原触发。截止后旧响应不能使用新期限，权威帧末次写入仍以数据库时钟裁决。另验证 R 前捕获为零，R 后捕获按原效果身份幂等入库。取件、许可与捕获回执〔本地归档〕
