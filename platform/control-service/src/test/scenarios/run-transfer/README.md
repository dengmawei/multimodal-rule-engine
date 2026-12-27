# 运行准入与完整分区换权 · #173

2026-12-27 北京时间，dengmawei/multimodal-rule-engine，工作区 m3-c102-run-transfer，分支 `dengmawei/m3-c102-run-transfer`。开工干净，未见同名远端，HEAD、origin/main、远端 main 均为 `22171dea9cc721550785b85891b8dd7c364a13fe`。控制逻辑及持久化测试 `e2ce15e62eb1f7faf81522082549990a5a1ba8fe`，精确包探针 `6aa0b3c87741cd9d1139110b403fa4f5037e10c1`。证据提交由 `git log -1 --format=%H -- platform/control-service/src/test/scenarios/run-transfer/README.md` 回读。19:11 远端 main 为 `99672843d3920fe8ccb47d18b35fcb81b2dc9ea6`，新增 3 提交，GitHub compare 未见 control-service 变更。本分支未合入后续变动。尚无集成提交，协调端在同候选联调和主线回归后补记。

## 前置、边界和配置

七个前置议题均由 gh 核对 CLOSED，逐项执行 `git merge-base --is-ancestor <合入点> 22171de` 均返回 0。GitHub 插件要求重新认证，改用本机 gh。首次查 #164 TLS 握手超时，单独复查成功。提交时 Git 提示共享 packed-refs.lock 占用，未操作锁，逐次回读本分支和父提交。

| 前置 | 代码 / 证据 / 合入点 | 本次对照 |
| --- | --- | --- |
| #142 | 8793380 / f6fa381 / c9d2be8 | [冻结分区](../../../../../execution-plan/PartitionPlanningVerification.md)按完整成员展开，移动时不重算路由 |
| #150 | a77bf65 / 9ec4898 / f1ad4c3 | [恢复清单](../../../../../docs/runtime-recovery/README.md)的准确头、通道、动作和交付前缀，原重放和 Redis 实例复测 |
| #151 | a35d4f7 / db69917 / fea59dd | [交付](../../../../../docs/target-delivery/README.md)原尝试及独立写权，未清偿时禁止跨版本接续 |
| #152 | 69a1f3b / a3e64f7 / 47cc186 | [分区执行](../../../../../docs/worker-execution/partition-verification/README.md)和 StageInbox 原接管序、按代次恢复 |
| #153 | f9291b1、6f41ac9 / f59b15d / 13ab954 | [编译准入](../../../../../execution-plan/OperatorPlanAdmission.md)与两阶段绑定，固定组合指纹、包和预算 |
| #161 | 327b62e / 07f9f0c / 423c100 | [原触发和恢复事件](../../../../../operator-examples/sustained-alarm/package/events.csv)同实例，截取触发后状态验证紧急撤权 |
| #164 | 0777721 / a4e6032、ba8e12f / 95e7158 | [原包和宿主](../../../../../operator-examples/meter-shift/verify/derived.md)真实隔离规划和双视图分区编译 |

仅修改 control-service。使用既有数据源、单表 Mapper 和事务模板。[接线、迁移和回退](../../../../ManagedRunLifecycle.md)列明预留和原件保留条件。新增 V046 的 Git blob 为 `1f6eb0ac8d98a72ac19f6745872b24c1b3370eef`。无新增配置键。Windows 11 x64，Temurin 17.0.19，Maven 3.9.10，Python 3.11，项目 0.1.0-SNAPSHOT。父 POM、控制 POM、控制和 Worker 的 application.properties、broker.xml 的 Git blob 依次为 4c174b0、e33992b、4480fe4、9579db6、55d3aae。隔离回环 MySQL Community 8.0.46、Kafka 4.1.2 单节点单副本和 Redis 5.0.14.1。Kafka JAR 和 Redis EXE 摘要分别为 965af2d9c19be0c169110eb18468a0bee24e24d14071a57c7f8a57bc4d3f990e、79cd623a9999d75e944e8d2509547ddeee67a2c6c7b88d11d1137eb57fec10a0。

## 预期与结果

[全仓 verify 摘录](verify.txt)共 29 个模块，按 Surefire 和 Failsafe 的 28 行汇总计 1,227 项，失败、错误、跳过均为零。控制 208 项、Worker 171 项、工作台 177 项，含 8 项工程约束检查。独立 alarm-host 专项 78 项同样通过。持续告警 ZIP 重建摘要为 `736ca4ef64ba0e7ad5ff1a89d056995f29f51ace1bdb23e2f69b1834b1f4a4c2`，区间报告 ZIP 为 `8d12672e405b87320e2e2decd8783b1e35ac1f8f57585cbac17cfc7a517821af`，均匹配前置。AlarmHostIT 走受管宿主，告警归档的 events.csv 与固定样本按行相同，110 秒触发和 200 秒自然恢复共用实例。该专项与控制侧撤权用例分别执行。

[控制库样本](run-transfer.txt)和[定向复测摘录](selected.txt)对应控制 8 项单测及 1 项真实 MySQL 探针。上游专项分别为输出包 3 项、组装 17 项、规划 21 项、工作台 15 项、Worker 43 项，均零失败、错误和跳过。与全仓回归有重叠，不相加。

| 预期 | 实测 |
| --- | --- |
| 同命令只决定一次，越权和改写原意拒绝 | START 得到 v1 两分区，原请求重放同决定，异人拒绝，原号换内容冲突。复用 v1 和最终授权变化被拒。未确认、换包、无槽位、同版变布局均未授新权 |
| 未恢复告警、未结窗口和旧责任各自阻断换版 | 依次得到 OLD_VERSION_OWNS_ALARM、OLD_VERSION_OWNS_WINDOW、PREDECESSOR_OUTSTANDING。解除后同一旧命令仍查到原拒绝。计算未知返回 QUERY_ORIGINAL_COMMIT |
| 只迁完整分区，旧代次隔离 | 两个同修订异号请求并发，恰好一个 MOVE 和一个 CONTROL_REVISION_CHANGED。p0 到 session2 代次 2，保留 A1、W1、attempt1，p1 原许可未变。关闭连接池重建 Mapper 后查到同决定，旧许可拒绝，新许可通过 |
| 受控改分区和逆向接续 | 16 键 2→1，v2 代次 3，退回原指纹时新建 v3 代次 4，1→2，原 v1 许可仍拒绝。独立验证位置 10、动作代次 7。缺键、摘要变更、漏动作、位置回退、汇合前沿冲突、状态契约改变和错误回退指纹均拒绝 |
| 紧急撤权保留责任 | 代次 4 后撤权得修订 5 INTERRUPTED，两分区都不能再登记。另取 #161 触发事件的实例身份，在仍开启时搬移并撤权，原图像和未结交付标记未变，未出现对应恢复事件身份 |
| 所有分支必须有共同边界 | [精确包探针](report-transfer.txt)从原 ZIP 独立隔离规划，line/3 UTC 连续两天，每天三班。首日 08:00 被 NATURAL_DAY 拒绝，次日 00:00 四阶段整组换至代次 2。另用上海 08:00 生产日切和自然日冲突样本验证拒绝，缺失日历分支同样拒绝 |
| 原有恢复、接管与交付保持可查证 | Kafka 42→44 缺帧拒绝，完整前缀恢复到 44，Redis 代次 9 拒绝，10 修复。StageInbox 保留 B1 A1 A2 B2，次代追加 A3，目标 2→5。压差三目标 5/4/2 共 11 效果，原尝试查 1 次，5 个点，篡改反例 4 项拒绝 |

## 复跑

从仓库根进入 platform。使用已配置的离线 Maven 缓存和独立临时目录。每一步先检查退出码和实际执行类，连接、编译、断言或核账失败均停止。只给 MYSQLD 指定已核实的本机 8.0 Windows 可执行文件。MySQL 脚本仅创建临时数据目录、随机端口、一次性账号和测试库，在该库执行原 V046，关闭实例后清理。

```powershell
$lab = "$PWD/control-service/target/lab"
New-Item -ItemType Directory -Force -Path $lab | Out-Null
$env:TEMP = (New-Item -ItemType Directory -Path "$lab/tmp-$([guid]::NewGuid())").FullName
$env:TMP = $env:TEMP
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
$probe = 'control-service/src/test/scenarios/run-transfer'
python -B -X utf8 "$probe/mysql_probe.py"
Get-Content control-service/target/run-transfer.txt
mvn.cmd -o -B -ntp verify
```

按[发布联验说明](../../../../../docs/managed-publication/README.md)准备 Kafka libs、Redis EXE、两项环境变量和压差样本，执行 OutputMappingTest、package-operator.py、field-pipeline 的四类测试及 confirm.py。本次依赖放在 control-service/target/lab/libs。压差生成及上游专项沿用默认 JVM 参数，独立临时目录。再执行以下命令。精确包探针复用 PartitionExecutionTest 的类路径和 control-service 编译输出，额外测试类只写入 control-service/target/report-transfer。

```powershell
mvn.cmd -o -B -ntp -pl worker-service,workbench-service -am test '-Dtest=RuntimeRecoveryTest,RuntimeRecoveryIT,DeliveryJournalTest,DeliveryJournalIT,PartitionExecutionTest,PartitionSchedulerTest,StageInboxTest,StageInboxIT,ManagedPublicationIT,OperatorPlanAdmissionTest,LogicalPartitionPlanTest,PartitionPlannerTest,HttpDeliveryIT,PointTrialsTest,SamplingCompilationTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 docs/managed-publication/verify.py worker-service/target
python -B -X utf8 "$probe/report_probe.py"
mvn.cmd -o -B -ntp -Palarm-host -pl operator-examples/sustained-alarm -am test '-Dtest=AlarmArchiveTest,AlarmHostIT,AlarmLifecycleTest,ManagedTimeHostTest,OperatorPlanAdmissionTest,ConditionTest,ArchiveTest,StaticPackageValidatorTest' '-Dsurefire.failIfNoSpecifiedTests=false'
$alarm = 'operator-examples/sustained-alarm'
if (Compare-Object (Get-Content "$alarm/package/events.csv") (Get-Content "$alarm/target/events.csv") -SyncWindow 0) { throw 'Alarm events differ' }
```

## 失败记录与待联调

- 首轮 Worker 专项共 43 项，ManagedPublicationIT 缺 joint-recovered-1.json 出错，按上述步骤生成原包、压差提交和两档回读，对照 13 步一致后重跑 43 项通过。开发中 Decision、Target 通配导入冲突，增加转换清单后 Boundary 未导入，分别修正后重编通过。未更改上游断言或兼容检查。
- 实际 MySQL 验证的是新增表和控制命令原子性，重开指新连接池和 Mapper，未演练整库升级、数据库进程崩溃或备份还原。真实 Kafka、Redis、回环 HTTP 来自独立上游测试。精确班报包探针使用受控目录、授权、预留和空起点清单。告警实例取自固定向量，计算状态、停领与恢复证明由夹具构造。尚未在同一事务链路上联通实时目录、正式授权、固定 Worker 的停领和恢复、独立交付写权与控制库。
- 同候选需装配 AuthoritySource 和意向保管，实际包撤权、在途查证、持续供数搬移、多机失联及排空后回退均需复测，核对首次有效提交时长、积压追平和未受影响分区。FE26 还需经授权接口投影拒绝和旧版责任，禁止直接返回内部许可。未覆盖正式浏览器、代理、生产服务、容量时长及主线回归，原议题待联调。
