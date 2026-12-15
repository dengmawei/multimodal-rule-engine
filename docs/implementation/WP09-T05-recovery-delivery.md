# WP09-T05 时间责任故障接续开发回执

依据 S3 规划 §6.4、§8.6、§9 和开工单。沿用已确认的 Q1/Q2、一分钟算子包和原 RunSpec，Q3/Q4 的工业模板口径由对应工作包承接。

## 恢复协议与迁移

- 控制库执行 `V022__task_time_recovery.sql` 和 `V024__task_time_worker_retirement.sql`。接管固定 `recoveryId`、预期门代次、旧权、各 Unit 已提交及确认前沿、输入快照和替代会话。运行锁内持久围栏与撤权。新提交分支引用历史 `FrameRef`，历史帧、触发身份及效果身份保留原值。
- 接管检查来源分片、所有已接管材料、结算证明、窗口定时器及消费记录、原 H/P 和帧摘要。缺材料以 `BLOCKED` 保持原责任并提供机器可读原因。原材料按权限恢复后，用原操作重试。候选 Worker 用已确认历史与原输入复放尚未覆盖 R 的轮次。候选和持久原帧一致后才授予新分支。新授权下查询、确认原帧，原授权失效。
- 候选退出时，原运行控制者携带当前围栏代次和新 `recoveryId` 请求替换。固定 Worker 端点须返回新会话，旧决定持久标记 `SUPERSEDED`。新决定沿用冻结的恢复基点，迟到的旧准备结果无权激活。原运行与候选都只增补历史。
- 已过 R 的窗口和 EOF 使用原效果身份继续捕获和交付，不再回调算子。捕获、目标派发、目标回执确认及释放分别留证。外部目标使用 V023 及已准入连接能力。
- 普通 `PAUSED` 封住输入和帧提交，恢复继续使用原事件时间。停机命令复用持久意图，在停机门代次固定原关闭命令。旧请求不能关闭续跑后的新命令。匹配原会话的关闭回执可证明资源释放。认证端点已切换且运行门仍然封闭时记录原命令失效，控制重启后可直接沿用该证据。失联本身只维持 `STOPPING`。 `STOPPED` 保留时间帧、入箱、捕获及包用途供续跑。调用方显式指定原 RunSpec 进行 RESUME，再次获取任务槽和新提交授权。
- 已通过有界结算和交付检查的运行，如果历史失效会话的释放责任仍未确认，返回 `FINISHED_HELD` 和 `TIME_WORKER_RELEASE_UNPROVEN`。关闭运行门并释放任务槽，保留包引用、失效证据、状态和输出。首期固定端点无法取得已退出历史会话的回执时，保留这些责任；仅凭新会话可达或进程失联不会自动回收。

## 正式入口

以下路径均相对于 `/api/control/spaces/{space}/sample-starts/{requestId}/time-input/execution`。需要原运行控制权限。

| 接口 | 输入与证据 |
| --- | --- |
| `POST /recoveries` | `recoveryId`、`expectedGateRevision`。已停止运行显式传原 `resumeRunSpecFingerprint`。返回 `FENCED`、`BLOCKED`、`ACTIVE` 或 `SUPERSEDED` 和持久操作身份。 |
| `GET /recoveries/{recoveryId}` | 查询原操作及阻塞原因，成功激活后可查当前授权下的待捕获原 `FrameRef`。 |
| `POST /recoveries/{recoveryId}/advance` | 同一操作核验材料、准备候选、必要时复放并激活。RPC 应答未知时查询同一操作。 |
| `POST /pause`、`POST /resume`、`POST /stop` | 传 `expectedGateRevision`、`runSpecFingerprint`。READY／输入终结／外部目标确认仍由原接口证明。停止期间不根据墙钟推进 W。 |

## 复测入口

在只用于验收的源码副本运行，使用该副本构建的 Java 服务制品及仓库外专用 MySQL／MinIO 配置。以前置 T04 批次使用的正式包摘要 `4cc908dde53aea1ad660a993e067084214564c20bb02318dd5ffffccc5bca637` 复跑。故障版通过正式工作台 HTTP 保存规则。浏览器与 Nginx 交互由 T06 独立复测。

```powershell
# 当前工作目录为验收副本的 platform。
$mvn = 'C:\example\tools\apache-maven-3.9.10\bin\mvn.cmd'
$archive = '<正式温度算子 ZIP 的绝对路径>'
$ui = '<已安装 Node 依赖的工作台源目录>'
$settings = 'C:\example\config\wp01-t02\connections.properties'
& $mvn -B -ntp -o '-Dit.test=PeriodApplicationsIT' '-Dfailsafe.failIfNoSpecifiedTests=false' `
  '-Dt05.time-recovery=true' '-Dt05.fixture-reconcile-admission=true' `
  '-Dt05.fixture-settlement-seconds=140' '-Dgewu.fixture-service-startup-seconds=100' `
  "-Dt04.package=$archive" "-Dt04.ui-root=$ui" `
  '-Dt07.node=C:\example\tools\nodejs\node.exe' '-Dt09.nginx=C:\example\tools\nginx-1.31.10\nginx.exe' `
  "-Dt02.connections=$settings" verify
```

用例通过真实包安装和图保存启动原运行。`PeriodRecoveryVerifier` 使受控进程实际终止，用替代工作目录启动 Worker，在测试自有 scope 临时撤去一帧并还原原字节，随后以正式接口核对 R 和效果。应答夹具在 Worker 实际准备或关闭后丢弃成功响应，测试分别确认原授权失效、恢复与停止收敛和旧资源保留。每批生成 `platform/evidence/wp09/t05/recovery-*`。外部目标独立使用 `-Dt05.time-delivery=true` 分支及专用持久目标夹具。开发证据与独立 QA 结论各自登记。

## 开发验证记录

定向 Maven 构建通过 34 项，覆盖帧和执行轮次、包制品、时间观测、Worker 定时器及工程约束。真实环境上一轮完成两包安装、规则保存、原运行接纳和首帧提交。调用换主时，MySQL 发生 `08S01` 和读超时，结果返回 `TIME_INPUT_RESULT_UNKNOWN`。该轮保留为环境中断证据。 定向测试〔本地归档〕 · 真实环境中断〔本地归档〕

后续实测在原运行 `ref-965fe56a6019` 完成缺失原定时器帧的阻塞验证。还原真实帧后，候选 B 已准备并丢失 Ready 回执。B 实际退出，候选 C 承接原范围。旧操作返回 `SUPERSEDED`，原确认被拒，新授权从 1 升至 2，且成功确认同一帧摘要。该轮在后续数据处理入口得到 `TIME_INPUT_RESULT_UNKNOWN`，只用于候选替换检查点。 换主检查点〔本地归档〕 · 该轮中断〔本地归档〕

再次实测完成 W=60 处换主和已过 R 的原效果捕获，随后复现关闭请求丢失、原 Worker 已关闭但回执丢失及进程替换。该轮发现 MyBatis 无法读取具有多个构造方法的失效记录类型。修正后使用同一物理 MySQL 行复核，读回原命令、旧会话、替代会话和第 10 代围栏。读取复核仅验证持久证明可用。 时间与停机检查点〔本地归档〕 · 原记录复核〔本地归档〕

真实检查点接续验收通过。新控制进程在替代 Worker 启动前，从原 `STOPPING` 完成 `STOPPED`。随后新 Worker 以同一 `runScope` `ref-eced55c7798f` 恢复，旧停止请求被拒绝，原计划产出 24、12、42、18 四个窗口结果。自然结束再次丢失实际关闭回执并换会话，运行收敛为 `FINISHED_HELD`，保留五个失效命令的记录及两份运行包引用，运行门关闭且 Unit 撤权。 接续事实〔本地归档〕 · 构建摘要〔本地归档〕

`PeriodApplicationsIT#resumesOriginalStoppingRunAfterControlRestart` 支持使用 `-Dt05.stopping-test-proof=<证据路径>` 接续已到达 `STOPPING` 且失效证明已落库的本轮隔离运行。该操作会继续当前运行。需要重新验证所有故障点时，使用完整用例。若给完整用例传 `-Dt05.saved-graph-proof=<原完整用例事实.json>`，它从既有冻结规则修订创建新的隔离任务，并验证原计划摘要。

EOF 故障实测通过。在新运行 `ref-97783edecc19` 的 END 待收尾及尾帧已确认尚未捕获两个位置先后强制退出控制进程，实际 PID 为 27352 → 33524 → 40880。第二次重启后沿原范围继续捕获，最终四条结果、两条部分窗口，阶段完成，两份包引用均释放。通过正式冻结图创建独立任务，以 `-Dt05.time-recovery=true -Dt05.eof-only=true -Dt05.saved-graph-proof=<既有图证据>` 复测。 EOF 实测事实〔本地归档〕 · 构建摘要〔本地归档〕
