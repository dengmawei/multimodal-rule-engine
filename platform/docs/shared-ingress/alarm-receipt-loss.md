# 双泵告警丢回执的隔离回归边界

基线 `965348a4`。本提交只有 Worker 测试源码与静态核对，尚未编译和运行。以下数字是断言与复跑方法，不是实收记录。依据 M3《条件判断与持续告警》第 158–161 行、《五大业务场景联验与性能验收》第 67 行和[两分钟原件](../../build-support/local-integration/pump-samples/v2/two-minutes.json)。第 55 秒中断另见[缓冲重开](pump-time-reopen-verification.md)，没有把两种故障合并或声称现场恢复。

## 两套责任彼此隔离

1. [AlarmReceiptLossIT](../../worker-service/src/test/java/io/gewu/platform/worker/host/AlarmReceiptLossIT.java) 逐模式使用原样本、单角色温度快照和原五包。测试时钟按 24、42、48、50 报各给两台设备独立的进度，保留同刻先动作后输入、48 加 2 与 135 秒失效。每段不超过 32 报。没有签发 Mark、START 或用采样时间替代现场证明。输入从清单进入时间线，没有从 Kafka 消费设备报文。
2. 测试循环复用 AlarmSource、EventPackages、EventPartition、AlarmBatch、AlarmChannel.mapping、ManagedTimeHost.confirmed。每阶段由 [AlarmTestLog](../../worker-service/src/test/java/io/gewu/platform/worker/host/AlarmTestLog.java) 限定到新建回环主题，控制意向只在内存，RuntimeJournal 真正追加后才可查证。查证对象为上游原帧与归档字节。五阶段均断言零外发责任，count.out 保持 DISCARD_AUDITED。逐段从已提交状态镜像核事件身份、触发或恢复、时间、输入贡献、零冲突与零重复。样本不足一小时，不能把两个贡献说成已封口的小时报表。
3. [AlarmReceiptProbe](../../worker-service/src/test/java/io/gewu/platform/worker/host/AlarmReceiptProbe.java) 是显式启动的测试消费者。在另一运行范围和独占日志复制已查实的 sustained-alarm.out 原件。先以原信封键核实到 mapping 的交接，再以载荷 eventId 区分事件、episodeId 配对。它只持有本测试临时回环，未使用目录或申请原图租约。测试责任和原图计算分开提交，不能证明正式同批责任或正式授权。历史 AlarmCapture 使用 temperature-alarm，不能代替 alarm-event。
4. 复用 DeliveryJournal、TargetDelivery、HttpTarget.LOOKUP 和独立 ReceiptTargetProcess。第 60 秒触发以第 55 秒为证据，目标先落盘后丢回执。第 105 秒恢复以第 100 秒为证据，计数已推进，交付仍排在同一目标、机组键的未决触发之后。允许两条在途，直接尝试领恢复也必须为空。重开交付日志后检查撤权、错版、旧代次拒绝。先查原尝试遇到 503，再解除阻挡查实，才允许恢复 PUT。重复预检、扫描和结算不增责，同事件换正文在预检被拒绝。
5. 分别核对两次 PUT 的效果和尝试号、两次 GET 的效果号、队列原尝试、两条有序 applied 和两份 .effect 原文字节。GET 时保持原尝试由交付日志及客户端断言，接收器 GET 文件只记录效果号。接收端只证明落盘和先后，未提供请求抵达的精确墙钟时间。查证前后五阶段计算头与内部贡献不变。

## 待另行放行的复跑

Java 17，在 platform 目录核实预热缓存、仓内无凭据配置与独占回环 Kafka 4.1.2 测试依赖。先串行归档，再只跑本 IT。禁止回显机器配置或未脱敏解析错误。

```powershell
$settings = (Resolve-Path -LiteralPath build-support/maven-central.settings.xml -ErrorAction Stop).Path
$repo = (Resolve-Path -LiteralPath $env:REPO -ErrorAction Stop).Path
if (!(Test-Path -LiteralPath (Join-Path $env:GEWU_JOURNAL_KAFKA_LIBS 'kafka_2.13-4.1.2.jar'))) { throw 'missing fixture' }
$common = @('-B','-ntp','-o','-gs',$settings,'-s',$settings,"-Dmaven.repo.local=$repo",
    '-Dsurefire.failIfNoSpecifiedTests=false','-am','test')
mvn @common -pl 'operator-examples/field-calculation,operator-examples/condition-routing,operator-examples/sustained-alarm,operator-examples/event-count' '-Dtest=io.gewu.examples.fields.ArchiveTest,io.gewu.examples.conditions.ArchiveTest,io.gewu.examples.alarm.AlarmArchiveTest,io.gewu.examples.eventcount.ArchiveTest'
if ($LASTEXITCODE -ne 0) { throw 'archive failed' }
mvn @common -pl worker-service '-Dtest=AlarmReceiptLossIT'
if ($LASTEXITCODE -ne 0) { throw 'worker test failed' }
```

未覆盖 AlarmPump 正式派发、连续段许可、独立可信设备签发、目录撤权、正式同批出箱、外部目标、多个健康目标、进程崩溃、缺测及整体验收。未执行性能、负载、服务栈、浏览器或代理测试。
