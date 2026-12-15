# WP09-T01 时间协议、轮次与准入交付

依据 [S3 工程落地规划 §5、§6、§8.2、§10](S3工业事件时间与四模板工程落地规划_V0.1.md)。2026-12-03 用户确认采用 Q1、Q2 推荐语义。分钟统计使用 UTC 毫秒和 60 秒半开窗，新增样本 `t < W` 走迟到终结。同刻不同采样分别计数，非空窗只追加一次样本均值结果。有限运行到 H 输出 PARTIAL 尾窗，空窗无结果，无效和迟到记录留审计事实。

## 已实现的契约

| 范围 | 实际依据与边界 |
|---|---|
| 时间比较和有限终点 | `operator-sdk` 的 `NodeRequirements.Time.POINT_EVENT_TIME_MS_V1` 和 `execution-plan` 的 `TimeProfile`。毫秒对齐、半开窗、W 关闭比较与 `P = max(H, successor(B), L)` 可独立验证。Planner 要求边上的原始 `eventTime`、毫秒对齐的精度声明及 APPEND。 |
| 公共回调 | `WatermarkAware`、`TimerAware` 和相应事件记录沿用既有 `OutputCollector`。毫秒 profile 的 `WatermarkEvent` 同时检查普通 W 和终结轮次中的 W、H、P。通用 `TimerEvent` 不携带 profile，毫秒精度由宿主的 `ExecutionRound.Timer` 在回调前检查。公共接口不包含执行授权、提交分支或持久存储类型。 |
| 内部轮次 | `ExecutionRound` 区分来源 DATA/WATERMARK/IDLE/RESUME/END 和本地 TIMER、回调、发布、收尾步骤。来源位置、Lane 序号、Unit 顺序和 stateSeq 分开。触发身份在 owner 或分支变化后保持稳定，候选轮次另带 RunSpec、授权和前驱。 |
| 候选帧 | `ExecutionFrame` 承载命名空间状态增量、timer 注册/取消/消费、Lane 进度、水位线步骤、H/P 和输出。定时器轮次必须在该帧包含原触发的消费记录；进度标记在帧内业务效果之后。帧摘要基于版本化规范字节。 |
| 规划与部署 | Planner 仅在能力配置允许、边契约满足要求时生成新 profile 的候选计划。包能力注册识别 `EVENT_TIME_TIMER_V1` 与 `NAMESPACED_VALUE_STATE_V1`，审查责任归部署。旧样本准入对新 profile 硬拒绝，即使将该 profile 填进旧准入配置；旧 Worker 也拒绝未知必需包能力。 |
| 兼容 | 旧 profile 继续使用 `execution-plan-storage-v1`，旧计划和 V1 样本轮次保持编码字节与摘要。点样本时间 profile 的冻结计划使用 `execution-plan-storage-point-time-v1`，内部轮次和帧分别使用 `event-time-round-v1` 与 `event-time-frame-v1`。现有样本运行不会自动迁入新协议。 |

## 受控混部边界

核对 2026-12-02 16:16:53 的演示 Worker JAR，其嵌入的协议与 SDK 制品只有旧样本轮次接口，缺少新轮次、帧编解码和这两类时间回调。当前构建的 Worker 增加了新契约与识别逻辑，但执行宿主仍是旧样本模型，T01 没有开放时间轮次运行。

新时间冻结计划到达 12 月 2 日 Worker 时，其原版读取器在重建节点前返回 `PLAN_STORAGE_FORMAT_UNSUPPORTED`，即使旧配置把新 profile 加入白名单也无法准入。当前读取器只接受 profile 与格式相符的计划，拒绝把新计划改标为 V1，也拒绝把纯旧计划改标为点样本格式。

受控混部还有控制面的独立保护。`RunStartCoordinator.prepare` 在固定 RunSpec 和准备 Worker 之前调用旧样本准入；当前版本对新 profile 返回 `SAMPLE_TIME_RUNTIME_UNAVAILABLE`。本轮新增的是协议与拒绝路径，T02/T03 交付后再定义新运行时和旧 Worker 的能力协商。

## 后续任务接点

- T02 使用 `ExecutionRound.Input` 和 `LanePosition` 承接来源接管。来源权限、固定依赖、进度顺序、来源材料和持久查询仍由接入层实现。
- T03 依据已绑定的公共值编码解析命名空间及 timer payload，负责真实注册、代次裁决和单帧持久提交。内部帧中的序号和回调游标属于候选数据，R 和输出派发资格由权威仓储裁决。
- T04 交付一分钟统计包、页面、坏值和迟到履责及尾窗实际输出。T05 恢复接管需要从权威的恢复材料建立新分支前驱，不能把异分支候选帧直接当作有效提交。
- 新增 SDK 类保留原 `Operator` 的方法签名。部署新制品前仍按平台现有 SDK 制品摘要规则核对包的验证证据。此次验证了旧样本线格式，未用新制品接管正在运行的演示任务。

## 复测方法

JDK 17、Maven 3.9.10。在 `platform` 目录执行：

```powershell
$env:JAVA_HOME = 'C:\example\tools\jdk-17.0.19.10-hotspot'
$env:JAVA_TOOL_OPTIONS = '-Dfile.encoding=UTF-8'
& 'C:\example\tools\apache-maven-3.9.10\bin\mvn.cmd' -B -ntp -o -pl workbench-service -am '-Dtest=StagePlannerTest,PlanningContractsTest,TimeProfileTest,ExecutionRoundTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

全量 Maven `-B -ntp -o verify` 在独立源文件副本执行，保持演示使用的 JAR 不变。副本包括 `platform` 的源码和构建目录所需材料，排除既有 `target`、`node_modules`、IDE 目录、前端制品和历史证据。A05-S3-01、A10-S3-01 的契约覆盖对应 E01/E06；入箱、窗口统计、恢复、浏览器与外部环境联验按后续任务分别记录。

## 旧 Worker 二进制复验

冻结计划复验日志〔本地归档〕记录实际 12 月 2 日 Worker 制品摘要，并在旧样本配置中同时放行旧、新两个 profile。补丁前的点样本冻结计划可被旧 Worker 读入并准入。补丁后，同一逻辑计划只变更存储格式，其固定字节交给旧读取器会被明确拒绝；当前读取器可往返并在部署阶段拒绝。两次生成的旧 profile 计划逐字节一致。另有旧轮次协议复验〔本地归档〕记录旧 Worker 对新轮次报文及伪装在旧报文中的格式标记的拒绝。

独立复测可从 12 月 2 日 Worker JAR 的 `BOOT-INF/lib` 提取 `execution-plan`、`operator-sdk`、`contracts`、`contract-json` 和 `jackson-*` 依赖到同一目录。使用 JDK 17，在 `platform` 目录执行：

```powershell
$oldWorkerLibraries = '<旧 Worker 依赖目录>'
$probeEvidence = (Resolve-Path 'evidence/wp09/t01').Path
java -cp "$oldWorkerLibraries\*" "$probeEvidence\ReadFrozenWorkerPlan.java" "$probeEvidence\point-plan-before.json" accept
java -cp "$oldWorkerLibraries\*" "$probeEvidence\ReadFrozenWorkerPlan.java" "$probeEvidence\point-plan-after.json" reject-storage
java -cp "$oldWorkerLibraries\*" "$probeEvidence\ReadFrozenWorkerPlan.java" "$probeEvidence\legacy-plan-after.json" accept
```

## 验收结果

- 定向测试〔本地归档〕通过 39 项，包含 SDK 毫秒精度、Planner 契约取证、两种冻结格式的约束和旧样本黄金摘要。
- 独立目录全量 Maven verify〔本地归档〕通过 437 项，零失败、零错误、零跳过。测试摘要〔本地归档〕和源码摘要〔本地归档〕绑定本轮验证快照。
- 最终 Worker 制品复验〔本地归档〕使用打包后的依赖重新读取相同冻结文件，仍按预期拒绝部署新时间计划，并准入原样本计划。制品摘要〔本地归档〕

对应 WP09-T01 契约及准入退出。实际时间调度、窗口输出、持久接管和故障恢复属于后续任务。
