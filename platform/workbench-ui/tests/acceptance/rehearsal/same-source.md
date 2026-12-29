# 两分钟五图同源核账

从 `af527fbfad3bb6204cc35fb805f9e61cf7e50d83` 接续。当前可验证冻结参照、离线核账和错误检出。**未取得五图真实共源运行、恢复或独立目标收据**。旧 [入口校准](../../review/rehearsal/source/) 仅保留主题、整批摘要和数量，Worker 和目标为空。旧五图各自投料的报告也不能拼接交付。

## 复跑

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

以 `build-support/local-integration` 现有脚本为定位入口。当前 `source.shared` 的 v2 报文包含逻辑 position、fields 和秒级相对时间，现役正式包读取 deviceId、timestamp 和 properties。需要冻结同一流修订、解析修订、U01 和 P101/P102 的绑定与四点单位。若采用正式信封，需扩展 `checked_feed` 对真实字节先验摘要、再按登记映射解码，保留两侧身份和时间锚。不能给每图各造一份 Kafka 原报。

| 入口与现有正式包 | 仍需的接线和证据 |
| --- | --- |
| `sampling_services.py` 的 asset-input、same-asset、field-arithmetic、result-output | inlet/outlet 同泵整报映射、双成员、同一来源快照、逐笔目标回执和独立点订阅。现有压差短样本只有单泵 |
| 同脚本的 asset-input、relation-group、set-statistics、result-output | temperature 与现用 temp 对齐，逐次替换和过期回调，独立实时输出。不能丢弃同秒中间态 |
| `window_services.py` 的 window-reading、window-statistics、same-window | 原 de/nde 绑定改接同一轴温，补每泵完整进度、覆盖分段和机组等权输出。现有 TIMELY 及审计终点不足 |
| `alarm_services.py` 的 group-temperature-snapshot、named-condition、sustained-alarm、alarm-event-mapping、event-count | 现有标记先收齐同刻再承诺含该时刻的进度。此处定时器先于同秒新报，需要经授权的排他边界或等价顺序证明、每次有效判断、原告警实例与独立事件终点 |
| `meter_services.py` 的 gewu-counter-source、gewu-meter-delta、gewu-interval-report | 现有 reading 为累计表底。另需 power 的 kW 输入、保持积分、失效与缺样处理、逐泵覆盖凭据、分钟结算及独立电量终点。不能从全天班差分折算 |

另需签发权限与有效期、持久化接管头及旧代次拒写、目标原尝试和独立原件，以及事件时刻、实际接管、提交、发起、生效区间、确认和时钟校准。观察时段重叠不能证明生产并发开销。此次没有运行构建、服务、Kafka、浏览器或负荷，真实恢复、截止、积压年龄与 P99 未验。

## 本轮轻量验证

两模式受控材料均通过三轮核账。7 项新测试覆盖独立投料、串行拼接、同刻错序、缺失或重复原报、错误摘要和前缀、边界混入、等值错泵、重启错头或重发、独立目标漏记。另通过 16 项 v2 参照、6 项旧预演、11 项追查及 18 项分段测试，合计 58 项。旧十格归档复算和 Ruff 检查通过。
