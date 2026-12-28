# 受管采样会话与分段观测联验

关联 #175、#148，父运行定位关联 #174。全部时间为本机 UTC+8。原始入口按目标和计算串行执行，不合并不同运行的时窗。脱敏样本及原件 SHA-256 见 [stage-live.json](samples/stage-live.json)。

## 版本和范围

- 从干净的 `b4d438e5` 合入 `32d2adcf`，得到 `240df9fa`。全量 Maven 验证 29 模块、1,283 项。
- `c8de9e5e` 只为具备查看权限且与冻结运行版本、原签发、原槽、服务主体和空间吻合的在权审计父行补图修订及图计划指纹。未使用最新发布，普通采样和已中断替代行沿用各自规则。控制端 32 项专项通过，含错版、跨空间、过期、失权和无会话。合入 FE26 `4327f74e` 后为 `731783b2`，全量 1,285 项。
- `d24cfd8c` 在观察、命令与样本权限核对后，按原运行、主体和本机签发先拒绝缺失、停领或过期会话。有效会话仍逐次重验原图、包、持有、Worker 和分区权限，重验后再核同一签发。控制专项 43 项通过，覆盖取样失权、异主体、重验中撤权，以及失效会话重入不再进入包规划。时长日志仅记计数、耗时及运行关联，未新增对外字段。
- `47765dc5` 以 `d24cfd8c` 为第一父，合入 FE20 `11291c2c` 的四个时序脚本。产品与上轮全量 1,288 项同源。入口按原预算判定，超时后继续诊断，撤权回执、清空和重入拒绝分别打点。原计时单测 7 项通过。
- `90e87a6d` 只对已获准原修订的正式采样重验复用完整成功解析。原图和带目标图分域。全量 1,295 项通过。受控专项含失败后关闭、冷启动、过期、不同主体与服务、材料变化、失权、伪造发现、能力变化、普通规划和非正式入口。工作台测试和构建在 `731783b2` 通过，366 项，保留大分块警告。后续仅合入上述 FE20 验收脚本，产品前端未变。
- `58021490` 分列同步接管和包读取耗时。服务专项 19 项通过。计时使用单调时钟，聚合数值随本次执行结束释放。运行与交付日志的打开包含核权和回放，点端点包含点与订阅日志，入口轮询包含读者开关和请求检查，原报提交单列。回调耗时包含在各阶段内，回放耗时包含事务写者隔离和前缀读取，不能把各层相加。

## 规划等价依据

- `SamplingRecheck` 随服务版本明确列出复核过的六个归档，详见样本 `archives`。清单仅限制适用范围，不能授信。字段组的资产输入、同设备关联和算术，以及成员组的关系和集合统计，发现和解析依据规范配置、冻结资源、实际能力与有序上游。目标发布依据绑定和上游契约，不依赖外部时钟、随机源或可变数据。新的包版本需单独复核，未复核者完整隔离执行。
- 仅工作台按获准原图、修订、主体和图形态创建重验标识。包服务仍逐次认证服务和用户、精确查目录、持有和释放、读取原对象版本、核 SHA 与静态检查、二次解包、检查信任和 SDK。材料指纹使用实际裁剪后的上下文与能力、协议和规范配置，稳定集合次序并排除单次尝试号，保留列表顺序。每次响应绑定当前请求原文及发现摘要。仅本实例暂存成功解析，90 秒、128 项、8 MiB 计量预算，未添加部署配置。
- 按各轮临时包服务 JVM 的直接子进程每约 45 ms 采集一次 `PlannerMain` 启动时刻，脱敏记录冷首轮相对于计划完成的偏移及 POST 后偏移。独立比较原图与扩图逐节点的发现摘要、端口及解析内容摘要，再比全部计划指纹。每轮独立启动，按自然发布、启动和执行顺序，无额外预热。服务日志明确区分 `ISOLATED` 和 `REUSED`，命中不计执行。

## 核算规则

- FE20 的 15,000 ms 从 POST 发完开始，必须在预算内完整收到观测查询响应、位于真实 Worker 执行区间且显示正条数及正等待时间。目标另须完整落入已经落盘但未返回首次回执的区间。预算后的读数仅供诊断。逐条按运行、阶段、分区与授权代次匹配原点，不把已提交帧数用作排队量。
- `storage.validMillis` 控制入口值和点流值的有效期。本轮也是 15,000 ms。实际签发 `Start.until` 取父槽及准入、当前命令授权、受管策略有效期的最小值。诊断样本的 15 秒窗口从该次取样开始，以上时间互不替代。
- 单前驱按本次原报上限交接，每帧独立提交，任一多前驱令整图轮转量回到 1，目标保持 1。Worker 专项 60 项含独占 Kafka、真实回环目标、受控签发。运行中独立读到目标待确认 2、在途 1，结清后清空。复算 7 原点、37 帧、16 效果、12 次 HTTP 请求、恢复用量 5,992 字节。旧多路 `StageInboxIT` 先 B1/A1/A2/B2 再逆序重开补 A3，不重复。本次浏览器未覆盖多前驱整图。
- 生产 `diagnostic-capture-enabled` 默认关闭。受控脚本对两种场景分别验证 `stage_capture` 缺省、false、true 共六组字段选择，缺省或 false 仅有 `payload.value`。额外字段需显式启用，原窗及取样另核主体、字段白名单、观察和样本权限。控制测试覆盖缺字段拒绝和在途撤权。本轮仅用临时隔离身份，没有访问外部目标。

## 保留的失败与诊断

| 入口 | POST 至 Worker，ms | Worker 至首次挂起，ms | 页面及退出状态 |
|---|---:|---:|---|
| target1 | 22,846 | 9,686 | 无预算内窗口，清空见证超时，退出 1 |
| compute1 | 21,217 | 无 | 53 次 404，清空见证超时，退出 1 |
| target2 | 24,512 | 9,494 | 预算外目标积压 2，最老 1,795、2,429、2,952 ms，退出 2 |
| compute2 | 23,512 | 无 | 预算外计算队列为正，退出 2 |
| target3 | 4,650 | 11,876 | 16,526 ms 开始挂起，退出 2 |
| compute3 | 3,540 | 无 | 11,554 与 12,115 ms 内收到，条数 1、4，最老 273、865 ms，退出 0 |
| target4 | 3,095 | 10,135 | 13,390 与 13,964 ms 内收到，条数均为 2，最老 1,907、2,474 ms，退出 0 |

第一轮撤权回执至重入拒绝分别 22,323、20,190 ms。现场抽栈和调用链指向失权后仍重做规划。第二轮拒绝缩到 61、186 ms，第三次取样点击到清空分别 4,639、5,095 ms。首次有效请求仍慢，第二轮计算在 POST 后实测拉起 21 个规划子进程，该轮目标未计进程。第三轮冷原图均为 9 个，扩图压差 15 个、均温 12 个，POST 后分别 16、14 次 RPC 均重新核验材料，复用完成的解析，无新规划进程。

第四轮压差的 6,401 ms 准备包含运行日志 3,001、交付日志 720、点端点 1,063、激活 409、入口日志 233、读取 243、提交 453 ms。十个物理日志总回放 3,346 ms，其中事务写者隔离 1,667、前缀读 336 ms。准备和计算的控制回调分别 169 和 198 次，耗时 2,551 和 2,763 ms。全程共 573 次、7,989 ms。原图和扩图本次原件私有快照共 334 ms、完整静态检查 809 ms、二次解包及配置等准备 390 ms。未复用静态检查或配置快照。

## 同版权限与时序

`6dc515f7` 保留每次读取、提交和外发前的实时核验。入口取当前阶段时已经走计算日志和远程检查，绑定回调只需再核端点和绑定。正式 `RuntimeControlClient` 明确承诺控制端 `PartitionAuthority.checkDelivery` 在 `runs.reserve` 同一事务先锁运行并复核写者，再核交付租约。计算日志同步检查停领、归属、原槽、本地许可检查、许可与前沿。普通适配默认仍分别回查两项，固定会话在每次调用前后检查本地许可。未并发改变接管顺序，未保留跨请求写者。

权限专项在修改中和固定版各跑 60 项。固定版含 HTTP 查验同一边界一个交付请求、拒绝过期代次、计算撤权但交付许可未变、本地停领及结果未知后无新增请求、普通适配逐项检查和独立租约失效。逐项拒绝后没有新增 HTTP 请求或写点。重新独立复算结果同前。全量 29 模块、1,295 项均通过，无跳过。下表按固定版原收据和浏览器记录复算，计时单位均为 ms。

| 项目 | target5 压差 | compute5 实时均温 |
|---|---:|---:|
| 原图 / 扩图重验 | 1052 / 1599 | 996 / 1291 |
| 原图及包 / 会话检查 | 2760 / 25 | 2384 / 38 |
| 分区与交付权核验 | 130 | 94 |
| POST 到 Worker | 3053 | 2671 |
| Worker 至首次挂起 / 挂起 | 9062 / 1502 | 无 |
| 准备 / 执行 / 交付及回读 | 5687 / 3252 / 3187 | 5496 / 4038 / 558 |
| 准备 / 执行 / 全程回调次数 | 114 / 172 / 374 | 99 / 229 / 360 |
| 全程回调耗时 | 5851 | 5451 |
| 通道总耗时 | 15583 | 13042 |
| 合格响应时刻，相对 POST | 12268、12894 | 9425、10074 |
| 相应积压条数 | 2、2 | 1、3 |
| 相应最老等待 | 1534、2187 | 70、721 |
| 首窗结束并清空 | 15295 | 15247 |
| 新窗点击到会话撤权后清空 | 4666 | 4676 |
| 撤权回执至同通道 409 | 129 | 170 |
| 原入口退出码 | 0 | 0 |

两轮均以同版四服务重新启动。压差全程回调从分段测量轮的 573 次降至 374 次。压差、均温冷原图各 9 个进程，扩图分别 15 和 12 个。正式通道 POST 后分别 16、14 次重验命中，没有新规划进程。首个合格响应距 15 秒预算结束分别还余 2732 和 5575 ms。目标挂起前和整个通道完成时间分列，浏览器正读数以同一在途区间为准。两轮只核实有限输入下的实际观测，耗时会随机器负载变化。

两轮均从原运行返回列表、原窗返回节点，事件与时刻一致。原窗查询依次为 200、200、403、200。首窗满 15 秒无样本，第二窗只撤同一主体的样本读取权，查看及启动仍为 200，取样为 REVOKED 且无样本。恢复后新开第三窗，撤权回执在先，页面在自然期限之前清空。服务端已删除窗口时可返回 EXPIRED，原上下文改变时可返回 CHANGED，清空以同次回执、页面卸载和时序共同核实。父摘要按受管中断显示，父实例仍为 RUNNING，原命令仍为 START。

压差 HTTP 两次唯一写入得到 0.7、0.8，独立点订阅确认两条。均温四条输入，HTTP 三次唯一写入得到 25、30、35。每轮各一次 HTTP 原尝试查证。最终各目标积压、在途、未知均为零，结清后的计算排队字段为空。重入拒绝后没有新增写入。

## 复跑与限制

本机 Windows、Temurin 17.0.19、Python 3.11.9、Node 24.14.1、Nginx 1.31.10、Chrome 159.0.8154.113。按隔离入口说明在仓库外指定 `MYSQLD`（8.0.46）、`NACOS_JAR`、`MINIO_EXE`、`GEWU_JOURNAL_KAFKA_LIBS`（客户端 4.1.2）、`NGINX`、`GEWU_TEST_REDIS_SERVER` 和本机 Python 依赖。在 `platform/` 执行，环境中已有 Maven 与 npm 离线缓存。联验要求独占时段，每条命令完成后检查退出状态与证据再进行下一步。

```powershell
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m -Dfile.encoding=UTF-8'
$env:MAVEN_OPTS='-Xmx768m -Dfile.encoding=UTF-8'
mvn.cmd -o -B -ntp -pl control-service -am test "-Dtest=AuditParentObservationTest,SamplingAuditSummaryTest,ManagedSamplingObservationsTest,SamplingArchiveTest,DiagnosticCaptureTest,StageObservationControllerTest,ManagedRunLifecycleTest,ManagedStartDispatchTest" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn.cmd -o -B -ntp -pl package-service,workbench-service -am test "-Dtest=VerifiedMaterialTest,SamplingRecheckTest,HttpPackagePlanningClientTest,SamplingCompilationTest,SamplingPublicationTest,ScenarioPlanningTest,PackageNodePlannerTest" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn.cmd -o -B -ntp -pl worker-service -am test "-Dtest=RuntimeSessionIT,RuntimeAccessIT,RuntimeSamplingGraphKafkaIT,SamplingGraphIT,SamplingGraphKafkaIT,RuntimeRecoveryIT,RuntimeRecoveryTest,PreparationLedgerTest,WorkerRecoveryPointTest,InitialUnitPreparationTest,DeliveryJournalTest,TargetDeliveryTest,SamplingProbeTest,StageInboxTest,StageInboxIT,PartitionSchedulerTest" "-Dsurefire.failIfNoSpecifiedTests=false"
python -B -X utf8 worker-service/src/test/scenarios/runtime-sampling/reconcile_session.py worker-service/target/runtime-session-graph.txt worker-service/target/runtime-session-attempt.txt
mvn.cmd -o -B -ntp verify
python -B -X utf8 operator-examples/result-output/package-operator.py
Set-Location workbench-ui
npm.cmd ci --offline --no-audit --no-fund
npm.cmd run build
npm.cmd test
node --test tests/acceptance/stages/live/timing.test.mjs
python -B -X utf8 tests/acceptance/stages/live/run.py target
python -B -X utf8 tests/acceptance/stages/live/run.py compute
Set-Location ..
python -B -X utf8 docs/managed-services/reconcile_live.py
```

每轮从临时目录读取 `environment.json`、`timing.json`、`settled.json`、`permissions.json`、`browser.json`、`managed-clearance.json`、`service.json` 及同轮代理与授权记录。业务时窗在浏览器端再对照 Worker 起止和原目标挂起区间。服务端在临时目录释放前读取 `sampling-plan`、`sampling-ready`、`sampling-channel`、`sampling-pump`、`sampling-recheck`。摘录只保留业务键、时刻、状态、计数和摘要。摘录复算只校核留存数据，不能替代现场启动。配置摘要随隔离身份和端口变化，未保存身份、认证头、外置配置、原始响应或截图正文。

限临时授权的回环目标和真实本地组件。两图一次性有限输入，不代表持续负载或生产延时保证。本轮无 FE26 直接定位浏览器和计量代理、其他三图、ClickHouse 备份、主线集成或外部生产目标复验。此前五图的适用范围及审计终点仍以 [原记录](verification.md) 为准。
