# 正式服务候选联验记录

新增 [同组四服务五图六次运行与独立试算](assembly.md)，对应合并候选 `c3e93f38`。下文保留原轮次、失败和适用范围。

基线为 origin/main 的 84d72325f7fc3bacd380b3ab6f8ef49f317ab24d。按 [复跑入口](README.md) 逐次重建隔离环境。交付分支 dengmawei/m3-c103-service-smoke。版本按下表区分，证据版本可用 git log -1 -- platform/docs/managed-services/samples 回读。此处没有写入主线，主线集成提交与回归由集成端补录。

| 直接前置 | 使用位置与核对内容 |
| --- | --- |
| #168 a2b4d59、#169 9967284 | Worker 装配与独立试算，真实包取材、分区与隔离回放 |
| #170 9fb2f20、#171 22171de | 结果发布与诊断接口，原尝试、回读、进度和分目标耗时 |
| #172 0060fc7 | 场景表单、受信来源、冻结快照及图预检 |
| #173 bf1d90c | 运行移交、被动准备、提交与收据独立授权 |

## 前后端共同候选

本分支合并前的服务证据为 6bcd53c。固定前端提交 256058135e9a310ca0451043ecdb71cb2e4546a1 含 52455eb、FE20、FE25、FE26。远端核实后无冲突合入，候选 6b093d63c92e3c35dfe74c1a7ae79778196d0a4e 的双亲与 [构建清单](samples/joint/build.json) 相同，预合树与提交树均为 c4583a0692d50d1d765a2eabf0523ab40a06e059。没有改写主线。

合并前已启动的 verify 因需切换到共同候选中止，不计通过。合并后从 platform 串行 `mvn.cmd -o -B -ntp verify`，29 模块 1281 项，失败、错误、跳过均为 0，耗时 5 分 5 秒。清单中的 priorTargetedRuns 是此前各候选的定向回归，数字有重叠，不纳入上述总数。

脚本 f2c1031 只增加可选父摘要复核和测试说明，未变更服务制品。依次使用 [复跑入口](README.md) 的 WINDOW、ALARM、METER、METER --timely-meter、PRESSURE、REALTIME，各传 --channel --parent-summary，分别指定独立报告路径。仅 PRESSURE 另传隔离 Redis 和 ClickHouse 选项，最后独立执行 window_services.py 试算。每次启动前复核四份 JAR 字节及 SHA-256。均为本机隔离资源与临时身份，不能据此认定浏览器或外部生产目标已通过。

### 共同候选逐图结果

各轮的 version 为 V1，原图修订为 1。缺少发布许可时原图均保留 PARTIAL。下表只列通过原号与通道回读、提交头、进度、撤权、父运行检查的正式运行。撤权后父实例 RUNNING、受管计算 INTERRUPTED，两侧修订各为 2。只保留 STOP，不展示旧的阶段曲线、历史与帧。控制权威决定可按原号查到 START。末端审计不包含外部交付。

| 同轮原件 | 提交序号 | 期望与实际 |
| --- | --- | --- |
| [窗口](samples/joint/window.json) | 6、6、2 | TIMELY 双截止后 1 条迟到，26 ℃，审计 |
| [告警](samples/joint/alarm.json) | 37、11、11、11、11 | STRICT 同实例第 110 秒触发、第 200 秒恢复，2 次转换，不推断泵数，审计 |
| [计量历史](samples/joint/meter.json) | 9、9、13、11 | 差值共 260 kWh，班日各 0 定稿、10 件未结，审计 |
| [计量全天班](samples/joint/meter_timely.json) | 5、5、7、7 | 差值共 110 kWh，班日独立计算，各 1 条定稿、完整量 110、覆盖 86400000 毫秒、未结 0，审计 |
| [压差](samples/joint/pressure.json) | 2、2、2、2、2 | 两个目标各确认两笔，独立订阅按序读到 0.7、0.8 MPa。同批原始备份已核对 |
| [实时均温](samples/joint/realtime.json) | 4、4、4、3 | 双泵四报，首报等待，两泵齐备后输出 25、30、35 ℃，三次写入确认 |

以下为逐目标调用计时，单位纳秒。均为隔离回环目标与独立点端点的一次实际运行，不作为性能基准。

| 场景与目标 | SEND 调用次数 | 原尝试 LOOKUP 次数 | 累计耗时 |
| --- | ---: | ---: | ---: |
| 压差 A | 2 | 1 | 585873400 |
| 压差 dp | 2 | 0 | 1307707800 |
| 实时均温 A | 3 | 1 | 757081600 |

首次 HTTP 回复丢失后只按原尝试查询，撤权后通道写入均被 RUN_PREPARATION_REQUIRED 拒绝，PUT 计数未增加。压差同轮使用 ClickHouse 25.3.6.56、两个 Redis 5.0.14.1 实例，逐条核对源偏移 0 和 1、原报内容摘要与独立消费进度 [2, null]。备份回执为 ENABLED。Redis 只核对同名键隔离、四次跨身份拒绝和清理，不作为故障恢复证明。其他五次正式运行未启用同轮备份。

两次计量的已确认原件时刻如下，单位为 Unix 毫秒。历史与全天班分别建图，按各自已公布的日历与真实原报核对。

| 轮次与支路 | 末次计划截止 | 首次接管 | 最后接管 | 最后封闭 |
| --- | ---: | ---: | ---: | ---: |
| 历史班 | 1768694700000 | 1798390791379 | 1798390800422 | 1798390801306 |
| 历史日 | 1768694700000 | 1798390792552 | 1798390800999 | 1798390801635 |
| 全天班 | 1798391344730 | 1798391311976 | 1798391313377 | 1798391344789 |
| 同日独立日报 | 1798391344730 | 1798391313650 | 1798391315096 | 1798391345127 |

### 共同候选试算与核账

独立试算首轮在注册服务启动阶段遇到 [Nacos 绑定失败](samples/joint/trial-failure.txt)，没有生成试算结果。使用同一组制品和新的端口、目录、临时身份重跑，图 f47112fa-bd7b-4168-a500-e42356b74bb6 修订 1 的[试算回执](samples/joint/trial.json)为 ISOLATED，按原号查询一致，原草稿未改变。未以试算充当正式接管或交付。同一候选下的六次正式运行加一次独立试算联合复核通过。

在 platform 执行 `python -B -X utf8 docs/managed-services/reconcile.py --joint` 复算，原件目录为 [samples/joint](samples/joint)。`test_reconcile.py` 的三组反例和 `build-support/local-integration/test_sampling_modes.py` 的四组入口及父读数测试通过。测试结束后再次核对四份二进制和九份配置摘要未变。

本轮范围止于本机服务、临时数据源、获准回环 HTTP 和独立点端点。未在此候选验证外部生产交付或持续调度，未核独立 Kafka **目标**，Kafka 来源、原始备份和提交日志均为真实连接。窗口、告警及计量的末端均为审计。下文保留此前各轮结果与失败。主线集成、浏览器与代理验收及关闭由集成方另行确认。

## 环境与改动范围

Windows，Java 17.0.19，Maven 3.9.10，Python 3.11，MySQL 8.0.46、Kafka 4.1.2 KRaft、Redis 5.0.14.1、Nacos 2.5.2、独立 MinIO 与 ClickHouse 25.3.6.56。控制库单独应用至 V047。按各个探针实际需要启动，未做全链并发计时。ClickHouse 在临时 QEMU 虚机内用新身份、随机端口与新库运行，未连接现有目标。JAR 由对应提交的 Maven package 生成，配置模板摘要见 samples/build.json。未提交制品、授权值或临时目录。

* ac13fb4、2911dd0 的四服务负向与备份样本见 disabled.json、live.json。预期空图及未准备命令不创建运行，五个场景逐一被拒绝。开启原始备份时核对真实主题位置、摘要、ClickHouse 原行与独立消费组进度。raw-recovery.json 另验停库、失联和恢复，9 个位置逐项核对，冲突不覆盖。备份成功不能替代业务处理。
* managed-start.json、managed-progress.json、worker-transfer.txt 使用受控运行输入和真实 MySQL、Kafka、回环目标。丢失提交回复后查原批，未决期间不能移交。换代后旧写者与错误租约均被拒绝。首次 PUT 后只发同一尝试的 GET，撤销后未决仍保留。时间为单次调用读数。
* d47790f 在候选 daceed7 合入，原生 v2 采样图回归 14 项。43e5266 接独立点日志后 6 项通过。independent-point.txt 为该集成测试的实际订阅片段，2 条后换代续至 5，读权撤回即拒绝。受控图共 16 个唯一效果，含回环 HTTP 三组 5、4、2 和点 5，额外 GET 一次。
* 51291c5 的 pressure.json 从真实安装与建模开始，未授权返回 403，原修订保持 PARTIAL。PUBLISH 和 START 原回执逐项相同，当前 V1 为 RUNNING，重编译 5 个阶段各 1 个分区。该样本只覆盖父运行。
* 2309aa0 用 sampling_services.py 追加 --managed 生成 pressure-signed.json。按真实 operationId 独立审批，重启控制端回读同一计划，Worker 按原命令独立复编译和回读原点。POST 和 GET 原 prepare 均得到 START，当前 V1 对应 5 个已签发的 p0，继承序号均为 0。控制签发不证明消费或交付。
* 53a9eb9 正式服务通道代码的压差样本为 [pressure-channel.json](samples/pressure-channel.json)，实际 operationId 为 run-87e2c908-0587-4151-bd3e-e9e9ea9c1554。脚本启动后补充了 FE26 的缺省开关兼容，显式 --channel 参数相同。MySQL 权属、Nacos 发现和授权、MinIO 包、真实 Kafka 日志、隔离回环 HTTP 与独立订阅均在同一轮。GET 原 prepare 和 GET /channel 回执一致，GET /progress 逐一核实 source、join、calc、out0、out1 的提交头均为 2。来源偏移 0、1，两个目标各确认 2 笔。HTTP 首次回复丢失后只查原尝试，实际 PUT 两次、GET 一次，逐笔摘要对应落盘文件。独立点订阅确认位置 2，值为 0.7 和 0.8 MPa，无未决。此轮未启用同源备份。未授权和初始草稿状态独立保留。activation.deliveryVerified 为签发前的快照，最终核账见 verified。
* e1a77bc 合验 d0845f1，5f93b22 合入 8f32461 的[固定会话原件与逐帧核账脚本](../../worker-service/src/test/scenarios/runtime-sampling/session.md)。首次双边用例 21 项通过但核账脚本发现独立点目标以尝试号代替业务回执。修正为从持久化更新取回 updateId，重跑同组 21 项以及 reconcile.py 和 reconcile_session.py，均通过。两套均为 37 帧、16 个效果、12 个 HTTP 请求，后者另核 7 份原点共 5992 字节及两种原尝试结论。
* build.json 的 verify 为首轮全量 29 模块 1248 项，pre 为字段和聚合 48 项，rerun 为采样、试算、备份和交付 33 项，mysql5 为移交 10 项，window2 为窗口 31 项，post2 为工作台 45 项，ctest3 为签发候选 22 项。admission 为 MySQL 采样准入探针。不同批次用例可能重合。

## 五图边界与失败留痕

| 场景 | 期望与实际 | 首个待验边界 |
| --- | --- | --- |
| 压差 | 正式同次运行验证了两笔计算、两个目标、原尝试与独立订阅，受控长样本另验证 5 笔 | 双设备穿插、拆报及五笔长样本的正式整机回放仍待复测 |
| 实时均温 | 首次发布返回 409 SCENARIO_PUBLICATION_MISMATCH，按同一原快照、不同来源与成员投影核验后，[正式四笔](samples/realtime-channel.json) 回读 25、30、35 ℃ | 该运行未覆盖成员变更、超时或重启，也未启用原始备份 |
| 窗口均温 | 正式 TIMELY 原修订签发，4 条输入与双截止，迟到 1 条，均值 26。独立试算另验 | HELD 的 STRICT 与 SAMPLES 未走正式通道，末端仅审计，无交付授权 |
| 告警 | 正式 STRICT 双设备，110 秒触发、200 秒同一实例恢复，泵数缺失 | 末端仅审计，未验证外部动作授权与交付 |
| 计量 | 正式历史三班差值 260，班、日各 10 件未结。另建独立全天班，班、日各定稿 110 | 三班按期、迟到、换表与功率积分仅受控回放，未核外发 |

早期重跑修正过未预置信任、来源 schema 缺失、冻结后使用旧机组修订及未启用包取材。窗口复跑曾遇 Nacos 绑定失败、重打包时服务 503，另一次 Maven verify 遇在用 JAR，均未计为通过。采样发布中途新建点导致旧机组审批失效，已在冻结前声明无绑定的输出点。首次通道测试因超出既有超时上限未启动控制服务，改为 60 秒后复跑。Worker 专项发现分区对象不能直接编码为原点摘要、周期未到期时不能查未登记绑定，分别按分区五元组和实际扫描头修正复验。未通过网关或浏览器验证，未访问外部生产目标。五图全链验收尚未通过。

## 同次压差接管与原始备份

`573d7548590173fe8ac71d3a24854c8cff0aa44a` 的 [pressure-backup.json](samples/pressure-backup.json) 对应 `run-9ea27353-0542-4b98-ac3d-022c2674ed8d`。沿用采样命令，加 `--scenario PRESSURE --channel --redis <独占服务器程序> --clickhouse-port <临时回环端口>`，按 README 在进程外注入临时身份。两个独立 Redis 实例核对同名键隔离与交叉鉴权，未把该检查解释成运行镜像恢复。新建 ClickHouse 25.3.6.56 库逐条校验 Kafka 0、1 的二进制原文和摘要，组位置为 [2, null]，独立备份自身不构成正式接管。

原意向 START、五阶段进度及各目标末笔原尝试均按原身份回读。设备读取位置为 2，阶段可见 ENABLED 及已提交时间，授权回环 HTTP 2 PUT、首笔丢响应原尝试 1 GET，另有独立订阅的两次点效果，均依次为 0.7 和 0.8 MPa。撤权原决定为 INTERRUPTED，再次接管返回 409 RUN_PREPARATION_REQUIRED，原 START 未被覆盖且目标未多写。此轮没有向平台外部生产目标投送。

## 同次实时均温

沿用上述四服务制品，脚本改用 `--scenario REALTIME --channel`。运行 `run-2ee658bf-cce0-4d3c-8aba-db0024a211b2` 的 15 秒成员有效期内，0 秒 D101 为 10，等待 D102 的 40，5 秒和 9 秒 D101 分别为 20 和 30。Kafka 位置 0 至 3，四阶段末帧与控制进度一致，回环目标按序核对三次 PUT 及丢回执原尝试的一次 GET，撤权后拒绝再执行，原意向仍为 START。

## 窗口首轮反例

工作台专项首次冻结因公共编码不接受整条计划节点记录失败。3535db4 改用公共值、上下文与来源描述后，WindowFormTrialIT 的正式归档、原修订冻结、还原、包证明、分区和拒绝断言通过，通用 forRun 保持拒绝。

控制 0c3e59d 和 Worker fb0a3c2 本地联合制品在图 bcc965e5-f632-4ce0-bcd2-e823ad8da006 修订 1、运行 run-9cc1b0a1-66eb-4b92-8c90-53c8f85fc352 上确认 PUBLISH、父 START 和 2/2/1 键的三阶段计划。受管命令 prepare 期望 START，实际 409 RUN_PREPARATION_REQUIRED。原命令分发只识别 stage-planner-v1，未进入窗口预留，未取得任何事件提交证据。此轮父状态 RUNNING 不计作窗口通过。

修复按 EventPlan.RULE 识别已发布窗口。ManagedStartDispatchTest 在控制命令入口分别检查两类 START、原决定查询与同号重试、同号异参冲突、不支持的规则和发布计划错配。EventDispatchTest 另核对过期、歧义、越界、倒退与重复截止证明。

第二轮仍为首版 Worker，运行 run-d309aaf8-c55d-4c4c-b681-fa28388b2a83 的三分区原点已签发，首次 /channel 返回 400 WORKER_REQUEST_INVALID，原 prepare 再查为 START，修订 1。登记流要求 de、nde 两个字段，脚本只发 de，违反完整报文契约。更正为同时提供非驱动端 18 ℃，它不能参与所选 de 均值。第二轮未计成功。

2cabda9 纳入 Worker 0b4049c 的正式实现与复算脚本。联验控制 9 项、Worker 27 项通过。独立 Kafka 对账得及时前缀完整时 28 ℃，及时分支迟到时 26 ℃ 且 late=1，两轮均为 6/6/2 帧，第 4 个窗口提交丢回执后查证通过。采样复算仍为 37 帧、16 个独立效果、7 个原点。此专项目标及控制签发受控，不能替代整机结果或 STRICT 验收。

## 窗口及时截止整机收据

按 README 的 WINDOW 通道命令运行 d247e991e43da810d8105081693fbf8ae3b4f2fb 四服务制品，含 Worker 0b4049c。见 [原始脱敏结果](samples/window-channel.json)。图 d159f8c1-fd22-4a5b-a840-3b53a71e991c 修订 1 以 V1 发布，父运行 run-656b3a1a-9100-43d1-a52d-22409aca2c22 确认 RUNNING。独立的受管命令 prepare 获 START，三阶段各 p0。

同一 Kafka 主题首三条原报后，两个成员分别获 [0,10000) 截止，第四条原报在截止后抵达。预期与实测均为 source、window、equal 各提交 6、6、2 帧，末端同窗 26 ℃，迟到 1 笔。原意向、通道重读和进度查询一致，撤权后拒绝重启通道。该运行仅覆盖 TIMELY 与 DISCARD_AUDITED，不计作 STRICT、外部交付、点订阅或原始备份验收。

## 无进度授权时的告警与计量

d247e99 执行 window_services.py --boundaries，使用已安装包、Kafka 注册流、两成员资产和真实 MySQL 权威目录。见 [拒绝收据](samples/event-boundaries.json)。告警在缺事件回调能力与可信进度时返回 BLOCKED。计量成功读取指定范围与继承日历的六个区间，另缺可靠截止。两个草稿分别保存原修订，正式编译都按预期拒绝 GRAPH_PLAN_NOT_VALID。此项仅覆盖拒绝，未签发运行。

## 严格告警审计

四服务首轮为 17492a481374a33b3d75be1aeb2bb3de2012a00a，Worker 6f01c9d，见 [五阶段原件](samples/alarm-channel.json)。图 ae6765c1-2556-4db6-86c3-2c624c6ddd93 原修订 1 未获许可时 403，按相同主体和原图摘要批准后 PUBLISH 和父 START 各自确认。run-1bb041b9-6734-41fa-b5c6-9990e1bd8451 的受管命令 prepare 另签五个 p0，版本 V1。四服务、MySQL、Kafka、Nacos 和 MinIO 均为本轮独占实例。来源为受控的本地双泵明细和独立部署授权清单，未使用生产身份。

预期和实测一致。物理分区 0 的 15 条原报逐条回读，22 个逐设备前缀标记，阶段 37、11、11、11、11。有效期 40 秒，40 秒缺员中断，50 秒恢复高温证据，110 秒触发。恢复计时在 150 秒被中断，170 秒重新起算，200 秒同 episodeId 恢复。机组级转换数 2，触发、恢复各 1，无冲突或重复，缺对象时 groups 为空并保留 MISSING_OBJECT。复查签发、计算头和进度一致，撤权后仍能查询原决定。末端 DISCARD_AUDITED，未验证外发、备份或整机迁移。

控制与 Worker 定向联测 33 项通过，另有 GroupTemperatureSnapshotTest、AlarmDispatchTest 的 4 项正反例通过。独立 Worker bbdd920 的 AlarmGraphKafkaIT 复跑及 c517419 的复算器验证 34 次交接，告警第 6 帧丢回执后只确认一次。该项签发为受控依赖，区别于上述真实服务签发。

### 告警终版复验

3489f78 含 Worker bbdd920 和证据 c517419。第二轮图 992adb49-eaa2-40fd-8ff4-9e655348846e 修订 1，运行 run-24631429-80bd-4f63-8ded-f8c94fcb935f，见[独立收据](samples/alarm-final.json)。本轮独立创建的流、图、来源快照和运行均不同于首轮。逐笔原报及标记对账、两次独立启动确认、五个原点、阶段 37/11/11/11/11、110 秒触发、200 秒恢复、泵数缺失、历史决定读取与撤权均与首轮一致。两轮均限本地受信来源和审计终点。

## 计量构建与受控时钟

4d6f335 的服务候选运行 [C95 原有复测步骤](../../operator-examples/meter-shift/verify/derived.md)，重新编译 67 项定向回归并复跑 JointReplay 与 WorkerReplay。结果见[复算原件](samples/meter-derived.txt)。四个模块实际执行 14、10、25、18 项，均无失败、错误或跳过。包含精确包、受控进度及授权、内存原批与换实例查证，不能代替正式服务签发。

| 受控样本 | 预期与本轮结果 |
| --- | --- |
| 三班完整 | 86、114、60，班合计与独立日量同为 260 kWh |
| 缺交班 | 80、100、60，未分配 20 只计一次，日报 260 |
| 迟到 | 80、114、60，已封闭的首班不回写，另有 AFTER_CUTOFF 6，日报 260 |
| 换表缺终值 | 班日已知量 240，完整量为空，未填零 |
| 半小时对照 | 表计和功率积分分别为 27.5，功率缺五分钟时为 25，完整量为空。功率积分输出直连区间报告被拒绝 INPUT_EVENT_INCOMPATIBLE |

首次四服务采集注册返回 400 POINT_SET_MISMATCH。原因是声明了五个原报字段却只为设备登记一个采集点。该轮未发布、未签发。按目录原约束补齐五个采集点，资产仅选择 reading，不把连续性字段另算电量。

af5cca2 的计量新增测试与既有采样、窗口和告警回归共 33 项通过（JSON 7、计划 10、控制 16）。MeterSourceTest 校验原报位置、跨报混用拒绝和换表凭据缺失，MeterDispatchTest 校验设备签发者、漏分支、错主体、重复证明、越界与未结时刻。

第二轮运行服务 80597ae、脚本补齐五字段后，图 a2dde388-0145-4071-bf97-6870c964cef3 修订 1 通过原图预检，缺许可按预期返回 403。随后批准编辑输入的字节摘要，工作台按保存规范字节拒绝 METER_PUBLICATION_DENIED。未发 PUBLISH、START 或受管预留。374dd83 改从已存修订取规范原件并核对编辑语义，新增回归拒绝异图、异修订、不同参数、布尔冒充数字和编辑意图变化。入口与摘要三项 Python 测试通过。b0f0d7c 合入 Worker c065c26 的已确认收据时刻，联编并复跑上述 33 项均通过。

第三轮 374dd83 图 c8c8cc98-77f1-4205-84f3-fad624198d9d，父命令 PUBLISH 与 START 均 CONFIRMED，运行 run-345de1dc-46b6-405f-985f-7908f9b01100 已读出原计划并回读六笔 Kafka 原报。**实测**仅有 prepare 后的联合断言 `not signed`，不能据此区分决定不一致或拒绝，未记录拒绝码，未发通道命令。**代码复核**发现传给移交的日历清单为空，Plan.freeze 对含日历的节点将返回 CALENDAR_BRANCH_MISSING。5ac1f00 逐支路传递冻结日历和视图，同时补记失败时的原号决定。控制和依赖定向 40 项通过，含空日历和错误摘要的直接反例。

755fe4b 已合入 Worker bdca329 的测试及[原始收据](../../worker-service/src/test/scenarios/runtime-meter/README.md)。从 platform 运行 `python -B -X utf8 worker-service/src/test/scenarios/runtime-meter/reconcile.py`，独立复核 48、40、48、40、48 帧共 224 帧。前四组受控时钟逐班及独立日报与上表一致。第五组为 Worker 系统时钟接管 1970 年历史样本，重开后每支仍有 10 件未结。Worker 侧控制授权与包下载为受控依赖，未计作四服务实测。

重复验证命令 `mvn -pl control-service -am test '-Dtest=MeterCalendarDispatchTest,MeterDispatchTest,ManagedRunLifecycleTest' '-Dsurefire.failIfNoSpecifiedTests=false'`。共 13 项通过，未跳过。MeterCalendarDispatchTest 以受控四节点拓扑和已发布的 line/3 日历直接调用 MeterDispatch.calendars，要求恰好 shift 对应单一 SHIFT、day 对应单一 NATURAL_DAY，逐份核对原资源引用、日历全文和资源摘要。此项独立于 Plan.freeze 的节点与摘要检查。

## 计量四服务历史接管

5ac1f00 的四服务候选，Worker c065c26 含 bdca329 的专项证据。控制服务重新打包，另三份服务沿用 374dd83 构建，生产源码相同。[制品与配置摘要](samples/meter-build.json)含四个 JAR、四份 application.properties、四份 Nacos 模板及 V047 迁移。制品中未见测试来源或试算测试类。版本差异可用 `git diff 374dd83 5ac1f00 -- platform/worker-service/src/main platform/workbench-service/src/main platform/package-service/src/main platform/execution-plan/src/main` 核对。

[第四轮原件](samples/meter-history.json)为图 fa7ca2c7-344b-488a-8ecd-b8c72a49d017 修订 1，运行 run-603b1d08-e032-4fda-9e3f-05a88f307a07，版本 V1。MySQL 8.0.46、Nacos、MinIO、Kafka 与四个 JAR 均实际启动。PUBLISH 和 START 确认后才签发 prepare。按原号和 GET /channel 查证结果一致，GET /progress 与 source、delta、shift、day 末帧 9、9、13、11 一致。撤权返回 INTERRUPTED，原 prepare 仍返回 START。未连接外部生产目标。

按原三班六笔样本核对 Kafka 位置 0 至 5，严格进度分别绑定右端 3、5、6。表底差值为 80、6、14、100、60，共 260 kWh。首班与中班计划截止为 1768637100000、1768665900000。下表为末班与自然日，所有时刻均为 Unix 毫秒。两支各保留五个原区间与五个覆盖边界，阶段观察均为 WAITING。不能用已经确认的分区头替代已结业务量。

| 支路 | 计划截止 | 首次接管 | 最后接管 | 最后封闭 | 定稿数 | 未结件数 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 班报 | 1768694700000 | 1798388795280 | 1798388809305 | 1798388810521 | 0 | 10 |
| 日报 | 1768694700000 | 1798388797445 | 1798388810028 | 1798388811085 | 0 | 10 |

## 计量四服务独立全天班

[准时收据](samples/meter-timely.json)的图 d846f49d-3f3d-4c6a-9b0d-dceb0c9148c1 修订 1，运行 run-3530c16d-8750-4d11-b5eb-849eee86b97a，版本 V1。沿用历史第四轮的四份二进制及相同回归条件，脚本为 16b6ca2，独立新建上一完整 UTC 日的全天班及四条原报。原修订冻结的截止延迟为 59832587 毫秒，固定 Worker 同步上限为 60 秒。按真实墙钟在截止前约 50 秒请求通道，未调整原报或时钟。

Kafka 位置 0 至 3 的表底 1000、1020、1055、1110 分别间隔 8 小时。逐条回读后批准该设备已覆盖日末读数的严格进度，推导 20、35、55 三个区间及三个边界。四个阶段提交与进度分别为 5、5、7、7。两个分支各自覆盖 86400000 毫秒，已知量、完整量均为 110 kWh。原 prepare 与通道重复读取一致，撤权 INTERRUPTED 后原号仍为 START。下表时刻为 Unix 毫秒。

| 支路 | 计划截止 | 首次接管 | 最后接管 | 实际封闭 | 定稿数 | 未结件数 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 班报 | 1798389432587 | 1798389401472 | 1798389402943 | 1798389432690 | 1 | 0 |
| 日报 | 1798389432587 | 1798389403255 | 1798389404927 | 1798389433055 | 1 | 0 |

两次实测均为 DISCARD_AUDITED，没有向外部目标发出计量结果。完整三班的 86、114、60，换表、缺班界和迟到仍以受控时钟为准。此前各场景证据对应不同迭代版本。
