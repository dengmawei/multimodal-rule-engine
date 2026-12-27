# 版本、样本与边界

[结果与未通过条件](README.md) · [复跑](replay.md) · [双端原协议](../capacity-baseline/protocols.md) · [离线核对](../../build-support/local-integration/temperature_comparison.py)

## 候选

2026-12-27，北京时间。仓库 dengmawei/multimodal-rule-engine，分支 dengmawei/m3-c96-engine-comparison。开工 HEAD 与远端 main 均为 `6935e43a1fd218d17ebaa4383daaf91deff8dfca`，工作树干净，远端无同名分支。代码 `94ce8894b7f0720638b18ffe376f9552399cf90d`。测试证据另提交，可用 `git log -1 -- platform/docs/engine-comparison` 在交付分支定位。尚无集成提交，留给协调端记录同候选复测、合入点和主线回归。

| 已关闭前置 | 代码、证据、合入点 | 本次使用 |
| --- | --- | --- |
| [#135](../capacity-baseline/README.md) | 03870ee、22c6119、a74acab | 复算历史截止、峰值、进程干扰判定 |
| [#150](../runtime-recovery/README.md) | a77bf65、9ec4898、f1ad4c3 | 实例级基点、连续增量、Redis 丢失及隔离旧权 |
| [#151](../target-delivery/README.md) | a35d4f7、3928dff 和 db69917、fea59dd | v2 分目标额度、HTTP 批量原尝试查证和 Kafka 目标重放 |
| [#152](../worker-execution/partition-verification/README.md) | 69a1f3b、a3e64f7、47cc186 | 实际 PartitionScheduler 驱动均温，另测 StageInbox 实例交接 |

四个合入点均在基线内。Windows 11 amd64，Temurin 17.0.19、Maven 3.9.10。父 POM、broker.xml、Worker application.properties 的 Git blob 为 952334b、55d3aae、9579db6。Kafka 4.1.2 主包与 Redis 5.0.14.1 可执行文件 SHA-256 分别为 `965af2d9c19be0c169110eb18468a0bee24e24d14071a57c7f8a57bc4d3f990e`、`79cd623a9999d75e944e8d2509547ddeee67a2c6c7b88d11d1137eb57fec10a0`。计时参数和构建字节指纹见各 environment.json。仅新增 build-support 试验及证据，旧驱动的编译函数增添可选源码列表。没有更改 Worker、服务配置、表或部署。

## 双端流水

沿用 [#130](../temperature-capacity/pipeline/README.md) 的 TemperatureLoad、TemperatureCapacity、temperature_report 与 [阶段计时](../commit-latency/verification.md)。单来源、单执行分区、LZ4、真实本地 Kafka、每批 100 项、每端窗口 2,000 项、独立 HTTP 回环目标。计量前万台分别送一次，满员后每端确认 100 项再等 1 秒。每 10 ms 发 50 条，均匀档覆盖 100 组，单键档全部更新 G0。每一输入产生一个均温结果并对应 A、B 两份独立责任。记录单调时钟，保留原始微秒回执、秒曲线、累计阶段与每批纳秒时标。启用 stages，不启用 reuse-canonical。每档短于单段 100,000 条，不据此评价滚段、长期追赶或故障恢复时间。

精确截止各自按 Kafka 回调、提交返回和两端确认时刻计数。两端已逐笔验证同一来源连续前缀，取短前缀。计划减共同确认拆成计划减回调、回调减提交、提交减共同确认。秒曲线单列，同时刻回调减共同确认的 load 峰值不能替代截止。各端 P99 取含冷却的已确认子集升序第 ceil(0.99 × n) 个，未决只进差额。归一成本有并行和包含关系，不能相加。小时资格和容量判定均保持 false。

## 执行池分档

[独立驱动](../../build-support/local-integration/TemperaturePartitions.java)使用相同计划、设备、输入公式、PointRouter、逐项检查和绑定版本。每档独立 JVM，堆上限 2 GiB，四逻辑处理器，TieredStopAtLevel=1。每个逻辑分区持有自己的路由器、写许可、工作副本、内存日志和 HttpDelivery，两个目标各一个驱动轮转所有分区。按机组号模分区数路由，原偏移进入触发身份，阶段位置仅在分区内连续。四个计算槽、四个提交槽，计算批至多 100 条、1 MiB 或 50 ms 时间片，允许同键顺序处理。整轮额度可容纳全部责任，任何拒绝、未决提交或失败均停轮，工作副本不用于恢复。

同样预热 10,000 个输入，每端确认 100 项。随后按原节拍计划发一秒 5,000 条，迟发不重置时钟。投递使用回环 HTTP 和内存效果表。单笔用 PUT，批量用 POST，最多 10 或 50 项且每键只领队首。慢端档让 B 首批落账后阻塞，直至供给完成、B 已入账且 A 至少有一笔确认才放行。丢回包档只丢 B 首批，实际批长由可用键数决定。登记未知后逐个核对 GET 的原效果、原尝试和实际入账记录，任何第二次尝试都失败。每目标排空等待至多 75 秒。

records.csv.gz 每条按目标与计量索引标识。发送起点在本地构造事件之前，appendNs 是 InMemoryJournal 追加后、索引安装前，ackNs 是结算完成。截止交集按原输入逐项取，不能用各端数量较小者。独立复算均温、组别、分区、效果、尝试、实效序号和逐键顺序。result.json 保留分区 ready、compute、commit 累计耗时，扣预热。主机 CPU 和 RSS 包含启动及预热，采样约一秒一次。这里没有 Kafka 入口与事务开销。每轮只有一个供给秒，结果只揭示短时排队和退化，不能据此选生产分区数或与流水档直接比吞吐。

## 故障和兼容性

| 预期 | 实测与证据 |
| --- | --- |
| v2 两端在未知时独立，换权只查原尝试 | [受控驱动](../../build-support/local-integration/TemperatureTargetCheck.java)以旧负载真实均温正文生成 200 份双端样本。采用上游 v2 样本的绑定、计算信封与内存日志。B 首批 50 项未知时 A 已确认 200，换代后 [50 笔 GET](checks/target-check.json) 均为空正文、原尝试。每端 4 次写、200 效果，无剩余 |
| 慢端超过可靠额度应背压 | [HTTP](checks/target-http.txt) 中 A 已确认 3，B 积压 3，45 号批提交前拒绝，原尝试查证后释放至 45。另跑 [独立 Kafka 目标](checks/target-kafka.txt) 重开查证，仅声明写入层 |
| 投影丢失、旧权和缺帧不能冒认恢复 | [Kafka 和 Redis](checks/runtime-recovery.txt) 上 42→44 缺 43 拒绝，连续三帧由代次 10 重建，代次 9 写入被拒。B 未知时禁止重领，原尝试确认后释放至 44 |
| 新旧编码交接保持顺序 | [StageInbox](checks/stage-inbox-kafka.txt) 两代从 B1、A1、A2、B2 接续 A3，目标头 2→5。[标准](checks/journal-evidence.txt) 与[规范复用](checks/journal-reuse-evidence.txt) 均覆盖中止、丢确认、旧代隔离与新权恢复 |
| 回归和反例 | [全量构建](checks/verify.txt) 25 个模块共 1,122 项、[专项](checks/selected.txt) 15 类共 77 项、[Python](checks/python.txt) 31 项通过，Maven 零失败、错误和跳过。重复用例不累加。构建和专项使用开工基线的生产及测试模块，新增探针在工作区编译运行 |

v1 计时路径不写 v2 帧。v2 交付样本不代表正式计算和状态写入。真实恢复、交接和外部 Kafka 目标分别在独立临时实例验证，没有在计时负载下集成重启、跨机迁移、正式授权、Redis 连续投影、持久外部业务效果、备份、代理或浏览器。
