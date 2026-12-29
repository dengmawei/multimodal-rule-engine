# 告警原批与交付日志的跨模块隔离核对

基线 `39eef8fd9f753eaeed0b1df80ac3f6fbe01e2cf6`。本轮验证提交 `84851e1ef5cd3a23b1f1122b65ab1475e9f81fb7` 只改测试。未改 V048、生产逻辑、SDK、正式准入或发送门禁。沿用[控制账本](alarm-control-evidence.md)的证据格式，两个模块分别编译，不增加服务依赖。

## 三种结果

1. **正式门禁拒绝**。带目标修订使用自己的隔离命令、会话和测试回执。第一帧前核对回执与原命令、OPERATORS_PREPARED、冻结计划、五包摘要及目录代次和校验尝试、来源、逐设备标记、固定写者和主题身份。Start.requirePlan 经 Command.plan、nodesForPreparation 到 AlarmPlan.requireRuntime，精确拒绝 ALARM_DELIVERY_RUNTIME_UNAVAILABLE。五个计算日志无新增记录，告警交付日志为空，回环端 PUT、GET、已生效数均为零。此项只覆盖该校验路径，未向正式服务提交命令。
2. **固定代隔离正例**。[Worker 探针](../../worker-service/src/test/java/io/gewu/platform/worker/host/AlarmJournalProbe.java)复用 [AlarmGraphKafkaIT](../../worker-service/src/test/java/io/gewu/platform/worker/commit/AlarmGraphKafkaIT.java) 的 15 报及 22 个测试进度标记。受控回执不代表实际包预留，标记不代表现场证明。隔离五包宿主沿用原审计模板的包加载和 mapping 来源校验，独立目标图用新修订指纹和固定测试租约。真实 Kafka 来源、同一日志主题分区 4 和 5 全程不换代。110 秒触发、200 秒恢复，计数各 1。持久回环首个 PUT 生效后丢应答，原尝试两次 GET 分别阻断和查实，恢复随后一次 PUT。两次尝试各有唯一效果，事件正文逐一与已提交原帧、交接摘要和落盘摘要核对。该结果只证明同代记录格式与控制明细兼容。
3. **原双模式拒绝对照**。[原回归](../../worker-service/src/test/java/io/gewu/platform/worker/host/AlarmOutboxIT.java)保留本地、外部两套 48 加 2 原报和测试时钟，60 秒触发、105 秒恢复。每套 4 个已提交原批、17 条交付记录。原图没有带目标的受控 Start，计算和交付分别使用不同主题的分区 0，无法对应固定分区 4 和 5。交付 GRANT 在序号 1、2、6、7、17，代次依次为 1 至 5。触发持有与确认跨代。最后一笔确认之后另有 GRANT，不能把该确认当作最新头。原件独立重放后在解码为控制 Proof 之前以 START_MISSING 拒绝。没有为旧记录改分区、补签、补代或伪造成功证明。以上两个原因和缺原签发分别由物理绑定及日志断言记录，不声称已通过正式逐笔核验。

## 逐项核对

[导出](../../worker-service/src/test/java/io/gewu/platform/worker/host/AlarmJournalExport.java)在停止写入后用原 Kafka 绑定的 readCommitted 分别只读计算、交付日志，不授代。核对已登记的原帧引用、提交结论、归档规范字节、交付队列、持有原件和两次确认，以同一次运行的随机编号创建临时样本，拒绝覆盖。提交前排除的原笔不作为已提交计算记录导出。

[控制探针](../../control-service/src/test/java/io/gewu/platform/control/application/AlarmJournalReplayProbe.java)从原起点和物理计算绑定复核图指纹，独立重读 GRANT、两阶段 SCAN、RESERVE、CONFIRM，逐项重算摘要。按计算批恢复责任队列、信封与业务事件号、目标和正文，核对效果号、原尝试号、动作代次、前一交付动作锚点、当前锚点和末尾头。释放位置取当时首个未结原批的前驱，队列为空才取扫描头。下表的数值均为逻辑序号。

| 样本 | 原动作 | 代次 | 原批 | 前动作 | 当前日志序号 | 扫描头 | 释放至 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 固定代 | 触发 RESERVE | 1 | 6 | 无 | 14 | 6 | 5 |
| 固定代 | 触发 CONFIRM | 1 | 6 | 14 | 25 | 11 | 9 |
| 固定代 | 恢复 RESERVE | 1 | 10 | 25 | 26 | 11 | 9 |
| 固定代 | 恢复 CONFIRM | 1 | 10 | 26 | 27 | 11 | 11 |
| 两个原模式各自 | 触发 RESERVE | 2 | 1 | 无 | 5 | 1 | 0 |
| 两个原模式各自 | 触发 CONFIRM | 4 | 1 | 5 | 14 | 4 | 1 |
| 两个原模式各自 | 恢复 RESERVE | 4 | 2 | 14 | 15 | 4 | 1 |
| 两个原模式各自 | 恢复 CONFIRM | 4 | 2 | 15 | 16 | 4 | 4 |

固定代样本的四条动作直接解码为控制 Proof，沿用正式 AlarmDeliveryEntries 和 AlarmDeliveryEvidence.Cursor 校验并追加，重复读取无新增。最终两笔确认、零未决。单表读写用内存替身，未经过真实控制签发事务或生产 Source。反例分别对副本截去末尾确认、移除中间记录、缺末帧、调换两笔持有、替换确认锚点，均按预期拒绝。额外按 UTF-8 原记录重新计算三个前缀的末尾摘要，检查每个动作和前锚连接。

| 样本 | 临时样本 SHA-256 | 末尾日志摘要 SHA-256 |
| --- | --- | --- |
| local | `42c34ee6a8207de6c74e1e3939306c0bc90324206e077274bfcd2173fffa7213` | `c0afaf844b60a20be65f1e169a737b0f10cc4815910271646e5e2ffbd9e19469` |
| external | `b6b1e6f4180c256a8088568c3978064aa38566133c8001c5d82660dd9dc3cf42` | `657eae7098bc0ea7a111efd773503c8c84cb3160109911758cb30dee5fcb7663` |
| fixed | `ae1526837bdcc6abac548127120e099f9fe0f0ec2c53ee12ad0253e2b560f822` | `556119a7236c03749f0223666f64ddcf86f354b2a861db6cdf7dfbb971875119` |

## 首轮结果和复跑

三次串行 Maven 均退出 0。6 份本次新 XML 共 21 个不同用例，失败、错误、跳过均为 0，未重跑。Worker 新增 AlarmJournalProbe 2 项，控制新增 AlarmJournalReplayProbe 3 项，控制既有 AlarmDeliveryEvidenceTest 13 项，原 AlarmOutboxIT、AlarmReceiptLossIT、AlarmGraphKafkaIT 各 1 项。全限定类名加井号和方法名按字典序排列，每行含末尾 LF，UTF-8 SHA-256 为 `f88087742687d4819b25dcc33aa00d20dcc2feec3606085ea87cbcb2f5eb19ee`。

在 platform 目录使用 Java 17、预热缓存及[仓内离线前置](alarm-receipt-verification.md)，本轮复用本工位已归档的条件、告警、映射和计数包及 Kafka 4.1.2 隔离依赖。每轮换一个随机编号，三个样本只放 Worker 的 target 目录。每一步先核退出码和新报告，输出脱敏后才可查看。

```powershell
$settings = (Resolve-Path -LiteralPath build-support/maven-central.settings.xml -ErrorAction Stop).Path
$repo = (Resolve-Path -LiteralPath $env:REPO -ErrorAction Stop).Path
$env:GEWU_JOURNAL_KAFKA_LIBS = (Resolve-Path -LiteralPath worker-service/target/power-kafka-libs -ErrorAction Stop).Path
if (!(Test-Path -LiteralPath (Join-Path $env:GEWU_JOURNAL_KAFKA_LIBS 'kafka_2.13-4.1.2.jar'))) { throw 'missing fixture' }
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$sample = [guid]::NewGuid().ToString()
$common = @('-B','-ntp','-o','-gs',$settings,'-s',$settings,"-Dmaven.repo.local=$repo",
    '-Dsurefire.failIfNoSpecifiedTests=false','-am','test',"-Dalarm.sample=$sample")
$worker = & mvn @common -pl worker-service '-Dtest=AlarmJournalProbe' 2>&1
if ($LASTEXITCODE -ne 0) { throw 'worker probe failed' }
$control = & mvn @common -pl control-service '-Daether.priority.SimpleLocalRepositoryManagerFactory=100' '-Dtest=AlarmJournalReplayProbe,AlarmDeliveryEvidenceTest' 2>&1
if ($LASTEXITCODE -ne 0) { throw 'control probe failed' }
$original = & mvn @common -pl worker-service '-Dtest=AlarmOutboxIT,AlarmReceiptLossIT,AlarmGraphKafkaIT' 2>&1
if ($LASTEXITCODE -ne 0) { throw 'original fixtures failed' }
```

## 未覆盖边界

样本和末尾头由同一隔离工位收集。控制端能发现给定原件之间的不一致，无法据此证明导出前没有截尾、整体同步回退或替换。独立权威的最新见证、跨进程接管、生产端持续读证、现场进度及目录授权仍待解决。受控回执不表示正式包预留，控制探针没有替换默认拒绝的证据源。未执行 MySQL、正式服务、现场外发、C104 或五图联验。结束后 JVM 数量为零，末轮抽查的 3 个监听均已释放。Git 报告已有共享 packed-refs.lock，未处置该锁，独立核对提交父链。
