# 隔离试算与计划差异联验（#169）

2026-12-27，上海时间。仓库 dengmawei/multimodal-rule-engine，工作区 m3-c98-isolated-trial，分支 dengmawei/m3-c98-isolated-trial。开工时工作区干净，HEAD、origin/main、远端 main 均为 `ec0535e50c125ee3e32141da2de9ec2cd08d7c29`，没有同名远端分支。代码与用例提交 `068dd6e07b1be1a377f578e0eae3bd9b6fa1974d`。证据提交以 `git log -1 --format=%H -- platform/docs/isolated-trials` 从仓库根读取。联验期间远端 main 已前移到 `9fb2f20695374a866ebb0fcf3e1ed6497ef127e4`。本次未换基线，集成提交和主线回归待协调端记录。

## 直接前置与实际用途

开工核对五项均已关闭，以下提交逐一通过 git merge-base --is-ancestor 对基线的检查。

| 前置 | 合入提交 | 本次使用及复测 |
| --- | --- | --- |
| [C76 #138](../../contract-json/src/test/resources/workbench/VERIFICATION.md) | #188 `04bd3a4ceb4551ecc1b81d8780301d3c348f6c0f` | formatVersion 2 的 plan、trial、report、receipt、review，WorkbenchJsonCodecTest 12 项 |
| [C83 #149](../worker-time/verification.md) | #200 `0483a429c5294bcb56c6c62f6918910b8d8aba51` | 复用 SDK ManagedCallbacks 与 ManagedFrame，对照有序宿主推进和同刻顺序。ManagedTimeHostTest 与 IT 14 项。工作台独立驱动脚本，Worker 仅在测试 profile 引入 |
| [C87 #153](../../execution-plan/OperatorAdmissionVerification.md) | #203 `13ab954433bf46e39108482af34e28ecc2b0dfc1` | Proof.capture 原文、LogicalPartitionPlan、OperatorPlanAdmission.compile 和 preview，OperatorPlanAdmissionTest 10 项 |
| [C91 #160](../../operator-examples/window-aggregation/verification.md) | #206 `9ab5eff90dbcf04e519a948e8b879f738616951b` | 发行包的窗口统计、同窗关联规划器及工厂。ArchiveTest 和 WindowTest 10 项 |
| [C92 #161](../../operator-examples/sustained-alarm/verification.md) | #208 `423c100c7cd6f8cc2ba9b5ba4dabafc1e4807815` | 具名条件与持续告警，AlarmArchiveTest 和 AlarmLifecycleTest 12 项 |

本地 Windows 11、Temurin JDK 17.0.19、Maven 3.9.10、Python 3.11、平台 0.1.0-SNAPSHOT。工作台 [Nacos 模板](../../config-examples/nacos/workbench-service.yaml) git blob `5138f771ee07188e3290cd166071cbcaa1112c04`，application.properties `1c57923b7dfdb39131c5684d5761267fe75912b2`，V008 `4f7c4fee5cd0c0c6c5132196d6dc22533c05648b`。开关默认关闭，未发布在线配置。临时只读材料按用户和图修订授权，见[接口与配置说明](../../workbench-service/isolated-trials.md)。运行时目录只应包含受控脱敏样本和运维批准的可信程序。

| 1.0.0 ZIP | 本轮原文件 SHA-256 |
| --- | --- |
| window-statistics | `8d74d42ff3a7e6dd03e865bf19fb45dfddc34574b164de87880e92aaa2cfbe6c` |
| same-window | `318d9a873108ef08a4d326b44090852996655e0bd38a2d6e8c01d20856244e01` |
| named-condition | `d4d70c753b9fbe597a5ec6efaa1745fc7b2e3334eb5607d9b84114ab7bc00d75` |
| sustained-alarm | `736ca4ef64ba0e7ad5ff1a89d056995f29f51ace1bdb23e2f69b1834b1f4a4c2` |

## 受控验证与结果

[TrialReplayIT](../../workbench-service/src/test/java/io/gewu/platform/workbench/preview/trial/TrialReplayIT.java) 将[泵组 v2 动作](../../build-support/local-integration/pump-samples/v2/)转换为两条链的输入。预期取自[逐时对照 CSV](../pump-samples/v2/)，只断言本题的窗口终值和告警转换。独立试算的命名空间、报告 ID 与事件 ID 会变化。各示例的工作台库独立，接入同一环境时每个新请求须给新号。

| 场景 | 预期 | 观察结果 |
| --- | --- | --- |
| unit-temperature-on-time | 10 秒窗口均值 28 | STRICT、TIMELY 连续及重启均为 28 |
| unit-temperature-late-reading | 5 秒读数于 12 秒接管，严格等待进度，及时截止后不补改 | [严格请求与输出](window.json)在 9 秒重开，13 秒推进后输出 28。及时路径输出 26 并计一次 LATE。连续与重开相同 |
| alarm-interruption | 缺值中断候选，110 秒触发、200 秒恢复 | [告警请求与输出](alarm.json)两次重开，严格与及时、重开与连续结果一致。同周期 ID，转换事件 ID 不同 |
| 边界与终止 | 墙钟不能代替进度。合法零值可通过，预期不符不能通过 | 只有 CLOCK 且有缓存时 WAITING，零值 COMPLETED，反例 FAILED。倒退时钟、错误边界类型拒绝 |
| 限额与材料 | 不得交部分成功 | 第 65 个未排空事件、单键状态耗尽、输出过量分别命中 BUFFER、STATE、OUTPUT 限制。其后正常脚本通过。丢失引用、其他阻断诊断、篡改摘要及非隔离输出均拒绝 |
| 查证、权限与版本 | 同号同文取原报告，同号异文拒绝，旧修订不能接纳新号 | 回环 HTTP 破坏 ZIP 后原号仍返回同一报告，新号 409。MockMvc 检查无身份 401、查询串 400、拒绝 403 无查证线索、模拟数据库异常 202 UNKNOWN / LOOKUP |
| 发布复核 | 首发和计算改变重试算，纯展示可保留，目标独变须四项核实 | 接口首发 RETRIAL、无差异 409、[仅标题变化](review.json) KEEP、同标识脚本改变 409。决策单测覆盖计算变化 RETRIAL、无证明 RETRIAL、四项证明和通过报告齐全才 REUSE |
| MySQL 8.0.46 / InnoDB | 同一主体请求只得一份持久报告，换连接池能查，跨主体不可查 | 独占新库从头执行至 V008。TrialStoreIT 1 项通过，两线程并发同号同报告。真实图头从 1 改到 2，旧修订写入冲突，换池回读原报告 stale=true。其他主体按请求和报告均查不到 |

[TrialJournalIT](../../workbench-service/src/test/java/io/gewu/platform/worker/commit/TrialJournalIT.java) 在独占 Kafka 4.1.2 建正式协议的非空分区日志，用两个回环 HTTP 接收端确认原有效果。再启动回环 Tomcat MVC 访问计划、试算与输出接口，分别执行窗口及告警链。两个试算后在原写者核对完整快照，再关闭并更换写者重开日志，重新读取提交、状态修改、点、下游记录、交付状态及两端效果。[实际前后 JSON](journal.json)中 before 与 afterTakeover 结构相等，程序还断言原写者采集的试算后快照一致。

| 对照项 | 试算前 | 试算后 | 重开后 |
| --- | --- | --- | --- |
| G1 的 P101、P102 状态 | 10、40 | 10、40 | 10、40 |
| mean 点、下游载荷 | 25、25 | 25、25 | 25、25 |
| 提交号、下一位置 | 1、22 | 1、22 | 1、22 |
| 帧摘要前 12 位 | 1043208461fc | 1043208461fc | 1043208461fc |
| A、B 请求及效果 | 各 1 次、各 1 份 | 各 1 次、各 1 份 | 各 1 次、各 1 份 |
| 回执 ID | saved-A-1、saved-B-1 | 同前 | 同前 |

## 复跑

在 platform 下，先按[独占 Kafka 依赖说明](../partition-journal/worker/README.md)生成 worker-service/target/journal-lab/libs。Maven 离线命令要求本地依赖已齐备。MySQL 脚本仅在 Windows 使用本机独立发行版，传入 mysqld.exe 的绝对路径，另建临时数据目录、回环端口与一次性凭据，不连接已有库。

```powershell
mvn -B -ntp -o verify
python -B -X utf8 operator-examples/result-output/package-operator.py
$env:GEWU_JOURNAL_KAFKA_LIBS = (Resolve-Path 'worker-service/target/journal-lab/libs').Path
mvn -B -ntp -o -pl workbench-service -am test '-Dsampling.trial.joint' '-Dtest=TrialJournalIT,TrialReplayIT,IsolatedTrialTest,ManagedTimeHostTest,ManagedTimeHostIT,OperatorPlanAdmissionTest,WorkbenchJsonCodecTest,SamplingTrialsTest,SamplingTrialJointIT,SamplingCompilationTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn -B -ntp -o -pl workbench-service -am test '-Dtest=TrialReplayIT,IsolatedTrialTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 workbench-service/src/test/isolated_mysql.py $env:MYSQLD_EXE
```

代码提交后于 18:40:11 完成最后一轮 joint，契约 12、执行计划 10、Worker 14、工作台联验 26，共 62 项，失败、错误和跳过均为 0。联验输出在 workbench-service/target/trial-{window,alarm,journal,review}.json。此处样本取自最后一轮，仅作 UTF-8 缩进，未替换业务内容。报告见各模块 target/surefire-reports 和 target/failsafe-reports。带 joint 的命令用 test 阶段，保持 Worker 测试类路径。

## 失败记录与范围

- 首次来源夹具使用错误的变更模式，被输出契约拒绝。修正为输入样本的追加模式。一次夹具局部变量重名在编译期失败，已改名。单来源洪峰先打满 SDK 状态，现将其独立映射为 413，另用双来源同步排窗触发输出上限，两条路径都保留断言。
- 旧采样专项首次缺 result-output.zip，三个用例均在准备时失败。按原说明单独打包，摘要 `ad573b5d141fba337bdb6ba6fc2a281dd99fe977240ee5ddcc122bf9ff0683d5`。18:35:38 跨模块专项 61 项全部通过，其中采样编译 11 项、原采样及联验 6 项、新试算 8 项、直接上游 36 项。随后新增跨修订标题及脚本复核，18:36:27 定向复跑 8 项全过。两轮有重叠，不相加。
- 本轮实际全量命令加了 -T 2。28 个模块成功，工作台测试 179 项通过。build-verification 在工作台 JAR 写出前运行 ArtifactsIT，发生 1 个缺文件错误和 1 个存在性断言失败。单独离线运行未带 -am 时缺 service-http，未进入测试。制品齐备后执行 `mvn -B -ntp -o -pl build-verification -am verify`，18:38:26 八个模块全部通过，其中工程检查模块 58 项单测与 7 项 IT 通过，包括原 ArtifactsIT 四项。全量并行首轮仍记失败，未改动工程校验，建议复跑采用上面串行命令。
- 试算宿主只接受两条受控链，单次脚本内重建实例和保留帧，不承诺进程中断后续跑。报告持久化与 Kafka 换写者恢复分开验证。工作台鉴权、保存意图、在线引用查证、来源及资产授权由受控夹具提供。MySQL 专项使用真实图头、快照及报告存储，HTTP 专项使用内存报告库。未接现场来源、生产控制面、浏览器或代理。
- 旧正式宿主的阶段形状不支持这两条三节点链。仅该能力诊断允许独立试算准入，原保存诊断和发布资格不变。联调需用真实保存图和获准的原文、样本、绑定替换夹具，核对新修订失效与撤权。控制侧目标复核尚未接入，目标独变不复用。FE25、C103 在同一候选上复测计划差异、查证和前后对照后再签收。
