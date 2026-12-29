# 交付确认提交前的持久租约换代

2026-12-29 北京时间。静态准备版本 `7de5a21f48cbe94bcbbd0bca64e9bf395d10da30`，补充回执号核对和脱敏输出后的实测源码 `cf5f35ccb0e28ca9a0b1ce9928acdd46de16a54f`。独占运行一次，首次通过，见[脱敏记录](delivery-lease.txt)。

**同一分区 p0、计算代次 1 和原目标绑定下，租约 7 的确认已送达 Kafka，但未提交。租约 8 恢复后只查询原尝试，503 时释放前沿保持 0，查到原回执并提交后才推进到 1。目标只生效一次。**

## 现有证据与新增边界

- [PartitionRestartMysqlProbe](../../java/io/gewu/platform/control/application/PartitionRestartMysqlProbe.java) 检查控制事务重启、搬移及租约 7→8，计算结论由样本提供。[WorkerTransferProbe](WorkerTransferProbe.java) 已覆盖 MOVE 后拒绝旧会话及新方查询原尝试，旧方在发起查询前已经失权。
- [DeliveryKafkaRestartIT](../../../../../worker-service/src/test/java/io/gewu/platform/worker/commit/DeliveryKafkaRestartIT.java) 在真实交付日志和双回环下覆盖子进程退出，撤权由内存变量触发。
- 本例保持同一 Worker 身份、计算许可、分区与目标修订。旧代 GET 查到有效回执后，第一次写权检查通过。第二次检查位于 Kafka 发送确认后、事务提交前，此时控制探针核实没有外层事务，调用 PartitionAuthority.issue 独立提交租约 8，随即用原租约 7 执行 checkDelivery。原计算许可仍然有效。

## 隔离执行入口

按 control-service、worker-service 的顺序串行执行定向 test-compile 和 build-classpath，均成功，分别核实 150、131 个依赖路径。每次 Maven 均用预热缓存、离线 -o，-gs 与 -s 同时显式指向仓内 platform/build-support/maven-central.settings.xml。构建退出后，入口为 `python -B mysql_probe.py --delivery-lease CONTROL_DEPS WORKER_DEPS`，后两个参数依次替换为两份清单的绝对路径。

沿用 MYSQLD 对应的 MySQL 8.0 工具及 GEWU_JOURNAL_KAFKA_LIBS 对应的 Kafka 4.1.2 离线发行依赖。该模式在新临时目录合并测试类路径，先单独编译 [控制探针](DeliveryLeaseProbe.java) 和 [Worker 用例](DeliveryLeaseRecovery.java)，再复用 [隔离脚本](mysql_probe.py) 创建回环临时库，安装原 V046、V047。单个探针 JVM 使用独占 Kafka 两个主题、独立归档和单目标持久回环。原有入口与正式模块依赖保持不变。

## 实际断点与回读

| 阶段 | 实测结果 |
| --- | --- |
| 原批提交 | 由原 START 命令回读计算许可，复用 PartitionRestartSample 首批。MySQL 原意向与 Kafka 计算帧一致，输入 0→10。租约 7 预留一笔，PUT 落盘返回 204，未决释放前沿为 0 |
| 旧确认失权 | 首次 GET 返回 200，独立事务签发租约 8。原计算许可通过，租约 7 在提交前被 DELIVERY_LEASE_DENIED 拒绝，日志封停。两租约同一到期时间，拒绝时均未过期 |
| 重建实例 | 关闭原池及两本日志，重新建立连接池和 Mapper。只传旧交付锚点，重新读库验证租约 7、8 和唯一原帧。旧代及错误绑定被拒，正确绑定 8 恢复原尝试，拒绝再次预留或 SEND |
| 未决与释放 | 新代 GET 返回 503 时锚点不动。再次 GET 返回 200 时释放到 1。落盘记录仅一次 PUT，三次 GET 无正文，目标、效果、尝试和摘要全程相同 |
| 独立回读 | Kafka 交付日志 read_uncommitted 有 7 条业务事件，read_committed 有 6 条。只移除位置 8 的旧 CONFIRM 后，两个视图的业务事件逐条相等，已提交序号连续 |

| Kafka 物理位置 | 交付代次与事件 | read_uncommitted | read_committed |
| ---: | --- | --- | --- |
| 6 | 7，原尝试 RESERVE | 序号 4 | 序号 4 |
| 8 | 7，旧确认 CONFIRM | 序号 5 | 不可见 |
| 10 | 8，新授权 GRANT | 序号 5 | 序号 5 |
| 12 | 8，最终确认 CONFIRM | 序号 6 | 序号 6 |

回环先同步落盘再返回 204。首次 PUT 后读取的回执号、位置 8 和 12 从 Kafka 原消息解出的回执号，以及最后重读效果文件的回执号，均为 `stored-cb046299-a402-4015-a022-87a2877f3ef2`。两条确认均用原尝试校验，效果号、尝试号、目标及正文摘要匹配。首个 GET 200 属于旧代，后两次 GET 503、200 属于新代。重开连接池前后 MySQL 租约记录从一条变为两条，原帧与绑定摘要未变。完整标识、物理位置、请求字节数见原始记录。

## 资源和限制

MySQL 8.0.46、Kafka 4.1.2 单节点与 HTTP 回环均为本轮独占临时实例。脚本和外层检查均正常退出，复核观测到的 15 个 PID 无存活，49497、49498、49499、51980 无监听，临时实例目录已回收。脱敏记录 SHA-256 为 `78204d1cf2262dffa0b92ed4469ec767796329677eefc59f2bf1578ee5906206`。

准备回执、计划、单目标绑定口径、归档额度及切换时机由夹具提供。测试直接调用应用层，复用 WorkerTransferProbe 的绑定摘要及现有 RuntimeAccess.Control 接口。检查授权时必须访问控制库，不读取预录的批准结果。此用例不覆盖正式固定会话远程鉴权、MOVE、跨 JVM 中断、数据库或 broker 故障，也不证明最后一次复核与 Kafka 提交之间存在跨库原子性。
