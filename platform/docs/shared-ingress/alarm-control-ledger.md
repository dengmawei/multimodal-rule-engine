# 持续告警控制账首段

基线保留在 `93034a3d2db81aa3b240f233cf0d1f328880dc2f`，原方案见[控制持有与原号读回](alarm-control-holding.md)。本轮只做源码与静态检查，未编译、未运行测试、未操作数据库。目标图在原正式准入处保持关闭，[控制派发](../../control-service/src/main/java/io/gewu/platform/control/application/SamplingRuntimeSessions.java)也在调用 Worker 前显式拒绝 `ALARM_DELIVERY_RUNTIME_UNAVAILABLE`。未开放试算或外发。

| 固定提交 | 变更 |
| --- | --- |
| `793247cd75d05b3360a53e9be65941b13e35232a` | 独立 [V048](../../control-service/src/main/resources/db/migration/V048__managed_alarm_delivery.sql)，仅新增 managed_alarm_delivery 一张 InnoDB 表。旧迁移和升级检查器未改。 |
| `82f2c6f2` | [单表 Mapper](../../control-service/src/main/resources/mapper/ManagedAlarmDeliveryMapper.xml) 与[语句展开测试](../../control-service/src/test/java/io/gewu/platform/control/application/AlarmDeliveryMappingTest.java)，沿用 RunTransferMapper 接口及原事务数据源。 |
| `a93c236a` | [分区原意向](../../control-service/src/main/java/io/gewu/platform/control/application/PartitionAuthority.java)、[会话账本](../../control-service/src/main/java/io/gewu/platform/control/application/AlarmDeliveryLedger.java)及[批量明细](../../control-service/src/main/java/io/gewu/platform/control/application/AlarmDeliveryEntries.java)。未改 Worker、传输协议或共享准入。 |
| `58349adb` | [事务内存夹具](../../control-service/src/test/java/io/gewu/platform/control/application/AlarmLedgerFixture.java)和[控制回归](../../control-service/src/test/java/io/gewu/platform/control/application/AlarmDeliveryLedgerTest.java)。合成控制向量只用于分支及事务传播测试，不能作为正式签发、Kafka 结论或接收端实收证据。 |

## 持久化和事务

- 新目标修订的原 START 成功后，[运行事务](../../control-service/src/main/java/io/gewu/platform/control/application/ManagedRunLifecycle.java)才为这次固定会话建立空起点见证。重复命令、查证、旧审计和非告警路径均不初始化告警账。原分区严格限索引 2 且为 sustained-alarm.p0，来源端口为 out。原审批、主体、空间、命令、目标版本、资源和端点摘要、快照、固定存储及计算许可由原决定、审批和派发摘要绑定。
- 按运行、计算原意向、独立租约、零号头、物理明细顺序加锁。首次签租与空头同事务，已有租约、意向或残留明细时拒绝补头。头修订比较更新，明细主键按原分区与物理行号递增。按 128 行分页复核连续位置和前缀摘要，按批写入与结算。128 是 SQL 批大小，原通道 32 报上限未变。
- register 在同一事务中保存计算原意向及完整帧所派生的已核候选。逐条保留原批引用、计算位置、结果位置、原业务键及触发、信封键、业务 eventId、目标、正文摘要、输出和效果身份。映射交接与目标沿用原检查。重复效果或换信封、同号异文均拒绝，不借已排除行占用正式业务号。
- settle 只取原 Lookup。UNKNOWN 继续阻断，不能重登或换号。COMMITTED 才按原序分配正式序号及两个唯一键。NOT_COMMITTED 仅标记排除，保留原帧与明细。空输出批仍检查原意向、结论和计算头。重复结论须复核原租约和前缀，不能再次入序。任何缺行、错位、摘要变化、受影响行数异常、过期或失权均使整笔回滚。控制事务不调用目标。
- 最外层 afterCommit 才更新会话内见证。丢失应答后只能从固定会话按原号核对。头、明细、意向和租约整体回退时，本次会话仍可用独立保存的最新头拒绝旧快照。跨进程时无此见证，不提供从待查库自举的恢复入口。若整个运行及原决定也被回滚而重启，单库无法辨别旧运行与全新命令，仍须独立灾备见证或受保护的无损恢复保证，不能据空库开放发送。

## 同计算代换租和原号读取

控制宿主的内部 rotateAlarm 可在原租约有效期内提高交付代次，用于隔离旧写者，不延长原时限。原计算许可和原签发摘要保持不变。允许带 UNKNOWN 换租，但不清除意向或候选。迟到的旧 register、settle、交付预检均拒绝。旧协议中的登记和结算没有独立租约字段，严禁从数据库最新值补齐。将新代拼回旧 START 会改变摘要，同样拒绝。当前换租后停领，不能继续计算登记或代替原笔结算。

原协议 latest、original 和内部 inspectAlarm 使用相同的固定会话、原命令及前缀核查，读回原计算头、原意向及结论、交付代、见证修订、候选数和已提交未发送数。读回不续租、不持有、不做目标 LOOKUP。当前没有持有或确认写入，不投影已生效。安全接续还需要新代明确授权、原命令及原会话或受控接管证明、原帧摘要和精确前驱及位置、独立最新见证、隔离原生产者后完整日志的原笔结论。外发前持有、已提交 CONFIRM 证据、跨进程恢复、浏览器查询均未接入。

## 待放行的定向核验

1. [原基线步骤](alarm-control-holding.md)与当前变更独立保留。先核 `93034a3d` 的 AlarmLeaseBoundaryTest、AlarmDeliveryApprovalTest、AlarmDispatchTest 及 AlarmOutboxIT。若旧源码编译有问题，保留首轮脱敏失败并单独提交修复，不混入账本改动。
2. 当前控制侧待跑 AlarmDeliveryMappingTest、AlarmDeliveryLedgerTest、AlarmLeaseBoundaryTest、AlarmDeliveryApprovalTest、AlarmDispatchTest、ManagedRunLifecycleTest、ManagedStartDispatchTest。新增源码有 12 项账本测试和 1 项 Mapper 参数测试。重点核对首次签租与缺头、旧审计零行、候选与原结论、换租迟到、重复、同号异文、回滚与应答丢失、缺证、整套回退及跨批分页。内存事务替身不验证 InnoDB。实际迁移、回退、并发锁和单表 SQL 执行另需获准隔离环境。
3. 只有获准后才按[仓内离线前置](alarm-receipt-verification.md)核对 Java 17、预热缓存和仓内设置。每次 Maven 均用其中的 `$common`，含 `-o -gs $settings -s $settings`，两个路径同时指向 platform/build-support/maven-central.settings.xml。控制侧沿用[原控制选择器](alarm-outbox-boundaries.md)的本地仓库参数，按上述类名定向替换。Kafka 及回环仅在独占另行放行后执行。
4. 本轮静态核对了 Java 括号、XML 结构和单表访问、DDL 仅新增一表、双行示例参数占位数、文档链接、变更范围与差异空白。按头、明细、插入、头更新、明细结算的顺序，静态占位数为 1、3、20、4、17。尚未由 MyBatis 展开。Git 提交时提示共享 packed-refs.lock 已存在，未操作该锁，逐笔核对父提交。未开展 C104、性能、容量或五图验收。
