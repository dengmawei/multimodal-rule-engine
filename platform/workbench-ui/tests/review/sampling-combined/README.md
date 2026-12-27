# FE26、FE25 和 C103 同候选复核 · #174

2026-12-28，北京时间。仓库 dengmawei/multimodal-rule-engine，分支 `dengmawei/m3-fe26-release-transfer`。启动时本地和远端均为 `779688df6fe5b269e17f133036dd129fa0c386b5`，工作区干净。两个固定分支头均已回读，FE25 包含当时远端 main `52455eb61bc7785549722b791fc5f32591bf68d9`。

| 项目 | 合入 C103 | 接续 FE25 |
| --- | --- | --- |
| 第一父提交 | `779688df6fe5b269e17f133036dd129fa0c386b5` | `2b9ddd4e556b46c6444fcc34d1fe7837d5e55c07` |
| 第二父提交 | `374dd83783bd495a3ef496abe7d8a1c88a99eada` | `481b010e0d8ce32ba709a0d1149d0816f5585d9b` |
| 预合树与实际树 | `0c321a2c357636adf8216d7d9352f3ac26e15b58` | `3e2269850eb7e1c87bbd54879bc21037a102534f` |
| 提交 | `2b9ddd4e556b46c6444fcc34d1fe7837d5e55c07` | `59c8fef69abd3d496deb625159d627bb9a3bd444` |

两次无冲突。共享 packed-refs.lock 报占用，未处理该锁，逐次核验双亲和树。首次远端读取遇到连接重置，重读成功后正常推送，远端候选回读为 `59c8fef69abd3d496deb625159d627bb9a3bd444`。下列回归基于该生产代码，另补两处计量测试参数和独立联验材料。证据版在 workbench-ui 执行 `git log -1 --format=%H -- tests/review/sampling-combined` 获取。

## 合并检查和专项

- ManagedRunConfiguration 和仓内会话构造测试均为 12 参数。sampling-channels、event-cutoffs、alarm-markers、meter-progress 按各自配置读取，缺省均为空数组。受管摘要仍受启用条件与主体授权约束。外部直接使用旧 Java 构造器的调用方需同步补齐后置审批供应器。
- SamplingLifecycle.observations 使用当前运行的冻结规则，登记 managed.include 后分流，SamplingProtection.auditOnly 同时覆盖 EventPlan、AlarmPlan、MeterPlan。补测计量 V1 运行、V2 已发布时只解码运行版一次、先登记关联再批查，跳过普通诊断，并验证误配普通采样计划会被拒绝，未预留 Worker。既有控制专项覆盖原命令回查、审批错配、计量两分支截止和空队列、错版或跨空间、读取中失权以及中断后保留 STOP。
- GraphApi 自动合并保留 outputDirectory 和 pointScope 资产查询、采样与单点试算、诊断以及 pointVersions 的信号和发布回读核验。前端未改生产逻辑。
- 采样脚本 blob `7129fce9ee9b0ce7b1e765aa456ce35de287a833`。FE26 的 [Python 入口](../../acceptance/sampling/pressure.py)仍显式设置 managed 和 channel。METER 才读取可选 timely_meter，PRESSURE 不补造事件计划字段。原脚本三项测试验证旧调用、显式通道、保存规范字节和未复核修订拒绝。未修改共享脚本、签发或权限。

[回归摘录](regression.txt)记录离线 Maven 定向打包 86 项通过（算子 16、工作台服务 23、控制服务 47）。Vue 类型检查及构建通过，Vite 入口 685.21 kB，仍有超过 500 kB 提示。全量前端单测 362 项通过。完整 Chrome 单进程、零重试，250 项全部通过，耗时 12.4 分钟。含隔离试算 9、规则试算 7、运行监控 36、窗口证据与面板 15、告警 4、计量 9、输出 5。固定响应覆盖旧修订、返回焦点、旧曲线和拒权清理，另列下方两类代理环境。

## 真实受管压差

[服务记录](services.json)轮次 `64f09bd9fde8`，控制 52914，工作台 61520，Nginx 51446，Chrome 159.0.8154.113，Node v24.14.1。四服务、MySQL、Nacos、MinIO、Kafka、目标均为本轮隔离实例。生产 dist 与接口同源，制品和配置散列见 gateway。[浏览器](../../acceptance/sampling/pressure.mjs)无响应拦截，业务请求全为 GET。图 `b0e32f05-a96e-401c-abb6-ee713f72f64c` R1，运行 `run-b5a5c308-61aa-4ec7-87b1-c43e6873ef1b` V1。

| 预期 | 结果 |
| --- | --- |
| 无许可拒绝，批准限定原修订 | 脚本和[浏览器](denied.json)各得 403 SAMPLING_PUBLICATION_DENIED，草稿保留 PARTIAL。获准后脚本发布为 IDLE，独立启动为 RUNNING |
| 只读同号查证与页面返回 | [页面](approved.json)按原号查回，[prepare](managed.png) 为 START、受管修订 1。父控制修订 2，[摘要](summary.png)与[诊断](detail.png)为 WAITING_INPUT，返回同一行焦点恢复。独立 progress 200，source、join、calc、out0、out1 各 p0 提交 2，A 和 dp 各确认 2，耗时与备份未投影 |
| 撤权后区分父运行和受管中断 | [重读与刷新](revoked.json)保留父 RUNNING 和 STOP，受管修订 2、INTERRUPTED、MANAGED_INTERRUPTED。[总览](revoked-summary.png)及[详情](revoked-detail.png)显示计算中断，[进度](revoked-progress.png)为 404，旧曲线已撤下 |
| 控制服务重启后不复发命令 | 原库、端口和配置重启后，[新会话](restarted.json)及刷新结果不变，[原 START](restarted-prepare.png)和[撤权决定](restarted-revoke.png)分别可查。[摘要](restarted-summary.png)及[诊断](restarted-detail.png)保持中断，[阶段](restarted-progress.png)仍缺失。中断依据是有权读取的受管决定 |
| 原尝试丢回执查证，撤权不增写 | 脚本核对首笔原号 GET 1 次，两笔 PUT，订阅值 0.7 和 0.8。[代理](proxy.txt)仅脚本六次 POST，五次 200 和一次同通道 409 RUN_PREPARATION_REQUIRED，无 502。[重启核账](stopped.json)确认 PUT 日志逐字节不变 |

## FE25 画布和试算受控代理

[本轮启动器](canvas-check.py)沿用 [canvas.ps1](../../acceptance/isolated-trial/canvas.ps1) 暴露测试夹具的方式，在独立临时目录编译原 [CanvasTrialIT](../../acceptance/isolated-trial/CanvasTrialIT.java) 和测试辅助类，复用同候选 Maven 测试类路径及同版 JUnit Launcher。没有复制或修改工作台服务。首次启动器编译报错，误用 getTestsFound()，未启动浏览器。改为 getTestsFoundCount() 后重新执行全部三例，原断言未变。见[摘录](canvas.txt)。

使用生产 dist、独立 Nginx、Chrome 和工作台控制器，MockMvc 分派，受控身份、来源、内存行、目标和报告库，实际算子归档和规划进程。每个场景的 result.json 和 isolation.json 记录原请求、控制结果及保存前后对照。proxy-writes.json 从各自 Nginx 日志提取非 GET 的方法、路径和状态，使用原 [核验器](../../acceptance/isolated-trial/verify-canvas.mjs) 对完整日志和归档各验一次。

| 场景 | 预期与实测 |
| --- | --- |
| [缺来源](canvas/missing/result.json) | 试算计划 409 GRAPH_PLAN_NOT_VALID，定位 window.in，未提交试算，报告数为零 |
| [及时策略](canvas/timely/result.json) | 同修订隔离复跑两次，10 秒窗口值 26 ℃，脚本对照一致。未选择正式目标，[报告](canvas/timely/panel.png)按原号回读 |
| [完整策略](canvas/strict/result.json) | 同窗值 28 ℃。窗口和关联节点覆盖均为 75%，[输出面板](canvas/strict/output.png)往返两次。目标版本变化后 SCENARIO_TRIAL_PLAN_CHANGED，未把旧结果关联到新目标 |
| 隔离与失权 | 两个正例均验证旧修订 409、无权 403、获准后两次报告及独立命名空间、修改后清空旧表、撤权后原号查询 403。保存仍为 PARTIAL，正式准备拒绝。快照、引用、保存意图和目录均未改变，见[及时](canvas/timely/isolation.json)与[完整](canvas/strict/isolation.json) |

本轮画布原件在本工作区 node_modules 下 `canvas-tz8_v_dx`。复查已提交样本可在 workbench-ui 执行 `node tests/acceptance/isolated-trial/verify-canvas.mjs tests/review/sampling-combined/canvas --panels`。

## 复跑与范围

按[本机依赖说明](../sampling-pressure/README.md#复跑)准备仓外程序和本工作区依赖。从 platform 开始，本轮复用已安装的前端依赖、离线 Maven 和 Kafka 库，不复制服务。每步检查退出码。

```powershell
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2'
mvn.cmd -o -B -ntp -pl control-service,worker-service,package-service,workbench-service,operator-examples/field-calculation,operator-examples/result-output -am package '-Dtest=ArchiveTest,PackageArchivesTest,OutputMappingTest,SamplingAuditSummaryTest,MeterDispatchTest,IsolatedTrialTest,SamplingTrialsTest,PointTrialsTest,EventDispatchTest,AlarmDispatchTest,ManagedStartDispatchTest,ManagedSamplingObservationsTest,PointRunObservationsTest,ManagedRunLifecycleTest,SamplingCompilationTest,SamplingPublicationTest,SamplingGateTest,SamplingObservationTest,StageObservationControllerTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 operator-examples/result-output/package-operator.py
Remove-Item Env:JAVA_TOOL_OPTIONS
Set-Location workbench-ui
python -B -X utf8 ../build-support/local-integration/test_sampling_modes.py
npm.cmd run build
node --test --test-concurrency=1 tests/unit/*.test.mjs
npm.cmd run test:browser -- --workers=1
python -B -X utf8 tests/acceptance/sampling/pressure.py --channel
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2'
python -B -X utf8 tests/review/sampling-combined/canvas-check.py
```

在独立 PowerShell 会话中执行，NGINX 取已批准的本机程序。工作区自有 node_modules 下本轮压差原件为 `sampling-parent-d24e766eee`。只提交脱敏回读、截图及测试摘录。未重跑普通采样及仅签发模式，[上轮普通 404 对照](../sampling-dispatch/ordinary/approved.json)不计入本轮。未跑全量 Maven verify、真实窗口/告警/计量四服务交付、Redis、ClickHouse、压力测试或主线集成。
