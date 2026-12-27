# 固定会话窗口接管复测

议题 #175。原工位从 `8f32461` 快进至 `573d754`，沿用主工位共享契约 `01c5b6b`、独立规则 `51faf27` 和指纹修正 `3535db4`。首版 Worker 接线 `fb0a3c2`。本目录保留本轮独占回环测试的原始记录与复算方法。

## 接入边界

沿用[固定会话配置与准备](../runtime-sampling/session.md)。需同时启用既有 Worker runtime 与 channel，按实际环境提供 Kafka 和控制服务地址。Worker 声明的能力集合须与控制端目标完全一致，包含 PORT_DISCOVERY_V1、KEYED_STATE_V1、MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE。主工位负责正式安装、签发和回收。本适配不签发许可，不通过旧 Permit 创建 v2 写者。

按完整原命令调用 `/internal/worker/preparations` 和 `/internal/worker/initial-units`。以下均为 `POST /internal/worker/event/` 下的 JSON 操作，沿用固定 Worker 的认证头。请求和回执见 execution-plan 的 EventChannel。

| 操作 | 入参 | 返回与约束 |
| --- | --- | --- |
| format | Key | 绑定 Worker SDK、EventStateCodec 实现和实际 schema 字节的 CodecRef |
| reserve | Reserve | 复验完整计划、精确包、冻结关系、单分区布局与共用预算，落盘并回读 Prepared，只有零态 |
| origins | Key | 重读全部原点和逐键摘要，缺件失败 |
| advance | Start | 核实控制端许可和物理绑定，恢复后推进，返回 Result |
| release | Key | 撤销入口、停止运行、释放子资源，返回原 Receipt。原命令槽仍需 preparations/close |

- Storage.runId 对应 command.runId，分区 runScope 对应 command.runScope。sourceTopicId 为主题 UUID，冻结来源身份为 `kafka.<clusterId>.<topicUUID>`。输入必须是平台 LogAppendTime 主题，单分区 read_committed。本轮仅支持连续原报偏移，越过缺口会停止。绑定成员使用不同的设备，不允许未绑定设备补足序号。
- 按 source、window、equal 顺序签发 p0，writer.index 为 0、1、2，deliveryEpoch 为 0。独占计算日志分别使用 0、2、4 分区，不压缩、不按大小或时间淘汰。物理日志、控制原尝试记录与 Worker 归档须同时保留，缺任一恢复证据不得推测未提交。归档位于本机 workspace 的 event-摘要目录，跨机迁移另需提供同一批不可变原件。
- 控制端须对完整 Start 原文提供 `/internal/control/runtime/event` 回调，返回绑定原字节摘要的 Reply，attempt 为空。已有 check、register、settle、latest、original 分别负责实际写权、意向登记、确认和恢复。每个 Mark 绑定一个成员、已接管 Kafka 前缀、窗尾、调度时刻和证明 ID。等待期间复查授权，无新报时也会按已签发截止执行。不从空轮询、当前机器时间或其他设备的最大时间推导事件进度。
- 本规则只允许 TIMELY、RUNTIME_CLOCK、NONE，窗口 package 的来源为摄氏 FLOAT64，按原采样时刻与有效期转换到六位小数，无法精确表示时拒绝。旧 SamplingPlan 和 RuntimeSamplingStage 仍只按原规则处理。告警与计量可复用 EventPartition.receive、managed 和 EventStateCodec 的单节点受管回调、快照和提交，仍需单独准入、证明源和业务解码器。
- 阶段 input 从 0 开始，来源和窗口每条原报或控制各加一，同窗每个确认交接加一。Kafka 物理进度由 nextOffset 和 lanes 提供，不能用阶段计数替代。lane.branch 是成员 ID，TIMELY 的 progress 为空。每个非空阶段的 evidence.frame 为末帧原文。窗口动作有独立 triggerId，同窗按冻结成员换到组键。终点 DISCARD_AUDITED，仅保存审计结果，无外发。
- 丢确认后原派发冻结，原命令重试返回 QUERY_ORIGINAL_COMMIT。重装先按同一真实尝试和原许可查证未决，Kafka 读完原前缀确认后再换代。代码沿用 RuntimeAccess 的限制，禁止新代直接接过旧代未决。被动释放失败保留资源责任。

## 验证与局限

验证版 `fdfe1855e448d70360f77a94c128ae35e872f41d`。第一轮回归 49 项含旧采样、压差、受管时间、恢复和 Kafka。随后补强回调前写权、状态回读、证据原件与鉴权断言，第二轮专项 19 项。最终 Worker 及依赖 verify 共 389 项，其中 Worker 171 项。各轮均零失败、错误、跳过，存在交叠，不累加。压差两条路径各确认 37 帧、16 个效果、12 次 HTTP 请求。未执行全仓 verify。

测试使用 Java 17 和 Python 3.11。首次编译时 EventPump 尚未完成，其后修正两个 Decision 枚举同名问题。首次离线对账按摘要对状态去重，两条截止的空来源状态相同，原件总数少计一条。现按每帧逐一复算 14 条状态，输入、正文、交接证明、状态及计算帧各取首条在临时副本追加一个空格，五种改动全部拒绝。

[事件实测](../../java/io/gewu/platform/worker/commit/EventGraphKafkaIT.java)使用随机端口、独立目录的 Kafka 4.1.2 单节点、真实事务、独立 read_committed 回读、三个精确 ZIP、SDK、取材校验和应用层接管。入参是同一物理分区 D1、D2 的原始 JSON，覆盖 [0,10000) 毫秒，读数有效期 15000 毫秒。控制权威、身份、安装回执和包服务为受控替身。测试重建命令槽、算子实例、日志会话及写者，复用测试身份与本地归档。未做真实控制库签发、整机断电、跨机容灾、生产外发、告警或计量图联验。

| 场景 | 接管顺序 | P101、P102 保持均值 | 同窗 | 迟到 |
| --- | --- | --- | ---: | ---: |
| 正常 | 10@0、40@0、20@5000、30@9000，空闲后两成员截止 | 16、40 | 28 | 0 |
| 迟到 | 10@0、40@0、30@9000，两成员截止，再接管 20@5000 | 12、40 | 26 | 1 |

两场景均为 6 个来源帧、6 个窗口帧、2 个同窗帧。第一个成员结束后同窗保留等待状态，第二个成员结束才产生唯一结果。迟到场景在窗口第 4 帧 Kafka 已提交、控制尚未结算时故障，缺原尝试时拒绝，回读确认后继续。换代后读数和末帧一致，仍为 14 次登记。另测错会话、错分区、撤权、缺失零态、重复预留与释放、回调摘要异文。参见[原件](events.txt)、[复算脚本](reconcile.py)与[各轮摘要](tests.txt)。

正常样本均值 30 和 STRICT 等待可信进度后得到 28，由既有 WindowPipelineIT 独立验证，含本地及外部来源样例和真实算子包。该套测试的进度由受控入口提供。正式 window-reading 固定提供含 validUntil 的 HELD 契约，SAMPLES 要求另一种输入，当前正式许可也不含 STRICT。以上两项不计入本轮 Kafka 正式接口的覆盖范围。

## 复跑

从工作区 platform 目录执行。先按[压差说明](../runtime-sampling/README.md)准备本机 Kafka 库、Redis、压差等精确包与环境变量。独占测试按顺序运行，不与其他重构建共用目录。普通 verify 不会自动执行 IT。

```powershell
mvn.cmd -o -B -ntp -pl operator-examples/window-aggregation -am test '-Dtest=ArchiveTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl operator-examples/window-aggregation -am -Pwindow-pipeline test '-Dtest=WindowPipelineIT,ManagedTimeHostTest,RuntimeSessionIT' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl worker-service -am test '-Dtest=EventGraphKafkaIT,EventSessionIT,RuntimeAccessIT,RuntimeSessionIT,RuntimeSamplingGraphKafkaIT,SamplingGraphKafkaIT,ManagedTimeHostIT,RuntimeRecoveryIT,ManagedTimeHostTest,ManagedTimerTest,RuntimeRecoveryTest,BranchTimelineTest,SharedIngressTest,PreparationLedgerTest,InitialUnitPreparationTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl worker-service -am test '-Dtest=EventGraphKafkaIT,EventSessionIT,SamplingGraphIT,ManagedTimeHostTest,RuntimeSessionIT' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 worker-service/src/test/scenarios/runtime-event/reconcile.py worker-service/target/event-proof/events.txt
python -B -X utf8 worker-service/src/test/scenarios/runtime-sampling/reconcile_session.py worker-service/target/runtime-session-graph.txt worker-service/target/runtime-session-attempt.txt
mvn.cmd -o -B -ntp -pl worker-service -am verify
```

仅核对本目录原件时直接执行 `python -B -X utf8 worker-service/src/test/scenarios/runtime-event/reconcile.py`。脚本按原始 UTF-8 字节复核输入、状态、逐帧前驱、交接和原尝试摘要，按实际截止前的保持区间独立重算均值。
