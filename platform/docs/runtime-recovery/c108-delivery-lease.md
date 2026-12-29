# C108 交付换代后的独立恢复与投影重建

2026-12-29 北京时间。分支 `dengmawei/m3-c108-recovery-drill`，基线 `274404c64c67faad56fb5a8efa6a6be53e139619`，代码 `6ff262aa252b2b773fe16c5741ce951f7600da69`。本次只修改 Worker 独立恢复逻辑和测试，未改装配、配置、协议、日志格式或清单。

## 正式路径核读

- [固定会话](../../worker-service/src/test/scenarios/runtime-sampling/session.md)的 SamplingPump、EventPump、AlarmPump 和 MeterPump 均通过 [RuntimeAccess.open](../../worker-service/src/main/java/io/gewu/platform/worker/commit/RuntimeAccess.java) 查控制端签发的许可、前沿和原意向。[RuntimeJournal](../../worker-service/src/main/java/io/gewu/platform/worker/commit/RuntimeJournal.java) 隔离旧写者，按 Kafka 已提交前缀核对帧、输入位置及 RuntimeArchive 持有的状态和载荷。交付另有日志、绑定和租约。
- [SamplingPump.endpoint](../../worker-service/src/main/java/io/gewu/platform/worker/host/SamplingPump.java) 为业务点和订阅分别打开 Kafka 分区日志。PointStream 按已确认批重建点索引，PointSubscription 将事件、阶段交接责任和游标同批提交。Redis 不决定点值、订阅起点或计算提交。上述路径未直接装配 RedisRuntimeProjection 或 RedisPointStore。
- 历史 PartitionProjectionIT 覆盖旧分区副本丢键、断连。[RuntimeRecoveryIT](README.md) 已覆盖 v2 正文删除后保留写权标记的场景。[服务联验](../managed-services/README.md) 中的 Redis 隔离检查也不能证明接管。本次只验证计算许可保持不变、交付独立换代、正文与标记同时丢失的缺口。

## 反例与修复

在工位 target 独立目录用 JDK 17 编译基线 RuntimeRecovery 和本次测试，直接调用 [RuntimeRecoveryTest](../../worker-service/src/test/java/io/gewu/platform/worker/commit/RuntimeRecoveryTest.java) 的两个新增方法。以下两例均要求拒绝，原实现只比较计算权和本地交付锚点，失权后旧实例仍持有原锚点。

| 交付撤权位置 | 基线 | 先核交付再回查计算权的初版 | 最终 |
| --- | --- | --- | --- |
| 读完增量后，形成切点前 | 未抛异常 | 拒绝 | 拒绝，再次恢复未发起原批查证或回放 |
| 已形成切点，宿主回查计算权期间 | 未抛异常 | 未抛异常 | 拒绝，锚点不变 |

[RuntimeRecovery](../../worker-service/src/main/java/io/gewu/platform/worker/commit/RuntimeRecovery.java) 在原批查证前调用现有 DeliveryJournal.requireWriter。形成切点和 Redis 发布的各次 recheck 先核计算权，再查当前交付权并比对锚点。租约由宿主核验，夹具用 DELIVERY_LEASE_DENIED 表示拒绝。核权与 Redis 写入之间没有跨系统原子性，宿主仍须隔离过期会话，发布失败不能推断 Redis 一定没有写入。

## 独占回环结果

[RuntimeProjectionLeaseIT](../../worker-service/src/test/java/io/gewu/platform/worker/commit/RuntimeProjectionLeaseIT.java) 用现有 ProjectionRedis 启动随机回环端口、独立目录、随机临时口令的 Redis 5.0.14.1，禁用快照与 AOF。使用 v2 固定向量和合成增量，真实文件保存 42 号基点和两份工作集。Proof 由测试宿主独立持有。计算帧、交付日志前缀、原批结论和授权均由夹具提供。

1. 计算代 9 继承原代 8 的 44 号头。交付代 1 的投影先写入并按证明回读。交付代 2 重开核对原前缀，扫描 43 和 44。删除正文与标记返回 2，旧代发布被拒，两个键仍缺失。
2. 缺少 44 号工作集时读到 NoSuchFileException。把 43 号合法工作集代入 44 号时得到 RECOVERY_STATE_MISMATCH。两次失败后交付锚点不变，两个键仍缺失。
3. 恢复原件后当前代重建，按独立证明回读至 44。双输入下一位置 data=11、progress=19，纯定时批不推进输入。工作集字节和两项动作相等，事件时间截止 20000 代 1、运行时钟截止 30000 代 2。A 已确认，B 仅有原未决尝试，重复领取返回 QUERY_ORIGINAL_ATTEMPT，扫描到 44、连续释放到 41。原 42 号基点仍可回读。

## 复跑与边界

Windows，JDK 17.0.19，Maven 3.9.10。仓根 PowerShell，`$cache` 指向预热依赖缓存，`$redis` 指向独占测试程序。仓内 settings 的 Git blob 为 `ea64e2ee20d0abe6b4dcacd07de5339ff2689154`。在本轮独立进程中执行，输出仅保留计数和结果。

```powershell
$settings = (Resolve-Path platform/build-support/maven-central.settings.xml).Path
$cache = (Resolve-Path $cache).Path
$local = (New-Item -ItemType Directory -Force platform/target/recovery-cache).FullName
$env:GEWU_TEST_REDIS_SERVER = (Resolve-Path $redis).Path
if ((Get-FileHash $env:GEWU_TEST_REDIS_SERVER).Hash -ne '79cd623a9999d75e944e8d2509547ddeee67a2c6c7b88d11d1137eb57fec10a0') { throw 'Redis fixture mismatch' }
$env:TEMP = (New-Item -ItemType Directory -Path "platform/worker-service/target/recovery-temp-$([guid]::NewGuid())").FullName
$env:TMP = $env:TEMP
$tests = 'RuntimeRecoveryTest,RuntimeProjectionLeaseIT,DeliveryJournalTest,DeliveryRestartTest'
$lines = & mvn.cmd -o -B -ntp -gs $settings -s $settings `
    "-Dmaven.repo.local=$local" "-Dmaven.repo.local.tail=$cache" `
    -f platform/pom.xml -pl worker-service -am test `
    "-Dtest=$tests" '-Dsurefire.failIfNoSpecifiedTests=false' 2>&1
$code = $LASTEXITCODE
$lines | ForEach-Object {
    if ("$_" -match 'Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+|BUILD (SUCCESS|FAILURE)') { $Matches[0] }
}
if ($code -ne 0) { throw "Maven exit $code" }
```

Maven 退出码 0。逐份核对本次新生成的 Worker Surefire XML，按上述顺序 11、1、9、1，共 22 项，失败、错误、跳过均为 0。前次工位报告未累加。测试结束后未见遗留 Redis 进程或临时口令文件。

未运行 Kafka、MySQL、正式服务栈、跨服务接管、C104 联调、全量、代理、负载或性能验证。未验证正式清单发布、持久日志隔离、生产测点或恢复后调度。本次不冻结候选，不签收 #180。
