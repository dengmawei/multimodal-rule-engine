# C108 原报备份暂停与重开 · 离线功能核对

2026-12-29，北京时间。分支 `dengmawei/m3-c108-recovery-drill`，基线 `14b7df0442eb9721f414d95d873d5a5d2679cbae`，代码 `e2bcb967a7caeb18135554e3fc6e92d9add222dd`。仅涉及 Worker 的原报备份与对应测试。

## 缺口和修复

[既有单测](../../java/io/gewu/platform/worker/ingress/backup/KafkaRawBackupTest.java)覆盖按位置补缺、空分区和预取游标。[BranchIngressIT](../../java/io/gewu/platform/worker/ingress/backup/BranchIngressIT.java)在计算停止后启动备份，归档端用 Map 保存最终值，无法判断同一位置是否重复追加。[历史实测](../../../../../docs/raw-backup/verification.md)覆盖归档断连与写入后丢应答，计算对照组预置位置。本轮补充回读残行、组提交未知的两种结果和暂停期间独立推进入口。

[Mapper](../../../main/resources/mapper/RawKafkaMessageMapper.xml)使用 TabSeparated。回环替身以 HTTP 200 返回一条未结束的记录，将原值 `YWFhYg==` 截成合法前缀 `YWFh`。原实现通过 String.lines() 直接比较，误将前缀确认为完整匹配。首轮 KafkaRawBackupTest 共 7 项，新增反例未抛预期异常，1 项失败。修复后非空结果缺末行换行符时先报 `INVALID_ARCHIVE_RESPONSE`，无论前缀匹配还是不同，均不能确认或宣告原文冲突。空结果仍可补缺，完整异文仍停下。此检查不能识别恰好按整行截断的响应。

[KafkaRawBackup](../../../main/java/io/gewu/platform/worker/ingress/backup/KafkaRawBackup.java)提取单会话 consume，保留物理实例校验、订阅分配、归档回读、组提交和确认顺序。外层 run 仍负责关闭客户端、冲突停机及失败重试。未变更授权、配置、组名、DDL、SQL、存储格式或保留规则。

## 逐步结果

[RawBackupRecoveryTest](../../java/io/gewu/platform/worker/ingress/backup/RawBackupRecoveryTest.java)使用同一合成来源的分区 0。位置 0、1 原文相同，位置 2 属于过滤设备，位置 3 是不符合解析要求的原报。每次重开新建消费者、归档客户端和独占回环 HTTP 端点，替身按请求位置读取临时文件，只追加、不去重。逐行核对空间、物理实例、分区、位置、完整 Base64 和行数。

| 已执行步骤 | 本地消费下一位置 | 模拟备份组下一位置 | 归档文件位置 | 计算入口下一位置 |
| --- | --- | --- | --- | --- |
| 原报 0 正常确认 | 1 | 1 | 0 | 0 |
| 写入 1，回读丢失末行结束符 | 2 | 1 | 0、1 | 0 |
| 备份暂停，计算接管 0 至 2 并换代重开 | 已关闭 | 1 | 0、1 | 3 |
| 从 1 重读，补写 2、3，模拟组提交超时且未生效 | 4 | 1 | 0 至 3 各一次 | 3 |
| 再从 1 重读，全部回读一致后提交 | 4 | 4 | 0 至 3 各一次 | 3 |

另一独立样本中，位置 0 的组提交已生效但应答丢失。调用方收到超时，本会话 committedAt 为空，模拟组下一位置为 1。新会话从 1 读取同文新位置并确认到 2，文件恰有两行。以上均为串行样本，未改变[至少一次写入契约](../../../../../docs/raw-backup/README.md)。

## 复跑和限制

JDK 17.0.19，Maven 3.9.10。仓根 PowerShell，`$cache` 指向预热依赖缓存。仅在本轮进程设置临时目录。仓内 settings 的 Git blob 为 `ea64e2ee20d0abe6b4dcacd07de5339ff2689154`。

```powershell
$settings = (Resolve-Path platform/build-support/maven-central.settings.xml).Path
$cache = (Resolve-Path $cache).Path
$local = (New-Item -ItemType Directory -Force platform/target/recovery-cache).FullName
$env:TEMP = (New-Item -ItemType Directory -Path "platform/worker-service/target/backup-temp-$([guid]::NewGuid())").FullName
$env:TMP = $env:TEMP
$lines = & mvn.cmd -o -B -ntp -gs $settings -s $settings `
    "-Dmaven.repo.local=$local" "-Dmaven.repo.local.tail=$cache" `
    -f platform/pom.xml -pl worker-service -am test `
    '-Dtest=KafkaRawBackupTest,RawBackupRecoveryTest' '-Dsurefire.failIfNoSpecifiedTests=false' 2>&1
$code = $LASTEXITCODE
$lines | ForEach-Object {
    if ("$_" -match 'Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+|BUILD (SUCCESS|FAILURE)') { $Matches[0] }
}
if ($code -ne 0) { throw "Maven exit $code" }
```

最终 Maven 退出码 0。核对 Worker 本轮 Surefire XML，KafkaRawBackupTest 7 项、RawBackupRecoveryTest 2 项，共 9 项，失败、错误、跳过均为 0。前轮结果未累加。

使用 Kafka MockConsumer 和模拟 Admin，组提交由夹具在会话间传递。执行生产 consume 和 ClickHouseArchive HTTP 读写逻辑，未执行数据库 SQL。计算进度仅核对 IngressRun、SharedSample 和内存日志的入口接管，未运行下游算子。未演练外层线程自动重试、Worker 进程重启、真实 Kafka 再均衡、ClickHouse 持久性、跨机掉电或并发写入。后续实机需独立读取同组提交、归档逐位置字节及重复行、同来源计算日志，核实暂停和重开前后的三方进度。

未启动 Kafka、ClickHouse、Redis、MySQL、正式服务栈、代理或 C104 联调。未跑全量、负载、计时或优化。本次不冻结候选，不签收 #180。
