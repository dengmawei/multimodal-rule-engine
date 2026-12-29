# 同一运行的分段接管与终局核账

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
