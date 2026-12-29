# 告警交付账本的控制层事务核对

## 本轮范围

固定合并提交 `67b8c855f6e4ad03edae119f26bdd38e86cb4af2` 的两个父提交依次为
`eb5b766acc72e4cbb5cdb3e2346cd03fcc7a42bb` 和 `5449ceb4145d45568698f20ad25f44fb45449839`。
预合树与提交树同为 `789076102287fe625aff68e5c0bde965a9bcfd19`。

准备阶段只核对脚本参数分流、迁移文件路径、四份单表 XML 和探针调用点。
放行后在干净提交 `6746b6f67cc3291faf4e0e64f831e6753f11d234` 上首次定向编译及独占 MySQL 8.0.46 实测均成功。
V048 与第二父提交的 Git 对象相同，均为 `93d3325a0d6d672ca5a259e477e9afb094aa563f`。本次未修订探针、断言或生产代码。

原有 `AlarmDeliveryLedgerTest` 用内存事务与模拟 Mapper 验证业务规则，
`AlarmDeliveryMappingTest` 检查映射。分区重启模式仅安装 V046、V047。
[控制探针](../../java/io/gewu/platform/control/application/AlarmLedgerMysqlProbe.java)
沿用生产 `ControlPersistence.sessions`、`RunTransferMapper`、`DataSourceTransactionManager`
和运行行锁，增加 V048 头与明细的原件核对。

## 独占执行条件

本工位使用 Java 17 串行定向编译 control-service 和所需依赖，生成该模块 test 作用域的依赖路径清单。
所有 Maven 调用都须先核实仓内 `platform/build-support/maven-central.settings.xml` 绝对路径，
对 `-gs` 和 `-s` 同时传入该路径，使用 `-o` 和预热缓存。
`CONTROL_DEPS` 代表清单文件路径，内容为按本机类路径分隔符连接的绝对路径。
该模式直接加入本次编译的 `target/test-classes` 和 `target/classes`，不读取旧测试报告。

将进程级 `MYSQLD` 指向独立 MySQL 8.0 发行目录的服务端，要求同目录有 mysql.exe、mysqladmin.exe。
在本目录运行 `python -B mysql_probe.py --alarm-ledger CONTROL_DEPS`。
[入口](mysql_probe.py)仅创建本轮随机回环库，依序安装 V046、V047、V048，使用临时测试账号执行。
无需 Worker、Kafka 或正式服务。正常完成要求进程退出成功且只出现一次 `alarm verified`，并核实临时库已关闭。

## 本次实测

Maven 以 `-pl control-service -am test-compile` 和 `maven-dependency-plugin:3.8.1:build-classpath` 串行完成定向构建，
退出码 0。仓内设置文件 Git 对象为 `ea64e2ee20d0abe6b4dcacd07de5339ff2689154`。
本次生成的 150 个依赖路径全部存在，测试类目录核到探针与四份单表映射。构建退出后才执行隔离入口。

服务端返回 MySQL 8.0.46，探针退出码 0，唯一终标为 `alarm verified`。下面保留同一次执行的脱敏输出。

```text
alarm fresh-start rollback=empty replay=unproven
alarm stage=issue lock=held rollback=unchanged committed=verified
alarm revision=1 lease=1 compute=0 attempts=0 rows=0 candidates=0 formal=0 reads=unchanged
alarm stage=register lock=held rollback=unchanged committed=verified
alarm revision=2 lease=1 compute=0 attempts=1 rows=1 candidates=1 formal=0 reads=unchanged
alarm stage=exclude lock=held rollback=unchanged committed=verified
alarm revision=3 lease=1 compute=0 attempts=1 rows=1 candidates=0 formal=0 reads=unchanged
alarm stage=pages lock=held rollback=unchanged committed=verified
alarm revision=4 lease=1 compute=0 attempts=2 rows=130 candidates=129 formal=0 reads=unchanged
alarm stage=commit lock=held rollback=unchanged committed=verified
alarm revision=5 lease=1 compute=1 attempts=2 rows=130 candidates=0 formal=129 reads=unchanged
alarm stage=pending lock=held rollback=unchanged committed=verified
alarm revision=6 lease=1 compute=1 attempts=3 rows=131 candidates=1 formal=129 reads=unchanged
alarm hidden=0 refused=ALARM_LEDGER_UNPROVEN rollback=unchanged
alarm hidden=129 refused=ALARM_DETAIL_MISMATCH rollback=unchanged
alarm hidden=131 refused=ALARM_DETAIL_MISMATCH rollback=unchanged
alarm revision=6 lease=1 compute=1 attempts=3 rows=131 candidates=1 formal=129 reads=unchanged
alarm stage=rotate lock=held rollback=unchanged committed=verified
alarm revision=7 lease=2 compute=1 attempts=3 rows=131 candidates=1 formal=129 reads=unchanged
alarm old-lease=denied outcomes=both pending=retained
alarm revision=7 lease=2 compute=1 attempts=3 rows=131 candidates=1 formal=129 reads=unchanged
alarm verified
```

本轮观察到的 MySQL 子进程和探针 JVM 均退出，回环端口 62910 已无监听，唯一临时库目录及专属构建临时目录已移除。
未启动 Kafka，也未复用旧卷。

## 断言与原件

新 START 先回滚，确认运行行、原决定和签租见证均未留下。再次 START 取得本次许可。
另一个空会话重读同号决定仍应拒绝签租。探针不调用 `created`，不从控制快照重建最新见证。

以下每步先在外层事务内完成写入并强制回滚，再重新提交。第二个连接池的独立线程在写入期间
先读取原有已提交数据，再以 `FOR UPDATE SKIP LOCKED` 核对同一运行行受锁保护。
事务结束后重新查验锁释放和五张表的原件。物理明细行号不含第 0 行账本头。

| 头修订 | 操作 | 提交后核对结果 |
| --- | --- | --- |
| 1 | 首次签租 | 租约 1 和空头同时出现 |
| 2 | 登记首笔 | 第 1 行为候选，计算意向待决 |
| 3 | 原结论排除 | 第 1 行保留，不占正式序号 |
| 4 | 同一前驱登记新帧 | 第 2 至 130 行共 129 个候选，跨 128 条分页 |
| 5 | 原结论提交 | 正式序号 1 至 129，见证提交后模拟应答丢失，同号查证不写入 |
| 6 | 登记后继帧 | 第 131 行未决，计算头仍在前一提交 |
| 7 | 同一计算权换交付租约 | 租约 2 有效，旧权不能预检、结算或继续换租，未决行保留 |

每步按样本逐行比对原计算意向、租约、回调正文、业务键、正式顺序及头中前缀摘要。
按原请求与原帧读回期间未触发 Mapper 更新，错误请求号被拒绝。
换租前在三个必回滚事务中分别移走头、第 129 行及第 131 行，
原号查询、检查与结算均失败，回滚后原件不变。换租后旧权下的 `COMMITTED` 和 `NOT_COMMITTED`
均被拒绝，原计算权仍有效。129 条正式责任尚未发送，后继候选仍未决。

[测试样本](../../java/io/gewu/platform/control/application/AlarmMysqlSample.java)提供受控授权、计划形状、
准备回执、会话活性、计算帧和结论。固定版 `AlarmPlan.requireRuntime` 对带旁路的计划仍报
`ALARM_DELIVERY_RUNTIME_UNAVAILABLE`。本入口只核对控制层事务，不证明正式准入、跨进程恢复、
外部日志结论、目标实收或新租约下的实际交付。
