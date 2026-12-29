# 持续告警原批与外发前证据

本阶段只做源码和静态检查，范围为 `c175aacf..9e6f06f4`。没有运行 Maven、JVM、Kafka 或接收器。[前一阶段的 36 项结果](alarm-receipt-verification.md) 对应 `6f8d44b7`，其中的回环实收来自独立测试消费者，不能证明本阶段的同批路径。

## 接线与限制

- `dc875ad5` 新增可选 `AlarmChannel.Start.delivery`。空值不序列化。审批单独绑定原请求、主体、空间、图修订、机组、目标版本、资源及端点摘要，配置默认无权。只允许固定会话、原版本、原计算写权、索引 2 且阶段为 sustained-alarm 的 p0 取得交付代次。其他分区及旧审计图没有外发权。控制端每次回调校验当前审批，候选登记核对交接、目标与正文摘要。反例见 `80bc83d6`。
- `7428cdc3` 保留旧审计请求语义。已记录派发且无结果的带目标请求，无论 GET 或重复 POST，均不重调 Worker。没有可读原号结论时返回 `CHANNEL_RESULT_UNKNOWN`，首次只读未观察到派发返回 `CHANNEL_NOT_OBSERVED`。当前派发记录在活动会话内，不代表跨进程持久查证。
- `342e0a2d` 仅扩 Worker 内部的 `TargetDelivery.GuardedSend`。显式回调点在 `journal.reserve` 成功后、任何端点请求之前，参数为绑定、本次 RuntimeDelivery 与对应 Anchor。预检、空领取、LOOKUP 不调用持有写入。非告警宿主仍沿用原 Access。
- `c305ab20` 在 [EventPartition](../../worker-service/src/main/java/io/gewu/platform/worker/host/EventPartition.java) 的同一个 RuntimeCommit 中写入输入、状态、动作、原结果及 mapping 交接和逐笔责任。信封键不改写，物理效果号继续由原信封派生，payloadRef 为正文业务 eventId，正文摘要与交接相同。用已核的原计算前缀作索引，不增加跨批缓存。每批至多 1024 个候选，原采样限额仍为 32。重复同文只交接一次，换信封、换触发、换目标或同号异文拒绝整批。未知必须隔离旧写者、查原登记，查实后才安装。原件缺失不允许清空重算。
- [AlarmOutbox](../../worker-service/src/main/java/io/gewu/platform/worker/host/AlarmOutbox.java) 固定同一机组、定义和目标，使用可查回执单笔 HTTP。恢复需匹配触发的 episodeId 和 triggeredAt。计算提交只登记责任。交付未决不阻止后续恢复及内部计数在已授权额度内推进。发送、查证与确认独立于计算头，原尝试未知时只查原笔。
- [AlarmFence](../../worker-service/src/main/java/io/gewu/platform/worker/host/AlarmFence.java) 的 Holder 为独立权威边界。当前只有隔离测试提供持有者。正式计划执行仍拒绝 `ALARM_DELIVERY_RUNTIME_UNAVAILABLE`，未开启正式发送、调度或查询入口。未改 SDK、通用日志格式、表、工作台或其他工位。

## 持有顺序与待接能力

1. 确认原计算帧和交接，扫入交付日志。RESERVE 持久后，携带实际尝试号、效果、原批、正文摘要、信封、业务号、范围和交付锚点，由独立持有者按当前租约代次比较并更新。首次创建成功、读回相符且再次核权后才能 PUT。再次读到相同持有值不产生发送权。
2. 持有未获确认不得发出。响应丢失、已持有但 PUT 前中断、目标已见但 CONFIRM 未提交，都不能换号补写。未决不被恢复责任覆盖。旧代迟到确认不能获得当前租约。查证未命中也不视为可重发。只有原确认已持久化并与前一持有逐项一致才推进下一笔。
3. 重开必须先拿到独立持有者的最新证据，再用该证据校验完整日志前缀和原尝试。非空计算前缀缺证直接拒绝，包含尚未首次发送的情形。旧锚点可以匹配已丢失较新 RESERVE 的历史前缀，因此不能从待查日志自取锚点。当前控制端没有独立持久持有者，测试内存持有只覆盖同进程换代。
4. 正式接入还需控制端受保护持久持有和按原号只读查证。建议按空间、逻辑运行、原分区、计划、目标版本及资源摘要定位，事务内检查固定会话与代次，拒绝旧代覆盖。结果分列计算提交、未领取、原尝试未知及确认，按字段权限投影，不能从接收时刻推断确认。GET 不发出外部请求，不更改交付日志和计算头。

## 静态核对与待跑用例

已核 [双泵原件](../../build-support/local-integration/pump-samples/v2/two-minutes.json) 的 s1 至 s50 与 7 条控制行，切点依次为 24、42、48、50 报。已检查变更路径、Java 括号配对、文档链接、配置镜像和差异空白。两个配置文件沿用原 CRLF，普通 diff --check 将 CR 视为空白，另用单次 `git -c core.whitespace=cr-at-eol diff --check` 复核，不修改仓库设置。Git 提交时提示共享 packed-refs.lock 已存在，未操作该锁，逐笔回读父提交。

| 定向类 | 待核对断言 |
| --- | --- |
| AlarmDeliveryApprovalTest、AlarmDispatchTest | 旧命令字节、审批、签发范围、旧代与错绑定、重复请求拒绝 |
| GuardedSendTest | 固定契约向量与内存故障注入，覆盖无候选、预留失败、持有丢应答、持有后停领、确认前中断、迟到确认、旧锚点丢尾、空前缀和同序异摘要 |
| AlarmOutboxIT | 两种映射、同批与跨批冲突、未提交与已提交原号恢复、实物回环查证、撤权和换代。复用原五包与测试时钟，独立新修订的计算日志和交付日志，不构造正式 START 或设备证明 |
| AlarmReceiptLossIT、AlarmGraphKafkaIT、PowerHttpIT、TargetDeliveryTest、DeliveryJournalTest、HttpDeliveryTest | 旧图审计与原独立消费者、功率及通用交付回归 |

放行后按[原定向步骤](alarm-receipt-verification.md)核实 Java 17、仓内配置、离线预热缓存、归档和本机夹具。所有 Maven 调用都要显式包含 `-o -gs $settings -s $settings`，两项均指向同一个仓内文件，输出先脱敏。沿用其 PowerShell 的 `$common` 及工作目录，依次追加以下选择，逐次核查退出码和实际报告。当前未执行。

```powershell
mvn @common -pl control-service '-Daether.priority.SimpleLocalRepositoryManagerFactory=100' '-Dtest=AlarmDeliveryApprovalTest,AlarmDispatchTest'
mvn @common -pl worker-service '-Dtest=GuardedSendTest,TargetDeliveryTest,DeliveryJournalTest,HttpDeliveryTest'
mvn @common -pl worker-service '-Dtest=AlarmOutboxIT'
mvn @common -pl worker-service '-Dtest=AlarmReceiptLossIT,AlarmGraphKafkaIT,PowerHttpIT'
```

未覆盖控制端真实持有、发布授权、进程崩溃、现场证明、独立受管连续段和五图整体验收。未作性能判断。
