# 受管中断与采样父运行摘要 · #148 / #174

2026-12-27 北京时间。仓库 dengmawei/multimodal-rule-engine，分支 `dengmawei/m3-fe26-release-transfer`。旧轮[撤权后接口记录](../sampling-revoke/revoked.json)保留。旧例中 prepare 决定为 START、受管现状已中断，父摘要仍报告 WAITING_INPUT。这次以受管控制表为中断判据。

## 提交和读取边界

原分支本地和远端均为 `1121acacc9de5365cc821bec8faa18b05f69ad08`，工作区干净。远端 C103 `0c3e59defb0df14361726ba3433beabd2ed263d4` 正常合入 `2ae90f7b41007b4fd66b1f24478e13788de54f08`，预合与实际树 `a0987433875c1a323efb9cbf4f4e0fead3b11f61`。代码 `3803f0e1501e0a43bfd9089a296fcfdb52d73b6b`，在 workbench-ui 执行 `git log -1 --format=%H -- tests/review/sampling-parent` 查询证据版。

- 受管采样启用时，概览使用已核验的观察主体，核对受管授权的租户、组织、空间、服务身份、操作者和有效期。只收集同空间同主体获准的父运行键。冻结计划提供规则，当前运行提供操作号与运行版本，不能拿最新发布版替换。
- 远端观测完成后，按空间、运行和规则批量读取 managed_run_control，SQL 单表无锁。匹配运行版和中断决定才替换本次父摘要，撤下旧机组帧和旧控制操作。受管修订单列，父生命周期、父控制修订及原先获准的 STOP 保持独立。未匹配时保持原父运行观测，不凭阶段消失、回执历史或前端缓存推断撤权。
- 工作台总览与详情单列中断，运行中计数和筛选排除中断行。中断时撤下同运行、图修订和版本的旧曲线。只有真实命令许可才显示停止入口，此轮没有从页面执行停止。

## 真实服务联验

[入口](../../acceptance/sampling/pressure.py)调用原 sampling_services.py，Git blob `38aec2dcee582d99ad0d534180cc3115886cbc4d`。独立 MySQL、Nacos、MinIO、Kafka、四服务和目标，独立回环 Nginx 加载生产 dist。[Chrome](../../acceptance/sampling/pressure.mjs)使用本轮临时身份全程 GET，无响应拦截。脚本负责命令签发和拒写核验。每轮 gateway 字段记录端口及制品和配置散列。

### 单次受管通道

[服务原件](services.json)轮次 `7717ec02f213`，Nginx 56034，控制 54961，工作台 50581。图 `d7bba383-600f-4883-a60a-88d175646e18` R1，运行 `run-e9371594-a5e0-4ee5-b9ed-79b917d0a139` V1，规则 stage-planner-v1。[代理日志](proxy.txt)包含脚本两次父命令、prepare、channel、revoke 和撤权后拒写探针共六次 POST，前五次 200，最后一次 409。

| 时点 | 预期与实测 |
| --- | --- |
| 未获准 | 脚本和[页面](denied.json)各自收到 403 SAMPLING_PUBLICATION_DENIED。审批仅限原 R1，草稿仍 PARTIAL |
| 运行中 | [页面记录](approved.json)查回发布 IDLE 和启动 RUNNING，[受管决定](managed.png) prepare 为 START、修订 1。父控制修订 2，未报告中断。[总览](summary.png)和[诊断](detail.png)仍按父摘要显示等待输入，独立进度返回 200，五阶段 p0 提交各 2，A、dp 各确认 2，设备 D101 下一位置 2。未用分段读数回填父摘要 |
| 撤权后与刷新 | [页面原件](revoked.json)的 parent 和 refreshed 都保留父 RUNNING、父修订 2 和 V1，受管计算为 INTERRUPTED、首因 MANAGED_INTERRUPTED、受管修订 2，仅允许 STOP。[摘要](revoked-summary.png)和[详情](revoked-detail.png)显示中断，禁止继续执行，返回焦点恢复。[原 START](revoked-prepare.png)仍可查。[进度](revoked-progress.png)为 404 POINT_OBSERVATION_NOT_FOUND，不显示旧曲线 |
| 控制服务重启 | 终止本轮控制子进程，原 JAR、端口、库和配置启动新进程，不重复签发。[新会话](restarted.json)重查及刷新与撤权后一致。[原决定](restarted-prepare.png)仍为 START、修订 1，[撤权决定](restarted-revoke.png) INTERRUPTED、修订 2。[总览](restarted-summary.png)与[诊断](restarted-detail.png)不再报告等待输入。[阶段](restarted-progress.png)仍为 404 |
| 写入边界 | [核账](stopped.json)同通道拒写为 409 RUN_PREPARATION_REQUIRED。首笔丢回执按原号 GET 查证，A 两笔 PUT 和订阅值 0.7、0.8，撤权前至重启复查完成 PUT 日志逐字节相同。页面不发命令，没有实际点击停止 |

### 普通采样

[普通服务](ordinary/services.json)轮次 `83238e552543`，Nginx 54284，图 `b7ac6536-6463-4477-9adf-c63c17827964` R1，[无许可](ordinary/denied.json)为 403。授权后[代理](ordinary/proxy.txt)仅有两次脚本 POST，无 managed-runs 请求。发布 IDLE、启动 RUNNING，运行 `run-eebca287-0982-4703-b52c-23bbb99c8dd3` V1。[Chrome](ordinary/approved.json)的进度请求同样为 404 POINT_OBSERVATION_NOT_FOUND，[摘要](ordinary/summary.png)和[详情](ordinary/detail.png)保持普通 WAITING_INPUT，未报告受管中断，返回同一行。两轮均无 502，静态 favicon 缺失与业务无关。

## 回归与复跑

沿用[普通模式环境说明](../sampling-pressure/README.md#复跑)，从 platform 开始。干净构建保留 ArchiveTest、OutputMappingTest 及均温 PackageArchivesTest。本轮复用同源档案并重打服务、result-output 和工作台。

```powershell
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2'
mvn.cmd -o -B -ntp -pl control-service,worker-service,package-service,workbench-service,operator-examples/field-calculation,operator-examples/result-output -am package '-Dtest=ArchiveTest,OutputMappingTest,ManagedSamplingObservationsTest,PointRunObservationsTest,ManagedRunLifecycleTest,SamplingCompilationTest,SamplingPublicationTest,SamplingGateTest,SamplingObservationTest,StageObservationControllerTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 operator-examples/result-output/package-operator.py
Set-Location workbench-ui
mvn.cmd -o -B -ntp -f ../pom.xml -pl operator-examples/group-temperature -am test '-Dtest=PackageArchivesTest' '-Dsurefire.failIfNoSpecifiedTests=false'
npm.cmd run build
node --test --test-concurrency=1 tests/unit/*.test.mjs
node node_modules/@playwright/test/cli.js test graph-temperature.spec.mjs graph-pressure.spec.mjs run-monitor.spec.mjs transfer-archive.spec.mjs window-evidence.spec.mjs --workers=1 --grep '受管中断|采样查证|候选|发布|启动|归档|交接|接续|激活|controlScope|commands|授权拒绝|原版本|运行换版|失权|managed-|backlog-|原窗|同窗'
python -B -X utf8 tests/acceptance/sampling/pressure.py --channel
python -B -X utf8 tests/acceptance/sampling/pressure.py
```

使用已装依赖，缺依赖时先按前述环境说明安装。各步骤检查退出码，真实环境串行退出后再启动下一轮。每轮在 node_modules 下新建 sampling-parent-* 或 sampling-live-*，不复制原始配置、凭据和服务日志。

[回归摘录](regression.txt)记录 Maven 定向打包 14 + 29 项、工作台构建、293 项单测和 32 项固定响应 Chrome 用例均通过。首次编译时新增测试的 verify 与基类方法同名，改为明确调用 Mockito 后重跑通过。Vite 入口 633.93 kB 有体积警告。授权边界、跨空间、错规则、错版、授权读取中失效和批量调用次数由控制端单测覆盖。固定响应验证同页刷新、旧曲线迟到、未获父级停止能力时不补操作。

未做全量 Maven verify、全量 Chrome 回归、持续调度、跨宿主接管、其他图或吞吐测试。未实连 Redis 或 ClickHouse，不用备份回放证明正式接收。主线集成和签收另计。
