# 表底差分与班日独立接管复测

对应 #175，Worker 生产提交 `af40325`、`c065c261bfc41aef4cef2142851aec1373867f91`，含共享契约 `af5cca2`。这里只审计表底差分及其报告，未运行功率积分，也未向 HTTP 或 POINT 外发计量结果。

## 结果

四组数值对照[算子基线](../../../../../operator-examples/meter-shift/verify/derived.md)及其同目录的 `reconciliation.csv`。表中帧数依次为 source、delta、shift、day。每份文本保留真实 Kafka 独立回读的提交原文、归档输入、状态与交接字节，按行区分 `frame`、`input`、`state`、`payload`。`packages`、`row`、`marks`、`cutoffs` 和 `result` 可独立核对包摘要、物理样本顺序、受控证明和返回原件。

|输入|三班已知量 kWh|班报例外|日报 kWh|帧数|
|---|---|---|---|---|
|[正常](normal.txt)|86 / 114 / 60|无|260|12 / 12 / 13 / 11|
|[缺班界样本](missing.txt)|80 / 100 / 60|未分配 20|260|10 / 10 / 11 / 9|
|[迟到](late.txt)|80 / 114 / 60|过截止 6|260|12 / 12 / 13 / 11|
|[换表](replacement.txt)|80 / 100 / 60|旧表终值缺失，20 分钟未知|已知 240，总量为空|10 / 10 / 11 / 9|
|[历史输入](historical.txt)|无报告|班支未结 10 件|日支未结 10 件|12 / 12 / 13 / 11|

- 前四组使用受控报告时钟，按 `pump-samples/v2/shifts-*.json` 的动作顺序、采样和到达时刻推进。严格进度推进至采样后 1 毫秒。迟到组的 08:00 读数在班支 08:05 截止后于 08:06 接管，原始区间与边界仍由日支独立接管。班报和日报不能加总，日报也不由班报相加生成。
- 第五组使用系统 UTC 时钟接管同一组 1970 年的正常样本。实际接管已过全部计划截止，封闭记录和取件记录同时保留，不能追填成按时报告。每支 5 个区间和 5 个边界均在未结队列中。恢复前后的首次时刻相等。首轮测试把旧件首次接管与重启后的开始时刻比较，导致测试失败。[原失败摘录](tests.txt) 保留两支首件和重启时间。修正后从首轮开始时刻核对，并逐件核验统计值和恢复一致性。
- 迟到组在班支第 4 帧已写入 Kafka、控制确认前丢失应答，`lost` 行为该次未决候选。原会话重投拒绝重算，重建宿主后按原代次查证再换代，全部阶段仅登记 48 次。换代后旧写者被拒。重复调用须原样返回，撤权后即使缓存命中也拒绝。另测无授权头、错源、错设备、错截止、回调摘要不符及回调拒绝。

## 接口与依据

1. `WorkerPreparationCodec` 编解码固定会话的 `/internal/worker/meter/` 请求。`format`、`origins` 和 `release` 接收 `EventChannel.Key`。`reserve` 接收 `MeterChannel.Reserve`，返回 `EventChannel.Prepared`，同一父命令复用三个精确包，准备四个逻辑 p0。重复预留不创写者，窗口和告警入口不得访问本预留。
2. `advance` 接收 `MeterChannel.Start`。控制端 `/internal/control/runtime/meter` 必须对该请求返回 `Reply(start.digest(), null)`，每个分区再单独核验实时写权。物理日志固定为 0、2、4、6。来源绑定 P1 / D1，计算键 `devices/P1.reading`。`reading` 为浮点 kWh，`rollovers` 按 INT64 线格式编码为十进制文本，首读的 `previousSample` 为空。
3. 逐设备 `Mark` 须与物理消费前缀匹配，空轮询不产生进度。在相同 `nextOffset` 先接管标记，再处理按报告、成员授权的 `Cutoff`。周期按发布日历从起点连续匹配，延迟 300000 毫秒。未到截止时只在会话仍持权时等待，真实接管时间不得提前。
4. 班、日分别按 `FIRST_TAKEOVER` 核验同一笔已提交 delta 原批、路由、序号和原始负载。每支收据保留上游引用、自身上次封闭引用和实际时刻。`MeterChannel.Result` 的 intervals、shifts、days 保留 `EventRecordJsonCodec` 原文。`pending` 中的 entries 与 firstTakenAtMillis 只统计未结队列，earliestTakeover 和 latestTakeover 取本支已确认区间及边界全前缀的最小、最大接管时刻，lastSealed 取本支最后一次已提交截止的接管时刻。没有对应收据时该时间为空。

## 验证范围和复跑

本轮构包测试 5 项、计量专项 2 项、已有路径专项 55 项均通过。Worker 与依赖的 Maven verify 通过 391 项，其中 Worker 171 项。终轮无失败、错误或跳过，常规验证和专项有重复覆盖。

[MeterGraphKafkaIT](../../java/io/gewu/platform/worker/commit/MeterGraphKafkaIT.java) 使用真实 Kafka 4.1.2 单节点、独立回环端口、随机主题、临时目录和独立 read_committed 读者。Worker HTTP 入口走 MockMvc，生产回调客户端单独连真实回环 HTTP。三个 ZIP 来自实际构建，走包内规划器、加载器和运行算子。[安装目录、包服务、签章](../../java/io/gewu/platform/worker/host/MeterGraphFixture.java)、控制端授权、意向登记及故障为受控依赖。重启覆盖同一临时归档上的命令槽、宿主和 Kafka 客户端重建。未覆盖正式四服务签发、真实短班等到期、跨机迁移或数据库恢复。

从 platform 目录按[告警复测](../runtime-alarm/README.md)准备已有压差、窗口、告警包及隔离 Kafka 库与 Redis。安装依赖后顺序执行，常规 verify 不自动运行 IT。

```powershell
mvn.cmd -o -B -ntp -pl operator-examples/measurement-change,operator-examples/meter-shift -am test '-Dtest=CounterSourceTest,ArchiveTest,ReportArchiveTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl worker-service -am test '-Dtest=MeterGraphKafkaIT,MeterSessionIT' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 worker-service/src/test/scenarios/runtime-meter/reconcile.py worker-service/target/meter-proof
mvn.cmd -o -B -ntp -pl worker-service -am test '-Dtest=AlarmGraphKafkaIT,EventGraphKafkaIT,EventSessionIT,RuntimeAccessIT,RuntimeSessionIT,RuntimeSamplingGraphKafkaIT,SamplingGraphKafkaIT,ManagedTimeHostTest,ManagedTimerTest,RuntimeRecoveryTest,BranchTimelineTest,SharedIngressTest,PreparationLedgerTest,InitialUnitPreparationTest,DerivedInboxTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl worker-service -am verify
```

只核对归档可从 platform 运行 `python -B -X utf8 worker-service/src/test/scenarios/runtime-meter/reconcile.py`。脚本核对 224 帧的摘要、前驱、输入位置、上游引用、交接字节、未结队列、封闭与实际取件时刻，并与算子基线逐项比对。告警、窗口、压差原件使用各自对账脚本复核，输出见 [tests.txt](tests.txt)。
