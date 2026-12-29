# 两分钟五图同源核账

从 `af527fbfad3bb6204cc35fb805f9e61cf7e50d83` 接续。当前可验证冻结参照、离线核账和错误检出。**未取得五图真实共源运行、恢复或独立目标收据**。旧 [入口校准](../../review/rehearsal/source/) 仅保留主题、整批摘要和数量，Worker 和目标为空。旧五图各自投料的报告也不能拼接交付。

## 一次投料的隔离入口

从 `530205d1495181fd1804d5aa5818d1c20289195d` 接续。先在 platform 下用 `python -B -X utf8 workbench-ui/tests/acceptance/rehearsal/test_wire_live.py -v` 复跑纯内存检查。新增 5 项，连同既有 66 项均通过，双模式参照各 116 行，旧归档和 Ruff 通过。受控替身覆盖非空分区、重复回调、提前 EOF、错实例、修订或绑定漂移、代理重复、错原报、追加时钟和单调时钟造错及失败目录拒用。**本轮没有启动实机环境或计时。**

获准独占后再执行以下命令。沿用 [README](README.md) 中的 Python 3.11 依赖和 MYSQLD、NACOS_JAR、GEWU_JOURNAL_KAFKA_LIBS、NGINX、LOOPBACK_JAR 本机路径，准备 Java 17、Node 24 和同一候选的现有包服务、控制服务及依赖 JAR。每种模式运行一次，禁止并行或复用旧目录。入口自行开关本轮回环实例，不接受在用集群或账号。

~~~powershell
$dir='workbench-ui/tests/acceptance/rehearsal'
$root=Join-Path $env:TEMP ('isolated-four-points-'+[guid]::NewGuid())
foreach ($mode in 'local','hybrid') {
  $folder=Join-Path $root $mode
  & $py -B -X utf8 -u "$dir/wire_live.py" $mode $folder
  if ($LASTEXITCODE) { throw "保留失败目录 $folder" }
  & $py -B -X utf8 "$dir/same_source.py" --check-wire $folder --output "$folder/recheck.json"
  if ($LASTEXITCODE) { throw "核账失败 $folder" }
  $result=Get-Content -Raw -Encoding utf8 "$folder/recheck.json" | ConvertFrom-Json
  if (-not $result.captureConsistent -or $result.interval.Count -ne 48 -or $result.boundary.Count -ne 2) {
    throw "缺隔离取证 $folder"
  }
}
~~~

每轮预留约 5 至 10 分钟，两轮顺序预留 10 至 20 分钟。这是排期估算。启动、登记和清理耗时待测，冻结后到整分钟锚等候 5 至不足 65 秒，首末报间隔 120 秒。串行单次发送，按锚加 0、5、…、120 秒到点，每次依序两泵，第一泵回调确认后再发第二泵。保留 [point_transfer.py](../../../../build-support/local-integration/point_transfer.py) 使用的生产者及每报 10 秒 flush 上限。未知或超时立即停止，不重投、不移动锚。回环取证的发送迟到上限选为 1000 毫秒，墙钟相对单调钟增量偏差上限为 100 毫秒，均只用于发现排程和时钟异常，不是业务性能门槛。

- [wire_live.py](wire_live.py) 复用采样脚本的隔离 MySQL、Kafka、Nacos、包与控制进程和测试身份。独立模式用本地目录输入，混合模式沿用现有受控只读回环对端，包含断页拒绝与从首页重取。它们仅用于输入和 UI 映射，不代表已接客户目录。两种模式均经 Nginx 向本轮控制服务正式登记，reader 回读精确流和解析版本的八个采集点，viewer 独立回读资产目录、机组和指定修订及摘要的多角色快照。每种模式独占一个物理来源，分别对应下文 local、external 的样本身份。暂未取得两套实机回读。
- 投料前新建两个分区，独立核对集群号、两份 KRaft 主题 ID、控制来源和空水位。只写分区 0 的 [0,50)，分区 1 必须一直为空。producer.json 保留原回调身份和追加时刻，readback.json 由独立 read_committed 消费者读至实际 EOF。capture.json 保留投料前后目录与快照、代理序列、双分区水位和原始发送字节对应字符串、发送/回调/回读观测点。各点为同机 Unix 毫秒和单调纳秒，要求发送 ≤ LogAppendTime ≤ 回调。实机新目录必须有 `captureProtocol=isolated-source-v1`，`--check-wire` 通过 [wire_capture.py](wire_capture.py) 再核计划、两个目录时点和逐笔时钟。旧包仍可按原口径复算，缺隔离层时 captureConsistent 为 false。该值只表示原件之间一致，不能替代独立实机见证。
- 失败保留 failed.json 内的阶段、异常类型、可用的 HTTP 状态及业务码，已完成文件保留原名，未完成材料用 partial- 前缀。目录不复用，不归档令牌、临时卷或异常正文。409 压差计划、499 交接仍按[原命令追查清单](followup.md)待验，[分段代理](segments.md)仍须另测单提交与未知只查。目录断页的受控 503 不能替代分段故障。
- 正式五图通过一次 `with wire_live.shared_source(mode, folder) as shared` 接线。在上下文内用 shared.endpoint、shared.source、shared.registration、shared.plan 和 shared.report 只读这一前缀，按分支隔离游标，三轮不得重新投料。上下文退出即关闭进程并释放临时卷，单跑命令后的报告仅供离线核对。签发者与图清单应在接管前另行冻结，由 `reconcile(read)` 的适配器组合，禁止覆盖原 manifest 或补签旧轮。本轮不接管 Worker，不生成 controls.json，不验证五图、定时器、目标或端到端时钟。

## 给后端的四点原报接口

基于[固定合并](segments.md)的现行原报格式，新增 [four_points.py](four_points.py)。原始输入、手算表和旧证据均不变。每种登记单独使用一个隔离目录 $folder。在 platform 下执行以下离线命令，输出文件必须是新路径。只有第一条使用内置受控材料，其余三条按取证进度分别执行，均不投料。

~~~powershell
$dir='workbench-ui/tests/acceptance/rehearsal'
python -B -X utf8 "$dir/test_four_points.py" -v
python -B -X utf8 "$dir/same_source.py" --encode $folder --output "$folder/plan.json"
python -B -X utf8 "$dir/same_source.py" --check-wire $folder --output "$folder/source-check.json"
python -B -X utf8 "$dir/same_source.py" --evidence $folder --output "$folder/reconciled.json"
~~~

1. **冻结登记及时间锚**。准备 manifest.json 的 mode 和下文完整 source，新增 wireFormat 为 `device-properties-v1`、streamId、streamRevision、groupId、groupRevision、anchorMs、referenceSha256、registrationSha256。授权范围先于投料冻结，不能根据记录数推算末端。referenceSha256 取下表相应模式的旧批摘要。registrationSha256 是 `four_points.registration_digest` 对整个 registration.json 对象按键排序、ASCII 转义、紧凑 JSON 计算的小写十六进制 SHA-256。snapshotDigest 另取快照 ref.contentDigest，保留 sha256: 前缀。核对这些固定值只证明输入之间相符，登记来源、签发和权限另验。
2. **导出 registration.json**。按 [sampling_services.py](../../../../build-support/local-integration/sampling_services.py) 的 assets 登记实件保留 topic、stream、devices，并加入 [v2 多角色快照](../../../../contract-json/src/test/resources/asset-snapshot/v2/snapshot-3.json) 的完整 snapshot、逻辑 unit 为 U01、roles 为四点逻辑名到快照角色名的映射。机组实际编号和修订取 snapshot.ref，P101、P102 各绑定一个不同的登记设备。唯一流及解析修订一致。每泵逐点核对模板、点码、绑定修订、业务点、采集点、设备及 properties 下的实际字段路径。inlet、outlet、temperature、power 均为 FLOAT64，单位依次为 MPa、MPa、℃、kW。不能拿当前单泵或单点登记填补其余字段。
3. **一次编码、一次写入**。`wire_plan(reader(folder))` 返回与 --encode 相同的计划。anchorMs 为样本零点的 13 位 Unix 毫秒。受控例取 2026-12-27 10:00:00 +08:00 即 1798336800000，正式回放另行事先冻结。timestamp 等于 anchorMs 加 sample 秒，atMs 按 at 秒换算。按 actions 原 order 处理，仅 50 条 sample 各写一次 `action["raw"].encode("utf-8")`，禁止重编码或按图重复写入。首条受控本地原报如下。sha256 对每条实际原字节计算，wireSha256 对 50 条原字节按序无分隔拼接计算。v2Sha256 保留旧报逐条摘要。

~~~json
{"deviceId":"D101","timestamp":1798336800000,"properties":{"inlet":0.5,"outlet":1.2,"temp":90.0,"power":60.0}}
~~~

4. **独立取证**。producer.json 的每个确认行保留 order、id、position、sampleDevice、object、deviceId、sampleMs、v2Sha256、sha256，另记实际 offset 和 appendMs。readback.json 每行从独立 read_committed 回读取得 offset、raw、timestampType 为 LogAppendTime、appendMs，保存原 UTF-8 字节对应的字符串。不得从计划补填实收或把采样时刻当追加时刻。两份文件都保留下文的整批 source，读回另带 end。--check-wire 或 `verify_wire(reader(folder))` 按物理顺序核对原字节、解码后的四点、实际追加时钟及稀疏位点，逐条列出 interval 48 和 boundary 2。graphsVerified 和 markersVerified 均为 false。
5. **五图只读同一前缀**。七个非 sample 动作只保留待签发计划，issued 为 false，不投 Kafka。按下文同刻顺序先处理到期动作，再接管新报，保留 75 秒两次不同结果。正式 controls.json 须另取每个动作的原字段和 atMs、issuer、proof、nextOffset，不能用计划中的 issued 或自报 verified 代替凭据。三轮材料按下文填写，Worker 的原报 input 可对应 source-check 的行，必须来自实际接管观察。observedMs 不早于对应追加或控制动作。--evidence 核对凭据引用和前缀，仍返回 markersVerified 为 false。尚未接正式验签、独立取证导出或真实五图运行。

受控登记仅用于检错，见 [test_four_points.py](test_four_points.py) 中 register 和 evidence。两种映射均将 temperature 对应到 temp 角色，U01 对应 G1。下列摘要只适用该锚点和该登记。

| 模式 | 样本设备 → P101、P102 对应的登记设备 | properties 路径末段 | wireSha256 |
| --- | --- | --- | --- |
| local | D1、D2 → D101、D102 | inlet、outlet、temp、power | `1a15c0ce5f8fc202aababfeb8b682b263459fe2adda5502fbfefba64127784c7` |
| external | iot-801、iot-802 → gateway-1、gateway-2 | p_in、p_out、de、kw | `1d2a7b40b19a788404be9d21b067701da3aaf4b3f9caea0ac039c2c69212a0da` |

## 旧 v2 参照复跑

从 `platform` 使用 Python 3.11。新入口只依赖标准库和仓库内的独立参照，不启动任何基础设施。每种登记方式单独一套原件。`--plan` 只输出逻辑分母和控制动作，不生成实绩。最后一条仅在取得新目录后执行，任何文件缺失或冲突均非零退出。

~~~powershell
$dir='workbench-ui/tests/acceptance/rehearsal'
$v='build-support/local-integration/pump-samples/v2'
python -B -X utf8 "$v/reference.py" --case two-minutes
python -B -X utf8 "$dir/same_source.py" --plan local
python -B -X utf8 "$dir/same_source.py" --plan external
python -B -X utf8 "$dir/test_same_source.py" -v
python -B -X utf8 "$dir/same_source.py" --evidence $folder
~~~

[输入](../../../../build-support/local-integration/pump-samples/v2/two-minutes.json)、[计算](../../../../build-support/local-integration/pump-samples/v2/scenarios.py)、[独立参照](../../../../build-support/local-integration/pump-samples/v2/reference.py) 和[手算表](../../../../docs/pump-samples/v2/two-minutes.csv) 保持原版。`same_source.feed` 与 `source.shared` 共用 `reference.replay` 的紧凑 JSON 字节。两个来源各复算 116 行并通过逐列对照，拼接字节 SHA-256 与旧入口原件一致。

| 登记 | 原始逻辑位置 | 批摘要 |
| --- | --- | --- |
| local | registry/pump-lab，分区 0，D1、D2，1 至 50 | `998ffa5eda17402bb343417524cb3b96b9d63066265eaa53827fc6cdef05d01f` |
| external | readonly/factory-a，分区 2，iot-801、iot-802，801 至 850 | `42ef75dec1cb4603b05e8e29c28caab8be2338932fc392abadf4ea279ebb6ada` |

旧入口使用 Kafka 分区 1。逻辑位置、样本号、接管序号、Kafka 绝对位置是四个字段，不能按序号互推。同批指一次写入，原主题冻结后供各轮只读，每轮五个图修订分别消费相同分区的同一批字节。两个登记模式的结果等价，不能互用物理证据。

## 独立分母和终点

| 图 | 按参照核对的接管与结果 | 本次受控终点 |
| --- | --- | --- |
| PRESSURE | [0,120) 每泵 24 报，同报入口 0.50、出口 1.20 MPa，只触发一次，按采样号核对同值 0.70 | 48 次 |
| REALTIME | s1 等待，s2 齐备 90 ℃，75 秒 s31 为 84.50 ℃、s32 为 79.00 ℃，135 秒失效为 UNKNOWN | 按每次有效结果发布的受控约定共 47 次。等待和失效不充交付 |
| WINDOW | 前值保持至下次采样、15 秒失效或窗末。逐泵核对覆盖分段和 [0,60)、[60,120) 均温，再对两泵等权 | U01 两次 90.00、81.75 ℃。四条泵级依据单列 |
| ALARM | 另核逐次实时判断，含 s31 过渡。严格大于 85 持续 60 秒，至多 80 持续 30 秒。60 秒触发、105 秒同一实例恢复，触发与恢复各 1、期末 0 | 两次转换。候选、判断和统计不重复计交付 |
| ENERGY | `energy.integrate` 对各泵 60 kW 有效区间积分，除以 3600，按泵和分钟分键 | 四次各 1.00 kWh，合计 4 kWh |

s49、s50 在 120 秒单列 boundary，五图都须看到其原位置，不能归入前窗或增加区间即时发布。各图只核与其相关的控制动作。60 秒按 order 25 至 29 依次为进度、计量覆盖、定时器、s25、s26。105 秒先定时器再 s43、s44。120 秒先进度和覆盖，再 s49、s50。135 秒执行失效。窗口进度、计量覆盖、定时器、失效分别按种类、签发者、凭据号和原始前缀核对。不能拿空读、墙钟或期末数补签。

## 离线材料接口

以下为测试侧规范化格式，尚无正式导出器。可从 `same_source.reconcile(read)` 接入按名称只读原件的适配器，或由 `verify(folder)` 读以下 UTF-8 JSON 文件。代码样例见 [test_same_source.py](test_same_source.py) 的内存夹具。该夹具只用于检错，不能作为实测材料。

- `manifest.json` 在投料前冻结 mode、source、issuers 和 graphs。source 含 spaceId、clusterId、topic、topicId、sourceInstanceId、partition、batch、parserRevision、snapshotDigest、startOffset、endOffsetExclusive。sourceKey 由 `scope_key` 对规范 JSON 取 SHA-256。graphs 以表中五个图名索引 graphId、graphRevision、version、planFingerprint、endpoint、bindingRevision。各图标识和接收账命名空间独立，同号修订不等于同图。
- `producer.json`、`readback.json`、`controls.json` 各带完整 source 和有序 rows。生产确认逐条给出 order、id、逻辑 position、实际 offset 和 sha256。独立读回声明 isolation 为 read_committed、end 为授权末端，每行保存 offset 与未重编码的原报字符串 raw。允许真实位点稀疏。每个控制动作保留冻结字段，加 issuer、proof 摘要和 nextOffset。进度与覆盖分别按已接管前缀签发。
- `solo`、`joint`、`restart` 三个目录各有 `workers.json` 和 `targets.json`，按五个图名索引。scope 含图清单字段、sourceKey、branch、phase、runId。每图每轮一个运行，恢复不换运行号。同机 observedMs 必须证明独跑及三轮各自分离，包含边界和失效动作。共跑还要求五图接管区间原报的时段有交集，不能用空闲会话伪造重叠。
- Worker 的 epochs 逐代记录 instance、epoch、resume 和 commits。每项提交含接管头摘要 head、observedMs、input 和该动作产生的手算表同列 rows。原报 input 是生产行加 sourceKey、action、at、bucket。控制 input 是控制行加 sourceKey。正常首代 resume 为空。恢复轮要求不同实例、更高代次，resume 包含原 head、nextOffset、同位置 replay、未变的 afterReplay、空 outputs。随后继续接管剩余区间。受控重启选在 s31 与 s32 之间。
- Worker 的 sends 和独立接收端 applied 分开导出，每项包含 effect、attempt、payloadSha256 和完整规范化 row。保留原始重数，按对象和业务键核顺序。这里只核双方声明的载荷摘要和规范化值，真实目标原文及查证时序仍须另取。证据一致也只返回 offlineConsistent，并列出未验项。

## 正式接线缺口

以 `build-support/local-integration` 现有脚本为定位入口。当前 `source.shared` 的 v2 报文包含逻辑 position、fields 和秒级相对时间，现役正式包读取 deviceId、timestamp 和 properties。上述适配扩展了 `checked_feed`，但仍需实机导出同一流修订、解析修订、U01 和 P101/P102 的绑定与四点单位，及一次实际写入和独立读回。

| 入口与现有正式包 | 仍需的接线和证据 |
| --- | --- |
| `sampling_services.py` 的 asset-input、same-asset、field-arithmetic、result-output | inlet/outlet 同泵整报映射、双成员、同一来源快照、逐笔目标回执和独立点订阅。现有压差短样本只有单泵 |
| 同脚本的 asset-input、relation-group、set-statistics、result-output | temperature 与现用 temp 对齐，逐次替换和过期回调，独立实时输出。不能丢弃同秒中间态 |
| `window_services.py` 的 window-reading、window-statistics、same-window | 原 de/nde 绑定改接同一轴温，补每泵完整进度、覆盖分段和机组等权输出。现有 TIMELY 及审计终点不足 |
| `alarm_services.py` 的 group-temperature-snapshot、named-condition、sustained-alarm、alarm-event-mapping、event-count | 现有标记先收齐同刻再承诺含该时刻的进度。此处定时器先于同秒新报，需要经授权的排他边界或等价顺序证明、每次有效判断、原告警实例与独立事件终点 |
| `meter_services.py` 的 gewu-counter-source、gewu-meter-delta、gewu-interval-report | 现有 reading 为累计表底。另需 power 的 kW 输入、保持积分、失效与缺样处理、逐泵覆盖凭据、分钟结算及独立电量终点。不能从全天班差分折算 |

另需签发权限与有效期、持久化接管头及旧代次拒写、目标原尝试和独立原件，以及事件时刻、实际接管、提交、发起、生效区间、确认和时钟校准。观察时段重叠不能证明生产并发开销。此次没有运行构建、服务、Kafka、浏览器或负荷，真实恢复、截止、积压年龄与 P99 未验。

## 轻量验证记录

固定后端合并后，四点适配 5 项、分段 21 项、同源 7 项、旧预演 6 项、追查 11 项和 v2 16 项共 66 项通过。包含缺映射、登记变化、错误单位、重复投料、错序、同值换报、追加时刻冲突、伪控制结论和未知段查证反例。两种登记各复算 116 行，旧归档和 Ruff 检查通过。没有启动构建、浏览器、服务、Kafka 或负载，也没有执行实机计时。

### 首轮 v2 离线记录

两模式受控材料均通过三轮核账。7 项新测试覆盖独立投料、串行拼接、同刻错序、缺失或重复原报、错误摘要和前缀、边界混入、等值错泵、重启错头或重发、独立目标漏记。另通过 16 项 v2 参照、6 项旧预演、11 项追查及 18 项分段测试，合计 58 项。旧十格归档复算和 Ruff 检查通过。
