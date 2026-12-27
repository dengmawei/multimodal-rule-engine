# 持续告警与自动恢复验证 · #161

2026-12-27 北京时间，仓库 `dengmawei/multimodal-rule-engine`，分支 `dengmawei/m3-c92-sustained-alarm`。开工工作区干净，HEAD 和远端 main 均为 `13ab954433bf46e39108482af34e28ecc2b0dfc1`，远端无同名分支。代码及样本 `327b62eb2479f2381afed0045d2430d2ca71d0ad`，本记录与 [唯一事件](package/events.csv) 独立提交。提交时遇共享 packed-refs.lock 提示，未操作锁，已回读分支 SHA 与父提交。开发期间 main 到 `04a4e203aac0efa2c2653b6aafc88e77526b0617`，本工作区保留开工基线。集成提交和主线回归尚无，待协调端汇合后记录。

## 直接前置与范围

用 gh issue view 复核 #161 正文和三项前置 CLOSED，以下合入提交执行 `git merge-base --is-ancestor <提交> HEAD` 均为 0。

| 前置 | 合入和证据 | 本轮实际使用 |
| --- | --- | --- |
| #149 | `0483a429c5294bcb56c6c62f6918910b8d8aba51`，[时间状态](../../docs/worker-time/verification.md) | IngressRun、ManagedTimeHost、原入口样本、严格进度与及时截止、动作代次和宿主重建 |
| #153 | `13ab954433bf46e39108482af34e28ecc2b0dfc1`，[计划准入](../../package-service/src/test/scenarios/plan-admission/Verification.md) | StaticPackageValidator、OperatorPlanAdmission.compile、目标能力和状态预算正反例 |
| #155 | `6935e43a1fd218d17ebaa4383daaf91deff8dfca`，[判断与分流](../condition-routing/verification.md) | 精确判断包接入，旁路与缺失字段反例，沿用 hot、cool、exclusive 与 85/80 ℃ 边界 |

只新增持续告警模块并登记父 POM。Windows 11 amd64、Temurin 17.0.19+10、Maven 3.9.10、Python 3.11.9、平台 0.1.0-SNAPSHOT、清单 1.1-candidate、node-planning-v1、public-value-json 1。使用 [示例配置](package/example.json) 与 [判断配置](../condition-routing/package/named-condition.example.json)。每键 VALUE 8192 字节，计划按 SDK 上限预留 64 个动作，业务只持有一个槽。联验目标为 STABLE 单分区，受控目录回执、源及审计终点。无部署环境、凭据、存储或其他算子变动。

## 复跑

在 `platform/` 依次运行。专项 profile 使用服务重打包之前的测试类，允许未含筛选类的依赖模块为空，并核对实际执行数。

~~~powershell
mvn -B -ntp -pl operator-examples/sustained-alarm,operator-examples/field-calculation,execution-plan -am verify
mvn -B -ntp -Palarm-host -pl operator-examples/sustained-alarm -am test "-Dtest=AlarmArchiveTest,AlarmHostIT,AlarmLifecycleTest,ManagedTimeHostTest,OperatorPlanAdmissionTest,ConditionTest,ArchiveTest,StaticPackageValidatorTest" "-Dsurefire.failIfNoSpecifiedTests=false"
$alarm = 'operator-examples/sustained-alarm'
Get-FileHash "$alarm/target/packages/*.zip",operator-examples/condition-routing/target/packages/*.zip
Compare-Object (Get-Content "$alarm/package/events.csv") (Get-Content "$alarm/target/events.csv") -SyncWindow 0
$fixtures = 'build-support/local-integration/pump-samples/v2'
python -B -X utf8 "$fixtures/reference.py"
python -B -X utf8 -m unittest discover -s $fixtures -p test_reference_v2.py
Get-FileHash plugin-verifier/src/test/resources/compatibility/periodic-asset-2.0.0.zip,operator-examples/field-calculation/target/packages/periodic-asset-2.0.0.zip
Push-Location plugin-verifier
java -cp "target/runtime/*;target/runtime/lib/*" src/test/resources/compatibility/LegacyRuntimeProbe.java
Pop-Location
~~~

17:14:54 定向 verify 共 248 项，contracts 28、operator-sdk 18、contract-json 82、plugin-verifier 31、execution-plan 55、field-calculation 7、group-temperature-alarm 8、condition-routing 7、sustained-alarm 12。17:16:21 专项 test 共 78 项，计划准入 10、包静态校验 35、宿主时间 13、判断与分流 7、告警 12、精确包宿主联验 1。两轮各自统计，含重复回归，失败、错误、跳过均为 0。v2 参考程序退出 0，两分钟本地及外部冻结输入各 116 笔一致，Python 16 项通过，串泵、漏笔后重投及错窗均按预期检出。

| 1.0.0 精确 ZIP | 字节 | SHA-256 |
| --- | ---: | --- |
| sustained-alarm | 27840 | `736ca4ef64ba0e7ad5ff1a89d056995f29f51ace1bdb23e2f69b1834b1f4a4c2` |
| named-condition | 30906 | `d4d70c753b9fbe597a5ec6efaa1745fc7b2e3334eb5607d9b84114ab7bc00d75` |
| condition-route | 16100 | `f2bfef9016c87b9c1173258967b4fdb125f07e33fd044e9c593703d54a247bc9` |

## 预期与实测

[状态转换表](README.md#状态转换) · [隔离重建](src/test/java/io/gewu/examples/alarm/AlarmArchiveTest.java) · [反例与边界](src/test/java/io/gewu/examples/alarm/AlarmLifecycleTest.java) · [计划编译](src/test/java/io/gewu/platform/worker/ingress/AlarmAdmission.java) · [宿主联验](src/test/java/io/gewu/platform/worker/ingress/AlarmHostIT.java)

| 验证点与独立预期 | 本轮实测 |
| --- | --- |
| [中断原始输入](../../build-support/local-integration/pump-samples/v2/alarm-interruption.json) 与 [独立业务表](../../docs/pump-samples/v2/alarm-interruption.csv)，触发和恢复各一次 | 逐行符合 [十步预期](package/timeline.csv)。40 清计时，50 重计，100 刷新不改起点，110 开启，120 回差不恢复，130 开始恢复，150 仅清候选，170 重计，200 关闭。开启 90 秒。每步换加载器，重演两次结果逐字段相等。事件表在隔离 U01 范围生成，引用 s4 和 s8，共用一个 episodeId，两个不同 eventId |
| [两分钟样本](../../build-support/local-integration/pump-samples/v2/two-minutes.json) 预期 60、105 秒转换 | 以测试均值适配器保留 75 秒两次更新，84.5、79 均传入，60 触发、105 恢复，135 到期后无活动实例和动作 |
| 同刻、失效和重投 | 0 至 15 秒后无接替则候选消失，恰好 15 秒接替仍在 60 触发。恢复计时中留 1 秒缺口，改在 101 恢复。旧动作、重复依据不续期。60 秒同刻先触发后立即恢复。双零秒同刻开、关、再开使用新实例。简单恢复模式 150 先恢复后处理缺测 |
| 多键、成员、冲突 | U02 缺测不影响 U01。AB 换 BC，随后 BC 换 CD，稳定模式在 100/145 秒转换，动态模式在 60/135 秒转换。注入两次双真，两方向都清候选并保留开关，两次 ALARM_CONFLICT。不同定义的实例编号不同 |
| 恢复与版本 | 输出收集器抛错，原工作集保持关闭，重演仅开启一次。已开启时缩短恢复时间报 ALARM_ACTIVE_VERSION_BLOCKED，未写入新状态或恢复事件。只换规则版本时沿用原候选，110 秒恢复，和旧版自然恢复的 eventId 相同 |
| 不支持组合 | 负数、小数秒、同名判断、点或窗口累计时长均拒绝。三条分流旁路均 EVENT_INCOMPATIBLE，缺成员版本、截止或恢复判断精确定位字段。窗口过程版无事件，终版 120 触发、缺测保持、300 恢复 |
| 能力和包 | 判断与告警两个 ZIP 静态通过，从各自 JAR 子 JVM 规划并隔离实例化。首次缺能力测试错误预期 PLANNING_CAPABILITY_MISSING，实际 SDK 对受管组合返回 MANAGED_COMBINATION_MISSING。改为精确断言该专用错误码且无节点，重跑通过。严格和及时计划均编译成功，缺进度或截止分别报 TRUSTED_PROGRESS_REQUIRED、RELIABLE_CUTOFF_REQUIRED，均定位 /nodes/sustained-alarm/config/policy，无原子恢复报 ATOMIC_RECOVERY_REQUIRED |
| 真实宿主组件与回放 | 共享入口内存日志、受控单键 A、虚拟毫秒，真实 ManagedTimeHost 每步重建，严格两轮逐条相同，及时一轮同样仅 110/200 秒配对。40 跳 90 先处理 50 降温，无触发，随后迟到 40 秒返回 LATE |
| 原件兼容 | periodic-asset 2.0.0 固定原件和重建摘要同为 `369f271c604584cfd0a9d7c8c090ec802253d880cdb35bf47e0fc9746b3c4478`。本轮 SDK 摘要 `50359db5fc4a64406cf7551503690a643189480a679a7a4cf3baf1f5b3a895d6`。原件 ENTRY_OK，改字节副本 JAR_INTEGRITY，错误 SDK 报 SDK_BINDING，均关闭加载器，残留线程 0 |

## 尚需同候选联验

- 固定中断样本未提供逐条有效截止与成员版本。夹具按设计的有效覆盖假设给每次输入 120 秒有效期，成员 D1.D2，缺测明确为 null。真实入口整数样本以 -999 表示测试缺测并在判断前还原。正式链路需实时统计按实际成员集合和最早截止提供 membersVersion、validUntil 与全部失效变化，不能用人数或对外快照代替。
- 包间由测试解码器显式调用具名判断。计划回执与目标授权是受控材料，尚未走部署目录、正式图装配、持久化检查点、Kafka/Redis 换权、真实目标、浏览器代理或负载测试。未跑全仓 verify。真实版本切换阻止和旧版续算仍需控制面编排。
- 后续在同候选由 FE22 核对时间轴和错误边，C98、C101、C102 按完整变化重放，核对交付重试、触发去重、活动状态及故障接管。主线合并、回归、议题和工作区关闭归协调端。
