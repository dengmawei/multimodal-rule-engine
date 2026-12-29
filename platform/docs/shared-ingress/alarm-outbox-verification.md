# 持续告警原批交付定向验证

2026-12-29，Java 17.0.19。5 次 Maven 调用按下表顺序串行完成，16 个测试类共 58 项通过，失败、错误、跳过均为 0。首次执行全部成功，没有重试或失败报告。见[逐类结果与完整版本](alarm-outbox-checks.tsv)。

| 实际版本 | 测试范围 | 通过 |
| --- | --- | ---: |
| `c5374be2` | AlarmDeliveryApprovalTest、AlarmDispatchTest | 5 + 2 |
| `c5374be2` | GuardedSendTest、TargetDeliveryTest、DeliveryJournalTest、HttpDeliveryTest | 5 + 9 + 9 + 13 |
| `c5374be2` | 窗口、条件、告警、计数、功率、字段定向归档 | 2 + 1 + 2 + 2 + 3 + 1 |
| `156985b4` | AlarmOutboxIT 串行覆盖 local、external | 1 |
| `156985b4` | AlarmGraphKafkaIT、AlarmReceiptLossIT、PowerHttpIT | 1 + 1 + 1 |

`156985b4bf66fa3f850f61b3ef7941d942319886` 仅在 [AlarmOutboxIT](../../worker-service/src/test/java/io/gewu/platform/worker/host/AlarmOutboxIT.java) 增加模式与列数核对、保存脱敏接收记录。生产代码与 `c5374be21b15c8037b9a2ef79c2cb1e62993037a` 相同。[旧版 36 项](alarm-receipt-verification.md) 属于 `6f8d44b7`，未计入本轮。本轮 Worker 四类单测恰好也为 36 项。

## 计算、接收与确认

- 两种模式均按[双泵原件](../../build-support/local-integration/pump-samples/v2/two-minutes.json)依序读取 48 报和 2 条边界报，在第 24、42、48、50 报后核对 7 个控制动作。隔离时钟触发第 60 秒告警及第 105 秒恢复。使用真实包和原五阶段的交接校验，另建隔离修订和独占日志，无现场 START 签发。新目标计划执行仍拒绝 `ALARM_DELIVERY_RUNTIME_UNAVAILABLE`。
- 同一原批核对状态、信封、mapping 交接与唯一责任，业务 eventId 对应 payloadRef，交接与交付共用原件摘要。同批重现只登记一次，换信封或同号异文在提交前拒绝。触发登记中断后重开查实未提交。恢复已入 Kafka、控制结算中断时不能外发，重开查实原批已提交并恢复原状态、输入和责任。
- 触发已落盘但回执丢失，恢复与内部计数继续。计数状态保留两条原事件贡献，重复与冲突均为 0。未到整点，不产生小时最终统计。撤权期间查证被拒绝。触发在途时恢复没有取得尝试号。两次 GET 均与触发 PUT 的效果、原尝试和正文摘要一致，首次受阻，第二次查实后才发送恢复。
- 每种模式接收器各有两次实际生效，交付账本各有两条确认，逐条核对已提交原件、落盘字节和回执。重开无新增写入，交付释放前沿追平原计算头，查证前后五个计算头不变。独立消费者回归也核对了两种模式各 4 行，未将其效果计入原批。

[原批接收记录](alarm-outbox-events.tsv)仅含模式、方法、结果、效果号、尝试号、正文摘要和接收时刻。下列 UTC 墙钟来自回环接收进程，与事件逻辑时间分开，不作性能判断。

| 模式 | 触发 PUT · MOVE | 首次 GET · BLOCKED | 原号 GET · FOUND | 恢复 PUT · MOVE |
| --- | --- | --- | --- | --- |
| local | 12:05:04.043 | 12:05:08.849 | 12:05:09.905 | 12:05:09.959 |
| external | 12:05:18.683 | 12:05:23.178 | 12:05:24.028 | 12:05:24.064 |

## 证据边界与复跑

控制单测覆盖旧命令字节、主体、目标修订、原分区、代次以及 GET 和重复 POST 拒绝重派。GuardedSendTest 用固定契约向量和内存日志注入持有丢应答、持有后停领、回执已见但确认未提交、旧代迟到、旧检查点丢尾、空日志与同序异摘要。此组没有目标实收。AlarmOutboxIT 使用隔离 Kafka 和持久回环，独立持有者仅在本次 JVM 内跨重开存活。缺持有者、非空计算前缀缺证、空交付日志、错运行、错分区、错目标及旧代均拒绝。

正式控制端持久持有、跨进程原号只读查证与结果投影、真实进程崩溃、设备签章、正式连续段及五图联验均未覆盖。未启用正式旁路，未调整 32 报上限。未启动 C104、正式服务栈、浏览器或代理。结束后核查 JVM 为 0，本轮观测到的 15 个监听端口均已释放，已通知协调端交还独占。Git 提交提示共享 packed-refs.lock 已存在，未操作该锁，逐次核对父提交。

按[前置步骤](alarm-receipt-verification.md)从 platform 核对预热缓存、Kafka 4.1.2 夹具及仓内配置，使用其中的离线 `$common`，每次均带 `-o -gs $settings -s $settings`，两项同指仓内 `platform/build-support/maven-central.settings.xml`。按[本阶段选择器](alarm-outbox-boundaries.md)先跑控制与 Worker 单测，再执行前置步骤的六模块定向归档，然后分别跑 AlarmOutboxIT、三类兼容回归。逐次检查退出码和实际报告，配置报错只保留脱敏信息。功率用例复用已核发布原件，载荷 SHA-256 为 `d3dd873bd03d40d07c37537495716a89f4b96ca0ebbbdd9169bdd3f6114150e4`，归档前后均核对两个功率 ZIP 与该原件匹配。
