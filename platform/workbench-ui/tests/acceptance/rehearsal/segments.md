# 同一运行的分段接管与终局核账

## 固定后端 bcbec26c 的协议复核

合并 `e6737f45ddbf5e6f202dcb7aca5b6f979ba8d5f5` 的双亲依次为 `0a7722d9cad7dc30fbafecdb61de4abf2c6f5582`、`bcbec26cff396a54cacfcba0431b0f12f3a8a7b6`，树为 `dd9e483587f5f75fc42512c9b806026bca4b1585`。以下更新保留后文各次历史结论。

- 已对照后端 [verify.py](../../../../control-service/src/test/scenarios/runtime-segments/verify.py) 和 [audit.py](../../../../control-service/src/test/scenarios/runtime-segments/audit.py)。正段只有一个空 POST。收到 503 WORKER_PREPARATION_RESULT_UNKNOWN 时重验原 prepare 与未中断状态，按 1、2、5 秒间隔仅 GET 当前段，只有 503 CHANNEL_RESULT_UNKNOWN 继续等待。拿到原件再 GET 比对，不重发 POST。耗尽则停止，不签收未知段。代理保留首个 503，查回成功不使该轮代理健康检查通过。离线用替身检查等待参数，没有实际等待或计时。
- 后端直连专项每个健康正段有一次 GET 回读，另有六次独立拒绝探测。代理短样本健康正段仍有两次同号 GET，保留重复查询断言。两套报告不得互换。后端 `verify_requests` 对撤权后的拒绝码要求 RUN_PREPARATION_REQUIRED，比 `verify.py` 可接受的两个拒绝码更窄，遇到其他码保留审计失败。
- 后端直连专项为 67 条加 1 条越界哨兵，段上限 17，预期游标依次 0、17、17、34、51、67。第 3 段只排空。代理继续按每段 1 条的独立短样本核账。两者都不能替代[五图同批原报](same-source.md)。当前授权只覆盖压差、实时均温的分段，不能把窗口、告警、计量改走同一入口。
- 后续获准实机时按[后端说明](../../../../control-service/src/test/scenarios/runtime-segments/README.md)在 platform/target 下用新报告路径执行，随后依次运行 `audit.py <报告.json> <新摘录.jsonl>`、`test_audit.py <报告.json>`。后端原报告旁需有同名 .private.json，严禁复制进 UI 或提交。本轮仅以受控请求序列调用原 verify_requests，未取得同一候选的私有日志，未复跑后端真实原件。

## 接收端原子移动取证

接续基线 `f6315eb2b2e82ec3abf5e383d419377e33a53aef`。测试目标 ReceiptTargetProcess 的专用 Properties 键 `record-effect-evidence` 默认关闭。仅独占的 `live.py --segments` 入口在启动前对临时 A.properties 显式开启。旧通道、未配置时首次 502、只写且不可查询的负能力夹具继续使用原协议。无需开启共享配置，绝不复制含令牌的 Properties。

每次使用新目录。已鉴权的有效 PUT 和 GET 逐次追加到 `receipt-events.tsv`，无表头，按下列顺序以制表符分列。失败时也从临时卷保留已有的该文件。新分段报告在 `receiver.events` 保存对应结构化副本，现场结束与复算时都要求二者完整且逐项相等。记录缺失、截断、身份错配、时钟逆序、重复或与原段及落地日志冲突均拒绝验收。旧原件不回填。

| 字段 | 含义 |
| --- | --- |
| method、outcome | PUT 的 MOVE、REPEAT、CONFLICT 或 GET 的 BLOCKED、FOUND、ABSENT、UNSUPPORTED。MOVE 只表示移动成功，仍可能丢响应 |
| target、effect、attempt、payloadDigest | 受控目标、效果号、当次请求尝试号及 SHA-256 摘要。首笔 MOVE 绑定原尝试，Worker 的每次查询都要匹配。旧 GET 未带尝试或摘要时以 `-` 留空，不得据此通过分段核账。无正文、令牌、地址、查询串或完整请求头 |
| receivedMs、beforeMoveMs、afterMoveMs、decidedMs | 同机 Unix 毫秒。处理器入口、原子移动前、成功返回后、准备写取证记录。只有 MOVE 有中间两个时刻，其余为 `-`。入口和决定时刻不能替代上游发起及确认 |

临时文件强刷完成后，紧贴 `Files.move(..., ATOMIC_MOVE)` 两侧取时，在注入丢回复前同步追加证据。GET 和幂等 PUT 不产生第二个区间。不使用文件时间、请求开始或段汇总补点。移动和写取证文件之间仍有进程中断窗口，缺失时保留失败。同步追加有额外 I/O，本轮不据此评价吞吐，也不证明跨机对时、断电持久性或生产目标行为。

从 `platform` 复跑以下轻量检查，使用 Python 3.11 和 JDK 17。第一条只编译该 Java 文件，在独占临时目录和 127.0.0.1 临时端口启动小夹具。第二条只用离线样本。分段 POST 503 WORKER_PREPARATION_RESULT_UNKNOWN 后只 GET 同段，若再得 503 CHANNEL_RESULT_UNKNOWN 即停止，重复进入原状态仍只 GET，保留两次业务码。

~~~powershell
$dir='workbench-ui/tests/acceptance/rehearsal'
& $py -B -X utf8 "$dir/test_receipt_target.py" -v
if ($LASTEXITCODE) { throw 'receipt target' }
& $py -B -X utf8 "$dir/test_segments.py" -v
if ($LASTEXITCODE) { throw 'segments' }
~~~

本轮用 Temurin 17.0.19 独立编译并执行 4 项回环检查，全部通过。首笔断连后、发起首次 GET 前已读到 MOVE 和原件。阻断、放开查证、同号重复、摘要冲突以及重启后换号重复只留下一个生效文件和一个区间。延迟启用只能看到 FOUND、REPEAT，缺失 MOVE 会被拒绝。默认关闭时复核了首次 502 以及不可查询时的 405 和重复追加。另有 18 项分段、11 项追查、6 项旧预演离线测试通过，归档矩阵复算退出 0。未运行 Maven、服务栈、Kafka、浏览器或负荷测试。

后续独占实机复测沿用本文命令。对已取得的同轮新报告，可用预先冻结的同机截止毫秒 `$cutoff` 执行 `& $py -B -X utf8 "$dir/segment_host.py" "$root/segmented.json" --cutoff-ms $cutoff`。只对已核对的 A 端 MOVE 列出三组效果号。上界小于等于截止归入 byCutoff，下界大于截止归入 afterCutoff，其余归入 uncertain。跨界项不能移入任一确定组。精确 appliedAt、dp 端生效、逐帧提交、端到端截止、积压年龄和 P99 仍未验。

## 首轮分段入口记录

本轮从 `3ec248a23030cfe5eaa4503428ac78d0135cf8e8` 接续，按 `git show` 读取后端 `70a99bf1354a7cf8c30b9997450c009da4ba1cb3` 的 ManagedRunController、SamplingRuntimeSessions、SamplingChannel 和 SamplingPump。两支尚未集成。本轮只跑离线脚本，保留旧六路径、十格、代理失败和曲线原件。固定后端提交里还没有 `control-service/src/test/scenarios/runtime-segments/verify.py` 和实测收据。下面的独立入口与预期仍需对照后端实测，不能据此签收。

## 原段与分母

- 仅 PRESSURE、REALTIME 使用带 `endOffsetExclusive` 的新授权。复用现有注册、目录、发布、启动、签发和浏览器查原号。签发前把独占空主题的读数上限设为每段 1 条，压差批准 [0, 2)，实时均温批准 [0, 4)。保留原授权与传输时限，审计图继续使用旧入口。
- 代理路径为 `/api/control/spaces/{space}/rules/stage-planner-v1/managed-runs/{run}/channel/segments/{number}`。从 1 开始，当前段空 POST 一次，同号 GET 两次，比对完整 JSON、请求摘要和段事实再存档。段号、起点与排空标记由路径、授权和上一份已查证原件确定。控制端只保留当前段。禁止重发、跳号和回到旧通道补结果。
- POST 失联只查原段。明确拒绝、查无原件、结果未知、两次 GET 不一致、与成功 POST 不一致、段收据矛盾或 16 段内不能收尾时停止。进程内重查只走 GET。现场入口失败后保留原件并撤权，不能重启旧运行续写。代理失败即使查到原件也不通过整格代理验收。
- 每段以同一运行、版本、计划摘要、签发分区和计算写者代次核对全部阶段头。非空段以独立源记录的最后一个实际位点加一作为下一游标。只检查半开区间内的真实 Kafka 位置，空读允许原地停留。上一段 `unresolved > 0` 时只排空，不得移动游标或改变阶段头。到达授权末端且未清零仍须排空。查明原尝试后可领取先前尚未发送的责任，禁止把重发当成查证。
- 使用独占主题生产回执和 `read_committed` 回读至 EOF，对比主题实例、分区、绝对位点及原报摘要。独立接收端按顺序比对 PUT 的效果、原尝试、实际载荷摘要与值，再核对已生效文件、丢回复、被阻断与恢复后的每一次 GET。压差另核对 dp 的发布和逐段新增订阅值。代理访问记录须逐段匹配客户端方法、路径与状态，浏览器身份和原命令沿用十格断言。
- `ledger.py` 继续使用独立预期与逐笔时钟。分段夹具的 scope 增加 `sourcePartition/startOffset/endOffsetExclusive/maxRecords`，每批在原字段之外列出 `number/offsets/drain/unresolved`。显式父引用可指向同运行先前批次，仍检查来源、序号、提交顺序、循环与重复。旧夹具继续要求稠密非空批次和同批父引用。

## 离线复算

从 `platform` 使用 [原说明](README.md) 的 Python 环境。测试只在内存副本和临时目录造错，未构建、起服务、跑浏览器或测性能。

~~~powershell
$dir='workbench-ui/tests/acceptance/rehearsal'
foreach ($script in 'test_segments','test_followup','test_rehearsal') {
  & $py -B -X utf8 "$dir/$script.py" -v
  if ($LASTEXITCODE) { throw $script }
}
& $py -B -X utf8 "$dir/check.py" workbench-ui/tests/review/rehearsal
~~~

| 检查 | 预期与本轮结果 |
| --- | --- |
| 新增 14 项 | 通过。受控样本在 [7, 13) 只消费位置 9、12，忽略 6、13，五段含空读和两次排空，A 端 2 PUT、3 GET。另覆盖末端排空、未知只读、未领取责任和跨段状态 |
| 错误注入 | 拒绝错号、越界、空读偷进、漏段、换运行或代次、头回退、排空计算、循环引用、原尝试或载荷错配、重复发送或生效、漏查证、伪造代理或截止结论 |
| 双模式入口 | 复用历史两种目录模式的代理身份副本，替换进程、Kafka、HTTP 和接收端边界，验证签发前配置、查证、落盘和撤权。历史一次性通道仅作字段兼容检查 |
| 原有回归 | 11 项追查与核账、6 项旧预演测试通过，归档十格复算退出 0。旧失败仍按原记录解释 |

## 获准后的独占复测

先固定同时包含两支的候选 SHA、后端脚本及收据 SHA，按 [原说明](README.md) 在同一候选准备四服务、页面、回环代理及工具。以下命令本轮未执行。后端命令参数按交接约定，须在脚本落地后复核报告路径及隔离 Kafka 日志离线回读命令。每次使用新目录，逐项检查退出码。

~~~powershell
$dir='workbench-ui/tests/acceptance/rehearsal'
$out=Join-Path $PWD ('target/segment-review-'+[guid]::NewGuid())
New-Item -ItemType Directory -Path $out | Out-Null
foreach ($scenario in 'PRESSURE','REALTIME') {
  & $py -B -X utf8 control-service/src/test/scenarios/runtime-segments/verify.py $scenario "$out/backend-$scenario.json"
  if ($LASTEXITCODE) { throw "backend $scenario" }
  foreach ($mode in 'local','hybrid') {
    $root="$out/$mode-$scenario"
    & $py -B -X utf8 -u "$dir/live.py" $mode $scenario $root --segments
    if ($LASTEXITCODE) { throw "保留原件 $root" }
    & $py -B -X utf8 "$dir/segment_host.py" "$root/segmented.json"
    if ($LASTEXITCODE) { throw "复算失败 $root" }
  }
}
~~~

每格保留 `segment-N.json`、`segment-exchanges.json`、`routes.log`、`timeline.json`、`trace.json` 及成功时的 `segmented.json`。按运行分开核对，禁止跨运行拼接。预期压差 HTTP 和 dp 均为 0.7、0.8，实时均温 HTTP 为 25、30、35。须另核对后端隔离日志的原始入口位置、阶段持久化与接收端记录，代理入口的源主题回读不证明完整阶段日志。缺原件、连接失败或超时均保留失败。

`terminalConsistent` 仅表示已核收到的阶段头、原尝试、查证、接收端及授权末端一致。公开摘要缺逐帧原文和父引用，逐笔发起、提交、生效、确认时刻分别列在 `unverified`。不能用段开始、观察时间、耗时或总数反推逐笔值。截止、积压年龄、P99、五图同源、分钟功率积分和正式负荷仍待实测。
