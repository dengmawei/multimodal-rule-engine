# C108 #180 控制事务提交前后中断

2026-12-29 北京时间。分支 `dengmawei/m3-c108-recovery-drill`，接续时工作区干净，HEAD 和远端分支均为 `0c5af284e49be2d5dc962ab81ea77e532ae5e47c`。故障模式代码 `099cb01e363f08bcbe91c065859f396fa4802fdb`。只增补控制端测试及证据，无业务协议、生产表、配置或授权变动。

## 故障模式与核对结果

在[上轮四阶段夹具](c108-control-mysql.md)上增加 [--partition-interrupt 模式](../../control-service/src/test/scenarios/run-transfer/mysql_probe.py)。[控制探针](../../control-service/src/test/java/io/gewu/platform/control/application/PartitionRestartMysqlProbe.java)的外层 Spring 事务将原批结算、MOVE 和新交付租约组合到同一个故障点。每次中断前均在事务内回查实际写入。仅脚本启动的子 JVM 执行 Runtime.halt，两个阶段均须同时满足唯一的写入核实标记和约定退出码。子 JVM 的启动失败、超时或其他异常不作为通过。

| 阶段 | 预期与实测退出码 | 实际持久状态和反例 |
| --- | --- | --- |
| register | 0 / 0 | START 修订 1、计算代 1、交付代 7。计算批 1 只登记意向，输入从 0 到 10，结果 UNKNOWN，尚未推进。 |
| before-commit | 71 / 71 | 已在事务内读到 COMMITTED、MOVE 决定和代 8 租约，在 beforeCommit 中断。无主动回滚、无正常关闭连接池。 |
| verify-rollback | 0 / 0 | 新 JVM 读到原批仍为 UNKNOWN，控制状态等于原 START，只有 start 决定、一笔原意向和代 7 租约。连接中断后 InnoDB 撤销未提交事务。另以 blocked 请求尝试搬移，得到 QUERY_ORIGINAL_COMMIT。拒绝决定持久化，原 move 仍无记录。 |
| after-commit | 72 / 72 | 先核实无原 move 决定，再以同一命令号完成事务。JDBC 提交成功后在 afterCommit 中断，外层调用没有返回结果。随后 mysqladmin 正常停库，等待 mysqld 以 0 退出。 |
| verify-commit | 0 / 0 | 原临时卷启动新的 mysqld，未执行初始化文件或迁移，实例标识文件相同。新 JVM 只按原号查询，原 MOVE 成功且恰一份，控制修订 2、计算代 2、原头批 1、输入位置 10、未决交付仍持有。旧会话写入门禁拒绝，旧租约不可用，代 8 有效。 |

三个测试专用单表 Mapper 核对独占库中的完整请求号、帧摘要和租约代次清单。最终决定为 blocked、move、start 各一份，原帧摘要一份，历史代 7 和当前代 8 各一份。原批查询与最新意向均匹配原前驱、完整引用和输入位置，计算未决标记已清除。最终 JVM 从构建控制对象前就拦截 MyBatis 写入入口，若发生任何增删改即失败。旧方写入检查只触发正式授权门禁，不执行写入回调。

### 脱敏实录

```text
partition-state register revision=1 owner=1 lease=7 seq=1 in=0->10 outcome=UNKNOWN pending=true
partition-restart register OK exit=0
partition-restart before-commit OK exit=71
partition-state verify-rollback revision=1 owner=1 lease=7 seq=1 in=0->10 outcome=UNKNOWN pending=true
partition-restart verify-rollback OK exit=0
partition-restart after-commit OK exit=72
partition-database clean-shutdown same-volume reopen OK
partition-verified revision=2 owner=2 seq=1 in=10 outcome=COMMITTED move=1 lease=8 writes=0
partition-restart verify-commit OK exit=0
probe exit=0
```

脚本结束时第二个 mysqld 也正常关闭，控制服务 target 下本次临时卷已清除。定向 Maven test 仅运行 PartitionRestartTest，1 项通过，失败、错误、跳过均为 0。该项使用 Mapper 替身，以上 5 个 JVM 阶段另用真实 MySQL 8.0.46 / InnoDB 验证。本轮未发现需改生产代码的缺陷。

## 复跑

Windows、Temurin 17.0.19、Maven 3.9.10、Python 3.11.9。仓根 PowerShell 中先将 `$cache` 指向已预热的 Maven 本地仓库，`$server` 指向独立 MySQL 8.0 安装的 mysqld.exe，旁边需有 mysql.exe 和 mysqladmin.exe。只需当前控制端的定向测试类路径。独占临时库使用随机回环端口及本轮临时账号，首次加载基线 V046、V047。

```powershell
$settings = (Resolve-Path platform/build-support/maven-central.settings.xml).Path
$cache = (Resolve-Path $cache).Path
$local = (New-Item -ItemType Directory -Force platform/target/recovery-cache).FullName
$build = & mvn.cmd -o -B -ntp -gs $settings -s $settings `
    "-Dmaven.repo.local=$local" "-Dmaven.repo.local.tail=$cache" `
    -f platform/pom.xml -pl control-service -am test '-Dtest=PartitionRestartTest' `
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
    $probe = & python -B platform/control-service/src/test/scenarios/run-transfer/mysql_probe.py --partition-interrupt 2>&1
    $code = $LASTEXITCODE
    $probe | Where-Object { "$_" -match '^partition-(state|restart|database|verified) ' }
    if ($code -ne 0) { throw "MySQL probe exit $code" }
} finally {
    $env:MYSQLD = $previous
}
```

## 边界

中断发生在控制测试子进程，数据库经历正常停库和同卷重开。没有数据库强杀、宕机、断电或正式服务网络故障。计算结论、Worker 身份、时间和交付责任仍为合成材料。外层组合事务仅供探针定位，未改变生产事务边界。未接 Kafka、功率通道或外部目标，未执行其他重任务、C104、全量或性能验证，未做候选冻结、主线集成或议题签收。
