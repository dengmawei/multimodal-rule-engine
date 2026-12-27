# 受管摘要与窗口、告警分发合并复核 · #174

北京时间 2026-12-27 至 2026-12-28。仓库 dengmawei/multimodal-rule-engine，分支 `dengmawei/m3-fe26-release-transfer`。保留[原撤权反例](../sampling-revoke/revoked.json)与[上轮修复证据](../sampling-parent/README.md)，本目录只收录本轮结果。

## 合并及兼容范围

| 对象 | Git 标识 |
| --- | --- |
| 第一父提交，合并前干净且与远端一致 | `7b3e3ffc58c9099f2f28b14b84dce2b08a1f190f` |
| 第二父提交，固定 C103 | `17492a481374a33b3d75be1aeb2bb3de2012a00a` |
| 合并提交 | `82bd1a048b6b4e0de21de1cc6a0ef10335f3efbc` |
| 合解树 | `86c4e11da9cdee7fc75c1e054d8c70e243afb6dc` |
| 只读计划复用与测试 | `c3ca925bba58b7453a5184df0692a4632dfca063` |
| 原 sampling_services.py 的 Git blob | `31a5b8becb9e6bf96fd0e8e5392ef23e402454a1` |

在 workbench-ui 执行 `git log -1 --format=%H -- tests/review/sampling-dispatch` 查证据版。唯一冲突在 SamplingLifecycle.observations。每条获准父运行读取一次运行版冻结计划，先用 plan.rules()、父行、图修订与指纹登记受管关联，再对无许可、过期、SamplingProtection.auditOnly(plan) 分流。窗口和告警都跳过普通诊断，受管控制状态仍在本轮统一批量核验。诊断、交接比较和各帧使用同一运行版对象，目标版本独立读取。没有增加权限、命令或状态缓存。

复查 ManagedRunConfiguration 自动合并保留受管观测和会话的启用条件。sampling-channels、event-cutoffs、alarm-markers 各自默认空数组，规则和审批不能互代。仓内生产装配和测试构造两处均使用 11 参数，旧版外部 Java 源码若直接调用 10 参数构造器需补最后一个告警审批供应器。未改 SamplingRuntimeSessions。Python 的 alarm 由 SCENARIO 判定，旧 PRESSURE 调用无需增加属性。

## 定向验证

[回归摘录](regression.txt)中的服务单测与固定响应浏览器回归独立于下节真实服务。

- Maven 串行定向打包覆盖算子 15 项、工作台服务 14 项、控制服务 39 项。另跑 SamplingAuditSummaryTest 两项，均通过。用替身核验窗口和告警在运行 V1、已发布 V2 时只解码运行版一次、先登记后批查、不调用普通 Worker 诊断。
- ManagedStartDispatchTest 覆盖三类规则只预留一次、原命令查询与重复确认、冲突拒绝、未知规则及窗口或告警误配普通采样计划时拒绝预留。EventDispatchTest 和 AlarmDispatchTest 覆盖正确审批、缺失或重复审批、错误归属、越界或乱序标记。ManagedSamplingObservationsTest 核对错空间、错版、错主体、读取中失权及批量调用。
- Python 旧参数与显式通道入口 2 项、前端单测 293 项、固定响应 Chrome 32 项通过，工作台构建通过。Vite 入口 633.93 kB，仍有超过 500 kB 的警告。

## 真实 PRESSURE 对照

[验收入口](../../acceptance/sampling/pressure.py)复用原 exercise。两次独立临时目录、随机回环端口、MySQL、Kafka、MinIO、Nacos、四服务和 Nginx，上一轮退出后才启动下一轮。[Chrome](../../acceptance/sampling/pressure.mjs)读取生产 dist，按原命令号查询，不拦截响应，浏览器业务请求全为 GET。脚本持有本轮临时授权并负责全部写命令。端口和配置、制品摘要见各自 services.json 的 gateway。

### 受管压差

[服务原件](services.json) 轮次 `9b486b7c87d5`，Nginx 49987，控制 55168，工作台 55856。图 `e9230323-28f9-4774-b349-ea2c3d8da114` R1，运行 `run-90c6cbe7-9679-4ae8-b1fe-e7ff416f736f` V1。Chrome 159.0.8154.113，Node v24.14.1。压差规则 stage-planner-v1，未提供窗口或告警标记配置。

| 验证点 | 预期 | 本轮实测 |
| --- | --- | --- |
| 原修订许可 | 未批准拒绝，批准后按原修订编译，草稿不改写 | 脚本和[页面](denied.json)各收到 403 SAMPLING_PUBLICATION_DENIED，R1 仍为 PARTIAL |
| 发布、启动、受管签发 | 原号查证，发布不启动 | 脚本发布 IDLE、启动 RUNNING，控制修订分别为 1 和 2。[Chrome](approved.json)查回同号 V1，[prepare](managed.png) 返回 START、受管修订 1 |
| 运行中读数 | 独立进度可查，父摘要不推断目标交付 | [摘要](summary.png)和[详情](detail.png)为 WAITING_INPUT，无中断标记。progress 200，source、join、calc、out0、out1 各 p0 提交 2，A 和 dp 各确认 2。缺失耗时与备份保留空值 |
| 撤权与刷新 | 明确中断，父级保留 STOP，旧曲线撤下 | [两次读取](revoked.json)均为 MANAGED_INTERRUPTED、INTERRUPTED 和受管修订 2。父 RUNNING、修订 2、V1 未变，动作仅 STOP。[摘要](revoked-summary.png)和[详情](revoked-detail.png)明确计算已中断，[原始决定](revoked-prepare.png)仍为 START，[进度](revoked-progress.png)为 404 POINT_OBSERVATION_NOT_FOUND |
| 同库重启 | 新进程重读控制表，无重复签发 | 同端口、JAR、配置重启控制服务，[新会话](restarted.json)及刷新保持中断，[总览](restarted-summary.png)与[详情](restarted-detail.png)一致。[prepare](restarted-prepare.png) 仍为 START、修订 1，[revoke](restarted-revoke.png) 为 INTERRUPTED、修订 2，[进度](restarted-progress.png)仍为 404 |
| 撤权拒写 | 拒绝通道且不增发 PUT | [代理](proxy.txt)仅脚本六次 POST，发布、启动、prepare、channel、revoke 各 200，撤权后同通道 409 RUN_PREPARATION_REQUIRED。[核账](stopped.json)显示重启复查后 PUT 日志逐字节不变，共两笔。脚本核实首次丢回执按原号 GET 一次，订阅值 0.7 和 0.8，未从页面执行停止 |

### 普通压差

[独立服务](ordinary/services.json)轮次 `072af6cbea08`，Nginx 57162，控制 55867，工作台 49763。图 `77871dc7-a472-4159-9227-347da0d478dd` R1，运行 `run-8cf950d8-c070-4f5a-8af6-4aea7d1753be` V1。未获准时[返回 403](ordinary/denied.json)，获准后脚本发布和启动各一次，[代理](ordinary/proxy.txt)只有这两次 POST，全程无 managed-runs 请求。

预期同为阶段 404 时，普通采样应保留父观察。[Chrome 原件](ordinary/approved.json)实测 POINT_OBSERVATION_NOT_FOUND，[摘要](ordinary/summary.png)和[详情](ordinary/detail.png)均保持 RUNNING、WAITING_INPUT，没有受管中断标记。返回定位同一运行。本轮没有驱动通道交付。两次环境均无 502。

## 复跑

按[本机依赖说明](../sampling-pressure/README.md#复跑)准备仓外依赖和本工作区 node_modules，从 platform 开始执行。各步检查退出码，已有环境复用本工作区算子包。全新目录先按[上轮准备步骤](../sampling-parent/README.md#回归与复跑)生成均温测试所需包。

```powershell
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2'
mvn.cmd -o -B -ntp -pl control-service,worker-service,package-service,workbench-service,operator-examples/field-calculation,operator-examples/result-output -am package '-Dtest=ArchiveTest,OutputMappingTest,EventDispatchTest,AlarmDispatchTest,ManagedStartDispatchTest,ManagedSamplingObservationsTest,PointRunObservationsTest,ManagedRunLifecycleTest,SamplingCompilationTest,SamplingPublicationTest,SamplingGateTest,SamplingObservationTest,StageObservationControllerTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -o -B -ntp -pl control-service -am test '-Dtest=SamplingAuditSummaryTest' '-Dsurefire.failIfNoSpecifiedTests=false'
Set-Location workbench-ui
python -B -X utf8 ../build-support/local-integration/test_sampling_modes.py
npm.cmd run build
node --test --test-concurrency=1 tests/unit/*.test.mjs
node node_modules/@playwright/test/cli.js test graph-temperature.spec.mjs graph-pressure.spec.mjs run-monitor.spec.mjs transfer-archive.spec.mjs window-evidence.spec.mjs --workers=1 --grep '受管中断|采样查证|候选|发布|启动|归档|交接|接续|激活|controlScope|commands|授权拒绝|原版本|运行换版|失权|managed-|backlog-|原窗|同窗'
python -B -X utf8 tests/acceptance/sampling/pressure.py --channel
python -B -X utf8 tests/acceptance/sampling/pressure.py
```

本机原件分别在 node_modules 下本轮新建的 `sampling-parent-dbb3076a3c` 和 `sampling-live-b29d097c2f`，只提交筛选过的回读、代理请求摘要和截图。未做全量 verify、全量浏览器、真实窗口或告警四服务写入、跨宿主故障转移或吞吐测试。未实连 Redis、ClickHouse。主线集成和签收待协调端。
