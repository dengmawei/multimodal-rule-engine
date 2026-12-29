# C108 #180 控制端分区恢复与 MySQL 事务回读

2026-12-29 北京时间，分支 `dengmawei/m3-c108-recovery-drill`。接续时工作区干净，HEAD 和远端分支均为 `12f7ebb36332bcc5ac8021fbc7765c7ee7349c84`。本轮代码 `d33e51c5620a680925a63c016756cf0a905574b5`，未做主线集成。

## 验证范围

[上一轮](c108-restart.md) 的 PartitionRestartTest 使用 Mapper 和事务管理器替身。既有 ManagedRunMysqlProbe 核对连接池重开、并发搬移及撤权，WorkerTransferProbe 还依赖 Kafka。本轮用 [同一隔离脚本](../../control-service/src/test/scenarios/run-transfer/mysql_probe.py) 新增的 `--partition-restart` 模式独立运行 [PartitionRestartMysqlProbe](../../control-service/src/test/java/io/gewu/platform/control/application/PartitionRestartMysqlProbe.java)，复用 ManagedRunMysqlProbe.openPool、[原批样本](../../control-service/src/test/java/io/gewu/platform/control/application/PartitionRestartSample.java)、正式 MyBatis XML、DataSourceTransactionManager、ManagedRunLifecycle 和 PartitionAuthority。无业务表、授权协议、锁序或生产配置改动。

Windows，Temurin 17.0.19，Maven 3.9.10，Python 3.11.9，MySQL 8.0.46 / InnoDB。每轮在控制服务 target 下创建新临时卷，随机回环端口、临时用户及独占库，加载原迁移 V046、V047。四个子 JVM 依次退出，MySQL 在该轮内连续运行。每阶段通过原 START 命令查许可，由合成样本重新算原帧引用，核对完整分区、代次、序号和摘要。每阶段结束时关闭连接池，再建连接池及应用对象读库。下列 `in` 表示意向记录中的输入起止位置，UNKNOWN 的终点不能作为已提交位置。lease 为核权成功的交付代次。

## 实际结果

```text
partition-state register revision=1 owner=1 lease=7 seq=1 in=0->10 outcome=UNKNOWN pending=true
partition-restart register OK
partition-state rollback revision=1 owner=1 lease=7 seq=1 in=0->10 outcome=UNKNOWN pending=true
partition-restart rollback OK
partition-state move revision=2 owner=2 lease=8 seq=2 in=10->11 outcome=UNKNOWN pending=true
partition-restart move OK
partition-state readback revision=2 owner=2 lease=8 seq=2 in=10->11 outcome=COMMITTED pending=false
partition-restart readback OK
```

| 阶段 | 预期与实际断言 |
| --- | --- |
| register | 计算代 1 的原批 1 登记并提交，计算结论暂缺。重开后按摘要回查，原批与最新意向相同，交付代 7 有效。 |
| rollback | 错摘要、未知结论和重复登记均拒绝。MOVE 返回 QUERY_ORIGINAL_COMMIT，拒绝决定持久化。随后探针用外层事务真实写入 COMMITTED、MOVE、新租约 8，事务内核对成功后标记回滚。重开及下一 JVM 均见原批 UNKNOWN、旧运行和租约 7，成功 MOVE 命令无记录。 |
| move | 同一结论重复结算幂等，反向改判被拒。旧拒绝命令重放仍返回原决定。新命令搬移到计算代 2，继承原批 1、位置 10 与未决交付。不能沿用或重签代 7，另签代 8。批 2 首个摘要明确未提交，禁止复用，另一摘要在同一前驱登记后保持 UNKNOWN。 |
| readback | 原身份登记、查原批、结算、交付核权和签发更高租约均被拒。代 8 仍有效。同序号旧摘要不能替新意向结算。原批 1 和批 2 两个摘要的最终结果分别为 COMMITTED、NOT_COMMITTED、COMMITTED。持久位置为 11，从 12 跳写被 COMPUTE_HEAD_MISMATCH 拒绝，未多登记意向。 |

两轮独占实例均通过四个阶段，退出码 0 并清除临时卷。首轮验证跨进程断言，第二轮增加每阶段新连接池核对并记录上面的结果。每轮配套的定向 Maven test 均通过 10 项，ManagedRunLifecycleTest 9 项、PartitionRestartTest 1 项，失败、错误、跳过均为 0。MySQL 探针单列，不计入这 10 项。预期拒绝和主动回滚均已触发，本轮未发现需改生产代码的缺陷。

## 复跑

在仓根 PowerShell 中，将 `$cache` 指向预热的本地 Maven 缓存，`$server` 指向独立安装的 MySQL 8.0 mysqld.exe，旁边应有 mysql.exe 和 mysqladmin.exe。脚本使用本轮临时数据目录，禁止指定现有实例。先构建当前工位控制端的测试类和类路径，再显式传入 `--partition-restart`。仅输出筛选后的状态，不公开 Maven 配置或原始数据库日志。

```powershell
$settings = (Resolve-Path platform/build-support/maven-central.settings.xml).Path
$cache = (Resolve-Path $cache).Path
$local = (New-Item -ItemType Directory -Force platform/target/recovery-cache).FullName
$build = & mvn.cmd -o -B -ntp -gs $settings -s $settings `
    "-Dmaven.repo.local=$local" "-Dmaven.repo.local.tail=$cache" `
    -f platform/pom.xml -pl control-service -am test `
    '-Dtest=ManagedRunLifecycleTest,PartitionRestartTest' `
    '-Dsurefire.failIfNoSpecifiedTests=false' 2>&1
$code = $LASTEXITCODE
$build | ForEach-Object {
    if ("$_" -match 'Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+|BUILD (SUCCESS|FAILURE)') {
        $Matches[0]
    }
}
if ($code -ne 0) { throw "Maven exit $code" }

$previous = $env:MYSQLD
try {
    $env:MYSQLD = (Resolve-Path $server).Path
    $probe = & python -B platform/control-service/src/test/scenarios/run-transfer/mysql_probe.py --partition-restart 2>&1
    $code = $LASTEXITCODE
    $probe | Where-Object { "$_" -match '^partition-(state|restart) (register|rollback|move|readback) ' }
    if ($code -ne 0) { throw "MySQL probe exit $code" }
} finally {
    $env:MYSQLD = $previous
}
```

依赖模块允许空选，控制端须核对上述两份 Surefire XML 及探针全部四阶段输出。仓内 settings 的 Git blob 为 `ea64e2ee20d0abe6b4dcacd07de5339ff2689154`。控制端 application.properties、V046、V047 沿用接续提交的版本。

## 未覆盖

控制逻辑、连接池、事务和 MySQL 为真实实现，计划材料、Worker 身份、计算提交结论、交付责任与时钟由合成样本提供。外层回滚为测试安排，不表示生产把结算、搬移与租约签发合并为一次事务。未模拟进程崩溃、数据库重启、网络掉包或并发争抢。未连接 Kafka、外部目标、功率通道、正式服务或代理。未跑全量或 C104 性能验证，C105 同候选联验和原议题签收仍待后续。
