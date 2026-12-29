# 双泵告警交付隔离验证与计划边界

2026-12-29，在 `6f8d44b7a887128e3e12ae73328f651554d3252c` 上串行定向执行。包括[隔离源码及初始范围](alarm-receipt-loss.md) `68b1768f`、计划契约 `cc29f82c` 和回环取证扩展 `6f8d44b7`。四次离线 Maven 调用首次成功，36 项通过，失败、错误、跳过均为 0。故障注入中的丢回执和 503 均由用例断言捕获。未收到失败测试报告。提交时 Git 提示共享 packed-refs.lock 已存在，未清理，逐次核对父提交及远端分支。

| 验证 | 通过 | 结论 |
| --- | ---: | --- |
| AlarmDeliveryPlanTest、GroupTemperatureSnapshotTest、OperatorPlanAdmissionTest | 5 + 2 + 10 | 冻结、读回、篡改及旧执行端拒绝 |
| window、conditions、alarm、eventcount、power、fields 定向归档 | 2 + 1 + 2 + 2 + 3 + 1 | 真实 ZIP 规划与归档依赖 |
| AlarmReceiptLossIT | 1 | 同一用例串行跑 local、external 两种原映射，每种独立日志和目标 |
| AlarmGraphKafkaIT、PowerHttpIT | 1 + 1 | 既有审计链、功率回环及默认关闭额外取证 |
| PumpTimeReopenTest、SharedPumpTimeTest | 3 + 2 | 原时间线与缓冲重开回归 |

## 业务结果、接收与核销

- 每种模式使用[原清单](../../build-support/local-integration/pump-samples/v2/two-minutes.json)的 50 报和 7 条控制行。前沿为 24、42、48、50 报。第 60 秒触发依据第 55 秒，105 秒恢复依据第 100 秒，均先于同刻下一报，135 秒无剩余告警定时器。两次转换同一 episodeId、不同业务 eventId。逐段按原批和原归档核对，原图五分区均无外发责任，mapping 来自完整 alarm-event，计数端仍为审计。
- 触发未知时，恢复计算继续。已提交计数状态中有两条独立原事件贡献，触发与恢复各一，零重复、零冲突。两分钟不足原小时窗，未生成最终小时统计。交付查证前后五个计算头和已提交计数不变。
- 单独的测试消费者用另一运行范围把已确认的原事件交给本地持久目标。触发字节落盘后丢回执，恢复责任已登记，但在途仍只有触发。重开交付日志后先阻断查询，原尝试仍在。第二次查实后才允许发送恢复。重复扫描、重开和重复确认没有新增尝试或写入。相同事件换摘要在预检被拒绝，错版、旧代次和撤权均为本测试范围内的拒绝。
- [接收器脱敏记录](alarm-receipt-events.tsv)按模式保留两次 PUT 和两次 GET。两次 GET 的效果、尝试及 SHA-256 均与触发 PUT 相同，先 BLOCKED 对应 HTTP 503，后 FOUND 查到原落盘效果。每次 PUT 仅一条 MOVE，核对原文字节与交付摘要，另查接收器 applied、put-requests 和 lookup-requests 的数量与顺序。TSV 不含原始请求头、凭据、正文、机器路径或服务器地址。效果和尝试号属于本轮隔离运行。

接收时刻取自独立进程进入 HTTP 处理函数时的系统墙钟，按 UTC 列示。逻辑时刻相对样本起点，两种时钟分开记录。没有据此计算性能。

| 来源 | 触发 PUT | 首次 GET | 再次 GET | 恢复 PUT |
| --- | --- | --- | --- | --- |
| local | 11:26:16.820 | 11:26:19.416 | 11:26:20.248 | 11:26:20.280 |
| external | 11:26:28.126 | 11:26:30.313 | 11:26:31.057 | 11:26:31.082 |

取证只在告警回环显式启用 `record-effect-evidence`。复用了已有夹具的独立目录与原子落盘方式，单独新增 receipt-events.tsv。与暂停分支同名取证格式有交叠，后续合并时每个分支只应保留一个记录点。本轮未合入或运行 C104。

## 正式接线的阻断点

[AlarmPlan](../../execution-plan/src/main/java/io/gewu/platform/plan/AlarmPlan.java) 保留原规则和两参工厂。第三参可显式提供 HttpReceipt，字段为 targetId、bindingRevision、resourceDigest。缺省省略 alarmDelivery，沿用原存储格式和指纹算法。新存储格式为 `execution-plan-storage-group-alarm-http-v1`，冻结完整 14 字段输出契约、原端口、目标版本与资源摘要。只在受管告警链中有效，保留内部交换及 count.out 审计。计划测试使用结构声明，校验原审计字节与指纹关系、篡改、缓存和执行拒绝。实际五包在旧图路径运行，尚未通过工作台发布带目标的告警图。

当前仅可冻结和读取新计划。通用校验、算子准入、告警执行校验及 Worker 包预留均拒绝 `ALARM_DELIVERY_RUNTIME_UNAVAILABLE`。正式承载还需新修订的工作台目录授权、目标契约核验、固定会话和原分区租约、原图同批交付责任、控制原号查证。不能把索引 2 当成单独授权条件。须同时核 sustained-alarm 阶段身份、分区和代次。映射校验保留信封键，业务去重另用事件身份。在正式能力接通前不能将旧图自动升级。

未覆盖正式 START、现场签章、受管连续段、真实进程崩溃、外网、真实缺测、多目标推进或五图整体验收。设备进度来自隔离时钟。Kafka 用于独立临时计算和交付日志，设备输入来自清单。未启动正式服务栈、浏览器、代理、负载或性能测试。

## 定向复跑

Java 17.0.19，进入 platform，先核预热缓存及隔离 Kafka 4.1.2 依赖。功率回归沿用本工位已有 PowerPublicationIT 发布原件，载荷 SHA-256 为 `d3dd873bd03d40d07c37537495716a89f4b96ca0ebbbdd9169bdd3f6114150e4`，已核对与本次两个功率 ZIP 一致。新工作区缺原件时按[功率步骤](../../operator-examples/power-integral/verify/minute-power-http.md)在归档后定向生成。只使用仓内配置，配置报错须先脱敏。

```powershell
$settings = (Resolve-Path -LiteralPath build-support/maven-central.settings.xml -ErrorAction Stop).Path
$repo = (Resolve-Path -LiteralPath $env:REPO -ErrorAction Stop).Path
$env:GEWU_JOURNAL_KAFKA_LIBS = (Resolve-Path -LiteralPath worker-service/target/power-kafka-libs -ErrorAction Stop).Path
if (!(Test-Path -LiteralPath (Join-Path $env:GEWU_JOURNAL_KAFKA_LIBS 'kafka_2.13-4.1.2.jar'))) { throw 'missing fixture' }
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$common = @('-B','-ntp','-o','-gs',$settings,'-s',$settings,"-Dmaven.repo.local=$repo",
    '-Dsurefire.failIfNoSpecifiedTests=false','-am','test')
mvn @common -pl execution-plan '-Dtest=AlarmDeliveryPlanTest,GroupTemperatureSnapshotTest,OperatorPlanAdmissionTest'
if ($LASTEXITCODE -ne 0) { throw 'plan tests failed' }
mvn @common -pl 'operator-examples/field-calculation,operator-examples/condition-routing,operator-examples/sustained-alarm,operator-examples/event-count,operator-examples/power-integral,operator-examples/window-aggregation' '-Dtest=io.gewu.examples.fields.ArchiveTest,io.gewu.examples.conditions.ArchiveTest,io.gewu.examples.alarm.AlarmArchiveTest,io.gewu.examples.eventcount.ArchiveTest,io.gewu.examples.power.ArchiveTest,io.gewu.examples.window.ArchiveTest'
if ($LASTEXITCODE -ne 0) { throw 'archive tests failed' }
mvn @common -pl worker-service '-Dtest=AlarmReceiptLossIT'
if ($LASTEXITCODE -ne 0) { throw 'alarm test failed' }
mvn @common -pl worker-service '-Dtest=PowerHttpIT,AlarmGraphKafkaIT,PumpTimeReopenTest,SharedPumpTimeTest'
if ($LASTEXITCODE -ne 0) { throw 'worker tests failed' }
```

复跑后在 worker-service/target 下逐行对照 alarm-receipt-local.tsv 与 alarm-receipt-external.tsv。接收器使用本轮新建的临时运行与随机回环端口，跨次复跑按身份关联和顺序断言，不固定上轮时刻和效果号。
