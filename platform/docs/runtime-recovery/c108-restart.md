# C108 #180 重启后未决交付和执行权隔离

2026-12-29 北京时间，`dengmawei/multimodal-rule-engine` 独立分支 `dengmawei/m3-c108-recovery-drill`。启动时工作区干净，HEAD、origin/main 及远端 main 均为 `7d4535ee67ec6365f5b6e6f0b8ef880f1322f9ef`，远端无同名分支。代码提交 `a4481a98a0ffd731264b0e38b38e75305c8300d9`。本记录只覆盖 C105 冻结前的小样本功能验证，尚无集成提交和候选制品摘要。

## 逐笔结果

沿用 [v2 双目标样本](../../contract-json/src/test/resources/runtime/v2/) 与 RecoverySamples。原提交为 temperature/p0，计算代 8，序号 42，帧摘要 `sha256:4f7cfe56b851ae4fe91ec665a64cd3e21aa6932f6dd8489a85c5d37874805b21`。下表仅列身份前缀，测试逐次核对完整效果、尝试、摘要、正文、回执与所属提交。

| 目标与序位 | 效果 / 尝试 | 预期 | 父 JVM 目标实收与最终账本 |
| --- | --- | --- | --- |
| A 修订 7，42/0 | f0da6f43 / bfa472fc | 直达确认后不再领取 | PUT 一次，生效一笔，原尝试确认一笔 |
| B 修订 3，42/1 | 772a19df / 965cd8b5 | 回执丢失后只查原尝试 | PUT 一次，GET 三次且无正文，生效一笔，原尝试确认一笔 |

[DeliveryRestartTest](../../worker-service/src/test/java/io/gewu/platform/worker/commit/DeliveryRestartTest.java) 复用正式 TargetDelivery、HttpTarget、DeliveryJournal、RuntimeCheckpoint 与 RuntimeRecovery。既有 DeliveryJournalIT 覆盖 Kafka 确认提交前退出，TargetHttpTest 覆盖单进程目标协议。本轮新增的是跨 JVM 保留目标账本，并将撤权、落盘后丢响应和再次重开串联。

1. 交付代 1 的子 JVM 发送两笔。B 已写入父 JVM 的回环目标，目标丢弃响应。子进程确认 B 未决，落盘 42 号基点，扫描 43、44 两个零输出批后以 74 退出，连续释放仍在 41。
2. 父 JVM 从文件读回基点和交付事件，交付代 2 复核原前缀。计算恢复按更高代 9 的夹具回读至 44，核实双通道位置 progress=19、data=11、原动作与工作集。B 首次 GET 得到 404，保持 UNKNOWN，锚点不变。第二次 GET 得到真回执，确认提交前失权，拒绝写入并封住旧会话。
3. 交付代 3 重开仍只有 B 的首次尝试未决，释放在 41。第三次 GET 确认后，日志追加成功但响应丢失，该会话不能发布水位。交付代 4 重开确认两笔均已结清，释放到 44，逻辑积压为零，无额外外发或查询。持久确认事件仅来自交付代 1 和 3。

[PartitionRestartTest](../../control-service/src/test/java/io/gewu/platform/control/application/PartitionRestartTest.java) 独立运行控制端 ManagedRunLifecycle 和 PartitionAuthority。正式 START 后登记计算批 1，保留 Mapper 序列化原文并重建应用对象。未决时 MOVE 和再次登记被拒，未知或错摘要结论不能结算。固定会话收到原批 COMMITTED 证明后方可搬移。新会话继承原头、输入位置 10 和未决交付。旧会话登记、结算、查交付权及套用新许可均返回 FENCED_WRITER。新会话不能沿用或重签交付代 7，另签代 8 后可核权。Mapper 实收登记和结算各一次。

## 失败与复测

- 原回放只比较相邻帧许可，连续真帧与同代当前许可不一致时仍返回成功。新增 `aConsistentReplayStillNeedsTheCurrentPermitWithinTheSameEpoch` 首跑 8 项中 1 项失败，预期异常未抛出。核对回放头与当前同代许可后 8 项通过。
- 继续查到没有增量时基点可能掩盖相同问题。`checkpointCannotHideAConflictingPermitWhenThereIsNoReplayTail` 首跑 9 项中 1 项失败，预期异常未抛出。改在捕获基点时按原帧核对同代许可。更高代仍可继承旧提交。既有基点格式没有许可字段，仅有历史基点且无回放帧时仍依赖宿主的独立可信清单。
- 控制端首次离线解析 CSV、POI 时缓存来源不匹配，未进入测试。诊断中校验并复制过本地缓存副本，测试编译遇到夹具继承的 verify 方法同名冲突，改为显式 Mockito.verify。最终使用空本地目录加预热缓存尾库复跑，不需要这些副本。

最终定向 Maven test 退出码 0，逐份核对 Surefire XML 共 38 项，失败、错误、跳过均为 0。ManagedRunLifecycleTest 9，PartitionRestartTest 1，DeliveryJournalTest 9，DeliveryRestartTest 1，RuntimeRecoveryTest 9，TargetDeliveryTest 9。代码提交时 Git 另报共享 packed-refs.lock 已存在，本地提交已回读，未操作共享锁。

## 复跑

Windows，Temurin 17.0.19，Maven 3.9.10。仓根 PowerShell 执行，先将 `$cache` 指向已预热的本地依赖缓存。仓内 settings 的 Git blob 为 `ea64e2ee20d0abe6b4dcacd07de5339ff2689154`。两服务 application.properties 沿用基线，无新增配置、授权、DDL 或派发协议。

```powershell
$settings = (Resolve-Path platform/build-support/maven-central.settings.xml).Path
$cache = (Resolve-Path $cache).Path
$local = (New-Item -ItemType Directory -Force platform/target/recovery-cache).FullName
$tests = 'PartitionRestartTest,ManagedRunLifecycleTest,DeliveryRestartTest,RuntimeRecoveryTest,DeliveryJournalTest,TargetDeliveryTest'
$lines = & mvn.cmd -o -B -ntp -gs $settings -s $settings `
    "-Dmaven.repo.local=$local" "-Dmaven.repo.local.tail=$cache" `
    -f platform/pom.xml -pl 'worker-service,control-service' -am test `
    "-Dtest=$tests" '-Dsurefire.failIfNoSpecifiedTests=false' 2>&1
$code = $LASTEXITCODE
$lines | ForEach-Object {
    if ("$_" -match 'Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+|BUILD (SUCCESS|FAILURE)') {
        $Matches[0]
    }
}
if ($code -ne 0) { throw "Maven exit $code" }
```

依赖模块允许没有选中用例，两个业务模块必须核齐上述六份 `target/surefire-reports/TEST-*.xml`。进程用例的检查点和事件写入 JUnit 临时目录，回环端口和临时授权每轮新建。保留上述脱敏结果和固定向量，不提交原始配置或临时目录。

## 未覆盖边界

- 子 JVM 真实退出并由父 JVM 读取其文件，父进程中的两个 HTTP 目标为独立测试账本。计算帧与授权由固定夹具提供，文件事件模拟串行已提交前缀。交付代 2～4 是同一 JVM 内重开。控制端仅重建应用对象，Mapper 和事务管理器为替身。两个用例不共用授权现场。
- 未启动正式 Worker 或控制服务，未验证 MySQL 锁与持久化、Kafka 事务隔离、Redis、跨服务换权、控制进程重启、真实外部目标、掉电、备份暂停、慢端、换版或历史重放联调。没有引用未合入的 C104 实现。未跑全量、代理、性能计时、负载或优化。
- C105 #177 同候选、环境和制品摘要仍待核实。原议题的健康目标速率、延迟、迁移与恢复追平时间以及真实故障时间线均待后续独立联验。本记录不冻结候选，不签收 #180。
