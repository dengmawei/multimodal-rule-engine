# 交付确认提交前的持久租约换代

基线 `be2f53eb35ba902d7ee13749c11956a53d65dd60`。**本轮仅静态准备，未编译、未启动 JVM、MySQL 或 Kafka。下表是待验证的断言。**

## 现有证据与新增边界

- [PartitionRestartMysqlProbe](../../java/io/gewu/platform/control/application/PartitionRestartMysqlProbe.java) 检查控制事务重启、搬移及租约 7→8，计算结论由样本提供。[WorkerTransferProbe](WorkerTransferProbe.java) 已覆盖 MOVE 后拒绝旧会话及新方查询原尝试，旧方在发起查询前已经失权。
- [DeliveryKafkaRestartIT](../../../../../worker-service/src/test/java/io/gewu/platform/worker/commit/DeliveryKafkaRestartIT.java) 在真实交付日志和双回环下覆盖子进程退出，撤权由内存变量触发。
- 本例保持同一 Worker 身份、计算许可、分区与目标修订。只在旧代 GET 查到已生效回执、确认已送达 Kafka 但尚未提交时切换独立交付租约。旧代计算许可仍应可用，以区分租约失效与整个分区换主。

## 隔离执行入口

后续取得独占时段后，按 control-service、worker-service 的顺序分别对当前版本做定向 test-compile 和 build-classpath。每次 Maven 均用预热缓存、离线 -o，-gs 与 -s 同时显式指向仓内 platform/build-support/maven-central.settings.xml。两份测试依赖清单分别保存，使用绝对路径。构建退出后，入口为 `python -B mysql_probe.py --delivery-lease CONTROL_DEPS WORKER_DEPS`，后两个参数依次替换为两份清单的路径。

沿用 MYSQLD 对应的 MySQL 8.0 工具及 GEWU_JOURNAL_KAFKA_LIBS 对应的 Kafka 4.1.2 离线发行依赖。该模式在新临时目录合并测试类路径，先单独编译 [控制探针](DeliveryLeaseProbe.java) 和 [Worker 用例](DeliveryLeaseRecovery.java)，再复用 [隔离脚本](mysql_probe.py) 创建回环临时库，安装原 V046、V047。单个探针 JVM 使用独占 Kafka 两个主题、独立归档和单目标持久回环。原有入口与正式模块依赖保持不变。

| 阶段 | 应核对的原件与结果 |
| --- | --- |
| 原批提交 | 由原 START 命令回读计算许可，复用 PartitionRestartSample 首批。MySQL 原意向与 Kafka 计算帧一致，输入 0→10。租约 7 预留一笔，PUT 落盘返回 204，未决释放前沿为 0 |
| 旧确认失权 | 首次 GET 返回 200，独立事务签发租约 8。原计算许可通过，租约 7 在提交前被 DELIVERY_LEASE_DENIED 拒绝，日志封停。两租约同一到期时间，拒绝时均未过期 |
| 重建实例 | 关闭原池及两本日志，重新建立连接池和 Mapper。只传旧交付锚点，重新读库验证租约 7、8 和唯一原帧。旧代及错误绑定被拒，正确绑定 8 恢复原尝试，拒绝再次预留或 SEND |
| 未决与释放 | 新代 GET 返回 503 时锚点不动。再次 GET 返回 200 时释放到 1。落盘记录仅一次 PUT，三次 GET 无正文，目标、效果、尝试和摘要全程相同 |
| 独立回读 | Kafka 交付日志 read_uncommitted 应有 7 条业务事件，read_committed 应有 6 条。只有租约 7 的 CONFIRM 被排除，两代回执应与目标文件一致 |

## 静态核对与限制

Python AST 解析通过。仅提取入口选项判断，核对原四种模式与新模式互斥，两种缺参调用均拒绝。按源码核对 RuntimeAccess.delivery → PartitionAuthority.checkDelivery 的实时检查、KafkaBatchLog 发送后复核与失败中止顺序、原件预留顺序及现有单表回读 Mapper。Java 仅做源码检查，未验证编译、数据库连接、实际提交或进程回收。

准备回执、计划、单目标绑定口径、归档额度及切换时机由夹具提供。测试直接调用应用层，复用 WorkerTransferProbe 的绑定摘要及现有 RuntimeAccess.Control 接口。检查授权时必须访问控制库，不读取预录的批准结果。此用例不覆盖正式固定会话远程鉴权、MOVE、跨 JVM 中断、数据库或 broker 故障，也不证明最后一次复核与 Kafka 提交之间存在跨库原子性。
