# 持续告警的控制持有与原号读回

基线 `f1044efad04e52d022714a4392234d278ece6e1e`。本轮只交静态核对和测试源码。控制事务可以承担独立持有，但现有表和回调缺少逐笔证据。下文的单表、事务内操作和会话消息均为后续建议。未改生产代码、数据库、协议或准入，正式执行继续拒绝 `ALARM_DELIVERY_RUNTIME_UNAVAILABLE`。旧审计图仍零外发。

## 可复用的边界

| 入口 | 现状及限制 |
| --- | --- |
| [ManagedRunLifecycle.reserve / withCurrent](../../control-service/src/main/java/io/gewu/platform/control/application/ManagedRunLifecycle.java) | 同一事务按空间、规则、运行锁定控制行，核对运行未中断、版本、阶段、分区、持有者、计算代、许可、状态格式和无未决写权。再经 [ManagedRunHost.access](../../control-service/src/main/java/io/gewu/platform/control/application/ManagedRunHost.java) 检查原固定会话在线。继承位置只约束下界，大于继承头仍要按原意向核精确前驱。 |
| [PartitionAuthority](../../control-service/src/main/java/io/gewu/platform/control/application/PartitionAuthority.java) | [V047](../../control-service/src/main/resources/db/migration/V047__managed_partition_authority.sql) 的[计算意向](../../control-service/src/main/resources/mapper/ManagedComputeAttemptMapper.xml)保存前后位置、边界及结论。[独立租约](../../control-service/src/main/resources/mapper/ManagedDeliveryLeaseMapper.xml)保存会话、代次、到期和绑定摘要。两者都不能还原逐条信封、业务身份、原尝试及最后确认。latest 和 lease 按分区取最新行并加锁。original 先核当前权再单查，不能用作写入时的原子判据。committed 还限制原帧与当前计算同代，不能直接拿来证明跨代继承。 |
| [SamplingRuntimeSessions](../../control-service/src/main/java/io/gewu/platform/control/application/SamplingRuntimeSessions.java) | 回调先匹配完整预留回执、固定会话、派发和计划分区。带目标的原帧现在先 checkDelivery 再 register，方法之间仍可换租。单独 reserve 只验计算权。必须让下文的复核和写入共用最外层事务。内存 alarms、alarmResults 和 decisions 在重启后不能证明没有派发。 |
| [AlarmDispatch](../../control-service/src/main/java/io/gewu/platform/control/application/AlarmDispatch.java) 与 [AlarmChannel.Start](../../execution-plan/src/main/java/io/gewu/platform/plan/AlarmChannel.java) | 只认显式审批、原主体和原修订，核准索引 2 且阶段为 sustained-alarm、分区 p0、端口 out。原 mapping 与内部 count 保留。当前用运行修订设置交付代，Start.digest 包含该代和固定会话。相同计算代独立换租需要单独发放新交付许可，不能改写原命令或拿旧摘要当新许可。 |
| [ManagedRunCommands](../../control-service/src/main/java/io/gewu/platform/control/application/ManagedRunCommands.java) | lookup 读原命令决定及当时快照，含主体和空间核查。相同确认重复 execute 会重入运行事务并可能调用 ensure，返回已存决定，不应新增业务记录。已有 originalPower 只适用功率。带目标的告警在没有结果时，未派发 GET 为 404，已派发的 GET 或重复推进请求保留 503 未知。没有跨进程告警投影。 |

## 下一阶段的最小持久化

建议只增加控制库 `managed_alarm_delivery` 一张 InnoDB 表。按原空间、规则、逻辑运行、START 请求号和原分区唯一定位头。分区摘要还要逐项复核空间、运行、版本、阶段和分区，不能替代规则和授权。固定业务范围另绑定原主体、组织、服务主体、原图和计划指纹、来源快照、定义及版本、机组、目标和修订、资源和端点摘要、计算与交付的物理日志身份及冻结起点。会话和交付代可变，不能参与原命令或业务去重键。更换目标或修订不能另起一条同名空账。

- 头行持有格式、修订、当前许可摘要与代次、最近计算意向及已提交头、未决候选数量及摘要、正式责任尾序、首个未结位置、最近外发前锚点、已确认前沿及明细完整性摘要。保留原号的派发标记，先持久登记再尝试调用 Worker。结果丢失或进程重开只能查原号。
- 明细按原帧引用和帧内顺序唯一。保存计算、结果及目标下标，原业务键、触发、mapping 信封 resultKey、业务 eventId 即 payloadRef、正文摘要、绑定和物理效果号。正式顺序和业务唯一键仅在提交时占用，候选和排除行留空。正式行在原业务范围及目标内双向约束信封和业务号，异文拒绝。持有后保存原尝试、原交付代、RESERVE 顺序和摘要、扫描头、释放前沿，最后保存对应的 CONFIRM 位置、摘要和回执。未决不得覆盖或回收。头、原帧、原文、租约与日志按共同可恢复前沿保留。
- 一个独立 Mapper.xml 只访问这一张表。按帧批量保存候选，按头和顺序索引读取未结明细，按业务键批量查重。头更新核对原修订和前驱，影响行数异常整笔回滚。沿用现有单表 Mapper 读取运行、计算和租约，不做跨表 SQL。

### 锁与失败顺序

同一数据源、同一最外层事务，依次锁运行控制行、该分区计算意向、最新交付租约、告警头、按固定顺序排列的明细。已有操作重入同一运行锁时不能释放外层锁。首次无行由运行行串行化并以唯一键兜底。外部认证、原件和已提交日志读证在锁外完成，事务内只核受保护材料、当前权限和精确版本。禁止在控制事务中调用目标、Worker 或 Kafka。失败使整个事务回滚，最外层提交成功前不向调用者返回领取成功。

1. **首次签发**只接受明确的新运行和可信空起点。原租约、任何计算意向或其它历史存在而头缺失时停止，包含已排除的原帧。首次租约、空头和原号派发标记同事务提交。新交付代严格递增且续接原头，不能经 GET、重复命令或 Worker 自助续租。
2. **登记**在 register 收到完整帧时核精确前驱、输入位置、原许可、当前租约、计划、同批和已提交前缀。复核原件、双身份、目标和交接同文同序。登记 UNKNOWN 意向和已核候选同事务，空输出帧也要保存零候选摘要。未知时不领、不释放、不换号跳段。历史重复须与原摘要相符。
3. **结算**只接收原 Lookup。按完整引用核原意向、候选数量和摘要。COMMITTED 才在同一事务推进计算头、按原顺序形成唯一责任。缺件、错位、同号异文或结论矛盾整笔拒绝。重复结算只核原结论及已形成的明细。NOT_COMMITTED 必须来自隔离旧生产者后的原结论，保留排除记录，不占正式顺序或业务号。原帧摘要仍不可重登，获准换计算代后可提交同业务号的新帧。
4. **外发前**只允许已查实提交且顺序最前的未结责任。交付日志 RESERVE 持久后，本次真实尝试、绑定和精确前缀随持有请求一并核对。头及明细比较并更新，仅首次写入返回首次持有。重复回读只表示已持有。持有确认后还须回读并再次核同代实时写权，才允许原调用在事务外 PUT。无候选、预检、查证均不增加持有。撤权、失效、换代、错会话或绑定漂移均拒绝写入。
5. **确认**需核对固定物理日志已提交前缀内的原 CONFIRM、原持有位置、效果、尝试、正文与回执。仅有 HTTP 成功、Worker 报文或某个较大序号不足。旧代迟到回传拒绝，新代可按当前许可核回原代同笔证据，不换尝试。逐笔保存确认，包括最后一笔，不能只靠下一次持有顺带确认。触发未知时恢复计算和内部计数可继续，恢复交付保持等待。

### 固定会话与原号读回

后续需扩展 [SamplingRuntimeWire](../../control-service/src/main/java/io/gewu/platform/control/application/SamplingRuntimeWire.java)、[RuntimeCallbackController](../../control-service/src/main/java/io/gewu/platform/control/api/RuntimeCallbackController.java) 与 [RuntimeControlClient](../../worker-service/src/main/java/io/gewu/platform/worker/client/RuntimeControlClient.java) 的受认证固定会话消息。按原槽回执、当前许可、独立交付代和原绑定核权，在 Worker 宿主内适配 [AlarmFence.Holder](../../worker-service/src/main/java/io/gewu/platform/worker/host/AlarmFence.java)。最小增量为读取最新保护点、首次持有比较更新、已提交确认回传，以及控制宿主签发独立换代材料。原计算 register 和 settle 传参可复用。当前 Holder.latest 的空值无法区分非空计算头且从未持有与丢证，create 也不能单独回传末笔确认，正式放行前须补齐。

原号查询先核当前读权、租户组织、服务主体、原操作人、空间、运行及字段权限，再按原决定和同一一致性快照投影。响应前复核授权。分列原请求和决定、原计算已提交头及待查候选、按序的未发送、原尝试未知和回执已确认。缺头、缺行或不能证实最新时标明证据不足，不投影为零。只展示获准字段。GET 及重复 POST 都不得触发计算、补扫、抢租、持有、外部 LOOKUP 或结算。明确授权的交付执行步骤才可单独查原尝试。

| 故障点 | 处理 |
| --- | --- |
| RESERVE 已落，无法证明持有 | 禁止 PUT。只读比对原持有、完整日志和原号。未能证明安全时停在原笔。 |
| 首次持有应答丢失，或应答已到但 PUT 前中断 | 均按原尝试未知。即使返回相同持有值也无第二次发送权。目标查无也不能据此重领。 |
| 目标已收但响应丢失，或回执已见而 CONFIRM 未提交 | 新代只查原尝试。确认落盘并核回后按原号结算。下一次独立授权动作才可领取恢复。 |
| 已有头但明细丢失、错位或被旧明细替代 | 按头、正式顺序、摘要、已提交计算头和原交付证据拒绝恢复。 |
| 头与明细一起退回旧快照 | 同一计算头、同一交付代内也可能发生。内部一致性检查无法发现。旧检查点匹配某段前缀也不能证明尾部完整。 |

**恢复限制**

正常运行中独立控制事务可防 Worker 日志丢尾。若控制库自身可能回退，须有独立于还原集、覆盖最近一次可发送前持有的可信最新位置和原证据，并核实未丢失后续确认。不能从待查日志或旧备份自取最新证明。若连租约、意向和头一起丢失，空表也不能证明从未签发。没有独立见证或受保护的无损恢复保证时，隔离该运行并停止发送与重建。单表方案本身不提供跨库灾备证明。

### 升级与回退

先建空表和唯一约束，再部署兼容旧消息的控制与 Worker，双端能力和授权齐备前保持关闭。旧审计图、已有无目标命令和非告警路径不补行、不改摘要、不外发。仅新修订显式审批后才可初始化。回退前先停领、隔离旧写权、按原号查明在途并保留证据。仍有未决或不能核实新格式时，只允许保持拒绝和保留可读版本，禁止删除表或把已绑定运行降格为审计图。未改变 C106 试算或正式准入。

## 本轮静态样本及复跑范围

- [AlarmLeaseBoundaryTest](../../control-service/src/test/java/io/gewu/platform/control/application/AlarmLeaseBoundaryTest.java) 在 `9e605067`、`8207e53a` 使用原通用受管样本、真实运行与分区检查、Spring 事务传播及内存资源替身。覆盖同计算代换租、旧权和断会话、首次租约与空头回滚、换租与头明细回滚、意向与候选回滚、未决原号及重复 START。占位标记只用于检查外层回滚，不证明数据库或正式告警授权。
- `2a0578a2` 的 [AlarmTestLog](../../worker-service/src/test/java/io/gewu/platform/worker/host/AlarmTestLog.java) 只在原批模式保留登记帧及隔离排除结论。[AlarmOutboxIT](../../worker-service/src/test/java/io/gewu/platform/worker/host/AlarmOutboxIT.java) 两种映射各取四个提交批和一笔排除。首次排除后只切换隔离计算代。两次 CONFIRM 后分别用 PowerLog.verifyDelivery 只读复核独占日志前缀，再由 [AlarmAuthoritySample](../../worker-service/src/test/java/io/gewu/platform/worker/host/AlarmAuthoritySample.java) 离线重放候选、原持有、换代、确认与丢尾。该样本的请求号为测试键，不代表真实 START。读证只能证明所读前缀与内存索引相符，未提供独立灾备见证。
- 丢持有应答、持有后发送前中断、已见回执但确认前中断由原 [GuardedSendTest](../../worker-service/src/test/java/io/gewu/platform/worker/commit/GuardedSendTest.java) 分开注入。离线样本检查相同未知投影，不把这些内存故障写成真实进程崩溃。原四行回环断言仍为 PUT、GET、GET、PUT，测试时钟不代替设备证明。

本轮只核对源码、变更范围、括号、文档链接、差异空白和[双泵原件](../../build-support/local-integration/pump-samples/v2/two-minutes.json)的 50 报、7 个动作及 24、42、48、50 切点。提交时 Git 提示已有共享 packed-refs.lock，未触碰该锁，逐次回读父提交。未运行 JVM、构建、数据库、Kafka、回环或浏览器。未验证编译、真实事务回滚和并发锁、跨进程持久读回、外发恢复、设备证明或五图联验。[上轮结果](alarm-outbox-verification.md)不计入本轮。

放行后从 platform 按[离线前置步骤](alarm-receipt-verification.md)先核路径、Java 17、预热缓存及夹具。所有 Maven 指令均使用其中的 `$common`，含 `-o -gs $settings -s $settings`，两个配置参数都指仓内 build-support/maven-central.settings.xml。串行执行[原定向步骤](alarm-outbox-boundaries.md)，控制选择器加入 AlarmLeaseBoundaryTest，保留 AlarmDeliveryApprovalTest 与 AlarmDispatchTest。Worker 先跑 GuardedSendTest 等四类单测，再按原六模块归档步骤执行，单独跑 AlarmOutboxIT，最后跑 AlarmReceiptLossIT、AlarmGraphKafkaIT、PowerHttpIT。逐次核对退出码和实际报告，只保存脱敏信息。
