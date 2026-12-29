# 分钟功率显式 HTTP 交付与原尝试查证 · #179

基线 `df8d70a9`。共享契约 `f3728269`，工作台 `da5c5e8a`，Worker `349794e3`，控制 `017ff956`。仅覆盖独立功能样本。旧 DISCARD_AUDITED 仍按[审计通道](minute-power-channel.md)工作，原编码和指纹不变，原批目标为空，不发请求，返回 NOT_DELIVERED。

## 选择和授权

- 仅新修订支持[显式选择单个 HTTP 目标](power-http-terminal.md)。保存、读回和发布保留 integral.out 的唯一终点与配对描述。目录限当前空间，复核组、成员、类型、字段、单位和修订。服务端计算资源摘要。换组不能带入旧目标。原图的半小时默认值不变，正式分钟图需显式选 60000 ms 和来源批准的有效期，本例为 15000 ms。
- 工作台原图授权与运行写权分别核验。Nacos 的 `gewu.managed-runs.power-channels=[]` 默认为空。沿用审计通道的主体、空间、运行、计划指纹、快照、逐设备进度、来源和日志额度。在单项 Approval 增加 delivery，包含 graphId、graphRevision、target 和 endpointDigest。target 的 targetId、bindingRevision、resourceDigest 及独立的 endpointDigest 都按各自的 value 对象编码。前三者必须与计划一致。端点摘要由既有 HttpTarget 的 binding 提供。不能用新增配置给原审计图补目标。
- Worker 的 `gewu.worker-runtime.http-targets` 默认空。沿用受控目录和凭据，必须唯一匹配目标、版本和端点摘要。来源没有交付写权。仅显式 POST 首次给积分分区签发租约，核验固定会话、原图和完整派发摘要。计算分区 0、2 及交付分区 3 独占。按原帧登记目标与事件原文摘要，原批提交查实后才允许交付。
- 复用原控制路径的 POST `/channel` 显式推进。GET `/channel` 和 GET `/commands/{requestId}/power` 只读原件，不签发新租约、不推进计算或查写外部目标。控制先核对两阶段提交头，再用原分区和原帧摘要批量查已提交意向，逐项核对设备、窗口、事件、目标和尝试。摘要分列 calculation、delivery 和 effects，字段投影仍受授权约束。

## 计算、接收和结算

本轮在隔离 Kafka 4.1.2 与独立回环接收进程上运行。每组使用单独的持久接收目录。四点样本取自 `build-support/local-integration/pump-samples/v2/two-minutes.json`，两台泵各 60 kW，分别按设备的 VERIFIED_MARKER 封口。每个接收文件与正式积分事件逐字节相等，核对摘要、原计算帧和首个尝试。下表为完整样本的四项原件。

| 设备 | 相对窗口（秒） | confirmed 和 full（kWh） | 接收端唯一效果，均已 ACKNOWLEDGED |
| --- | --- | --- | --- |
| P101 | [0,60) | 1.000000 | `effect-556ec9840851411531f1307937ec03f136c5a027c71f2947080c61777bb3aa2c` |
| P102 | [0,60) | 1.000000 | `effect-041f4fd56f82aa3a53fcd2e0d450fd656064fb6fe36c9459a0f68062b323f90c` |
| P101 | [60,120) | 1.000000 | `effect-75226f951f01b83f77b34ee5c00797344ac17e417d72a06da974123666b95539` |
| P102 | [60,120) | 1.000000 | `effect-8f6b1a171787ef2b95e97652d3142e8371aa1ce2f6d795d69f2cc4fc72699725` |

1. 50 报加 4 条进度，两阶段各 54 批。积分第 25 批已写 Kafka 时模拟控制结算丢失，只能同号查原批后恢复。最终 108 个不同提交，每窗覆盖 60000 ms，缺口 0，GOOD。最后依据在第 55、115 秒，120 秒两报不回填旧窗。
2. 首笔 PUT 已在接收端生效但回执丢失。此时计算为 COMMITTED，交付为 UNKNOWN，另三项 PENDING。只读查询不访问接收端。第一次显式推进查原尝试受阻，第二次仅确认同一尝试，仍为 1 次 PUT，总体 PENDING。再次推进才发送剩余三项。最终 4 次 PUT、2 次原号查询、4 次唯一生效，交付 DELIVERED。重复查询与推进均未增加写入。
3. 另取第 0、60、120 秒的 6 报加 4 条进度，暂缺末报时拒绝计算。补齐后两阶段各 10 批。4 次 PUT、0 次原号查询、4 项生效。每窗 confirmed 为 0.250000 kWh，full 为空，覆盖 15000 ms，缺口 45000 ms，质量 UNKNOWN，原因 EXPIRED。交付 DELIVERED 不改变缺测事实。
4. 覆盖非功率图、审计图、错修订、错组、目录撤权或同版漂移、缺字段、错误目标或端点、旧租约、缺失提交、调换尝试和重复设备窗口等拒绝路径。未授权时不得外发。

| 样本 | 派发 SHA-256 | 来源末批 SHA-256 | 积分末批 SHA-256 |
| --- | --- | --- | --- |
| 完整 | `809d11fc2a28d7e1cada74bb911f32aaf93f3fa6f17d1cebe186251be9a3ae9b` | `b3e9a3e2765a95c38500e7b3075db3b32a722f2d58b34f691b73b061bb5c0091` | `6a7112be3fb9f08061f51f08c4d69dc6db2a58f1d1874c1463cf6670d66d3316` |
| 缺测 | `d9dfc528dfe6db138bd537cdee1cb931abe3d7e640ff2bd604acc25a1f7662c5` | `c6399665f7d7df4841c41acd09b06e932021ae687d99052b6d77cb446ccb8af0` | `f6b3dfc008cb75f5ed4f29468079424c3201a8b202f3c58d99bd4d508e17013e` |

## 定向复跑

本轮去重后计划 10、工作台 22、Worker 28、控制 31，共 91 项通过，失败、错误和跳过均为 0。Java 17，在 platform 目录的独立 PowerShell 中运行。REPO 指向预热离线缓存。先按[前项复跑说明](minute-power-channel.md#复跑)准备两个算子包、隔离 Kafka 依赖并核验归档摘要，保留 GEWU_JOURNAL_KAFKA_LIBS。本轮沿用已备好的包与依赖。下列各步成功且实际运行指定测试后再进入下一步，模块间从同工位 target 传递原件。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$settings = (Resolve-Path build-support/maven-central.settings.xml -ErrorAction Stop).Path
$repo = (Resolve-Path -LiteralPath $env:REPO -ErrorAction Stop).Path
$common = @('-B','-ntp','-o','-gs',$settings,'-s',$settings,"-Dmaven.repo.local=$repo")
$tests = @('-Dsurefire.failIfNoSpecifiedTests=false','-am','test')
mvn @common @tests -pl execution-plan '-Dtest=OperatorPlanAdmissionTest'
mvn @common @tests -pl workbench-service '-Dtest=ScenarioPlanningTest,PowerTerminalTest,PowerPublicationIT'
mvn @common @tests -pl worker-service '-Dtest=PowerHttpIT,PowerKafkaIT,PowerSessionIT,PowerGraphIT,BranchTimelineTest,PowerPublishedProbe,TargetDeliveryTest,TargetHttpTest'
mvn @common @tests '-Daether.priority.SimpleLocalRepositoryManagerFactory=100' -pl control-service '-Dtest=PowerStartProbe,PowerDispatchProbe,PowerReceiptProbe,ManagedStartDispatchTest,SamplingAuditSummaryTest,ManagedRunLifecycleTest'
```

## 失败与边界

首次回归发现图样测试字符串未闭合、目标诊断顺序覆盖原 TARGET_SCOPE_DENIED、控制局部变量重名。分别修复并复跑，保留原断言。Git 提交时提示共享 packed-refs.lock 已存在，未清锁，逐层核对提交和父提交。

真实持久范围为隔离 Kafka、Worker 本地归档与独立接收进程的落盘效果。工作台使用测试授权，Worker 取实际发布计划的目标描述，按临时 Kafka 实例重编原图。控制再读本轮 Worker 原件，权限、租约和数据库访问使用替身。未验证同一发布跨服务连续调用、真实 MySQL、Nacos 动态变更、跨进程恢复、真实外部目标或多副本故障。未运行服务栈、代理、C104、全量、负载、计时或五图联验，不作为签收结论。
