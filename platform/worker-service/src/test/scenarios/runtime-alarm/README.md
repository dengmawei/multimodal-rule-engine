# 机组持续告警五阶段接管复测

对应 #175，生产入口与测试基线 `bbdd920b9287a485301d87d137e0456b1f6eba02`。窗口 HTTP 400 的独立对照见[双端原报复测](../runtime-event/http.md)。

## 接口和失败语义

- 原 `WorkerPreparation.Command` 须持有相同固定会话的 `OPERATORS_PREPARED` 槽。仅 `AlarmPlan` 可进入 `/internal/worker/alarm/`。独立的 `event` 入口不能读取或释放它的预留。
- `format`、`origins` 和 `release` 接收 `EventChannel.Key`，分别返回状态格式、`EventChannel.Prepared` 和原回执。`reserve` 接收 `AlarmChannel.Reserve`，重编冻结计划、精确包、资产、分区和预算，持有五份 p0 原点，重复相同请求只返回原预留。预留不创建写者。
- `advance` 接收 `AlarmChannel.Start`，返回 `AlarmChannel.Result`。原报和标记接管前、派生推进时及返回前经 `/internal/control/runtime/alarm` 复核固定会话、整份请求和授权。分区另走原生 v2 写权、意向和查证协议。派发不确定时本会话拒绝再算。未决先按原代、同一候选摘要查证，查清后才可换代。
- `AlarmIngress` 将每个 `VERIFIED_MARKER` 同冻结成员、设备、物理分区和实际读到的 Kafka 前缀对照。每条标记须在该设备已有实报后按签发位置交接。进度使用所有必要设备的最小值，空轮询和运行时钟不能产生进度。返回的 lanes 逐成员列出实际设备、已读物理右界和各自进度。
- 来源日志按每笔原报或标记登记。只有全员最小进度前进才交接严格早于它的原报。同刻原报按接管顺序逐报更新机组快照。持久化的队列与已确认来源输入共同构成恢复依据。重启先复核整个前缀和各阶段长度，再补缺失的派生批次。
- 派生阶段按一次进度一批，包括只结算到期动作的批次。每个输入携带已确认前驱批次、原标记及逐条交接引用。每次交接的负载就是 `EventRecordJsonCodec` 原始 UTF-8 字节。只有固定的 `mapping.in` 能按 `RuntimeJournal.lookup` 的已提交原批和 `AlarmChannel.mapping` 复建来源 trace。结果和计数只随本次运行返回并审计，所有目标列表为空。

## 实测与受控边界

本轮算子包构建及生命周期测试通过 16 项，Worker 专项通过 50 项，Worker 与依赖的 Maven verify 通过 389 项，其中 Worker 171 项。三组均无失败、错误或跳过。普通 verify 与专项存在重复覆盖，不能累加。窗口和压差对账输出附在 tests.txt 末尾。

[AlarmGraphKafkaIT](../../java/io/gewu/platform/worker/commit/AlarmGraphKafkaIT.java) 使用真实 Kafka 4.1.2 单节点、独立回环端口、随机主题和临时归档。五个 ZIP 来自本轮 Maven 构建，原始摘要在 [alarm.txt](alarm.txt) 的 packages 行。配置取自工作台 `scenario-forms.json` 的 ALARM 段。实际运行各包的发现、规划、精确取材、加载和执行。Worker 入口走 MockMvc 与正式请求编码，生产回调客户端另连真实 HTTP 回环，核对请求原文、授权头、响应摘要与拒绝。

[AlarmGraphFixture](../../java/io/gewu/platform/worker/host/AlarmGraphFixture.java) 使用受控安装目录、包服务回环、授权与签章。测试控制对象核权并登记意向，受控签发 22 条逐设备进度。测试重建命令槽、宿主和 Kafka 写读者，保留原归档及控制登记。没有启动四服务、验证正式签发机构、跨机器迁移、浏览器、数据库或真实外发。工作台及控制联验另行记录。

- D101、D102 同一 Kafka 分区，双端完整原报共 15 条，驱动端 de 为所选温度，nde 也须存在。0 秒首次齐员，40 秒仅 D101 更新，D102 达到有效期右端，快照缺员且均值为空。50 秒重新齐员。110 秒触发，150 秒中断第一次恢复，170 秒重新计时，200 秒恢复。两个动作引用同一 episodeId。110、200、3600 秒均只追加证明。
- 3600 秒计数为触发 1、恢复 1、转换 2。映射没有泵标识，工作台 DISTINCT 项 `groups` 返回空和 `MISSING_OBJECT`。无虚构泵数。
- 独立 read_committed 回读物理分区 0、2、4、6、8，五阶段帧数为 37、11、11、11、11，交接数为 15、15、2、2、0。末帧原件与返回证据完全一致。丢确认发生在持续告警分区第 6 帧已经写入 Kafka 后。重投、原代恢复和换代恢复合计仍只登记 81 帧。
- 保留首次失败 `ATTEMPT_MISMATCH`。初测直接用更高代次接管未决批次，原协议拒绝，后续作为独立拒绝断言保留。另覆盖错源、设备冒用、缺成员证明、写者错位、撤权、错边、改动原字节和等待空轮询时失权。详见[筛选测试输出](tests.txt)。仅保留错误类型和内部位置，不记录令牌和授权请求。

## 复跑

从 platform 目录运行，先按[压差说明](../runtime-sampling/README.md)准备隔离 Kafka 库、Redis 和已有压差包。独占测试顺序执行。Maven 常规 verify 不自动执行 IT。

```powershell
mvn.cmd -o -B -ntp -pl operator-examples/sustained-alarm,operator-examples/event-count,operator-examples/condition-routing -am test '-Dtest=AlarmArchiveTest,AlarmLifecycleTest,ArchiveTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl operator-examples/window-aggregation -am test '-Dtest=ArchiveTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl worker-service -am test '-Dtest=AlarmGraphKafkaIT,EventGraphKafkaIT,EventSessionIT,RuntimeAccessIT,RuntimeSessionIT,RuntimeSamplingGraphKafkaIT,SamplingGraphKafkaIT,ManagedTimeHostTest,ManagedTimerTest,RuntimeRecoveryTest,BranchTimelineTest,SharedIngressTest,PreparationLedgerTest,InitialUnitPreparationTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 worker-service/src/test/scenarios/runtime-alarm/reconcile.py worker-service/target/alarm-proof/alarm.txt
python -B -X utf8 worker-service/src/test/scenarios/runtime-event/reconcile.py worker-service/target/event-proof/events.txt
python -B -X utf8 worker-service/src/test/scenarios/runtime-sampling/reconcile_session.py worker-service/target/runtime-session-graph.txt worker-service/target/runtime-session-attempt.txt
mvn.cmd -o -B -ntp -pl worker-service -am verify
```

仅核对本次原件可运行 `python -B -X utf8 worker-service/src/test/scenarios/runtime-alarm/reconcile.py`。脚本按行中保存的原文逐帧核对摘要、前驱、原报位置、逐设备最小进度、交接和失确认候选，独立重算每泵有效期与机组均值，再核对告警实例与计数。
