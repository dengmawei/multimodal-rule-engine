# 压差与实时均温的固定会话分段接管

## 调用方式

按 [正式采样发布与固定会话](../../../../../docs/managed-services/README.md) 准备受信包、固定 Worker、原运行发布和启动，回查原 START 和 runtime-plan。保留原有 grants、sampling-enabled、channel-enabled、读样本权限和独立交付租约。按真实 operationId 在 Nacos 的 `gewu.managed-runs.sampling-channels` 数组批准该运行。

- 保留 Storage 原字段。仅压差、实时均温的独立批准行增加数字 `endOffsetExclusive`，大于 `startOffset`。这是源分区允许接管的右开边界。每次仍只拉至多 `maxRecords` 条，范围 1 至 32。未指定终点仍使用原一次性 `/channel`。窗口、告警、计量沿用各自原审批。
- 以原操作者发 `POST /api/control/spaces/{space}/rules/stage-planner-v1/managed-runs/{operationId}/commands/prepare`，回查同号 GET 的 START 及原点。新入口在同一 managed-runs 资源下，空请求体、无查询参数，沿用原 Authorization 和 application/json。
- 从 `POST /channel/segments/1` 开始。每段只发一次 POST，`GET /channel/segments/1` 只查当前段。先归档再按序进入下一段，过期段、跳段、未结算的前段和越界推进均不允许。响应未知只查同号 GET。若已有派发而控制侧未收到回执，GET 和重复 POST 都仅走内部受鉴权的 /runtime/completed，复核原命令、计算和交付写权。原派发未到、执行中或失败均无可签收原件，返回 CHANNEL_RESULT_UNKNOWN，不能用新段或新运行掩盖未知。首次尚未派发的 GET 返回 CHANNEL_NOT_OBSERVED。网关不要自动重试。保留原 Worker RPC 期限。
- `nextOffset` 是持久接管的绝对下一位点。空读可能不动，不能当成 EOF。稀疏 Kafka 位点不能从条数推断。上界要选真实末笔 offset 加一。若未出现获批末笔，留在原进度等待，不能伪造水位。空轮或未知需退避。阶段头、交付状态累计，`effects`、`values`、`subscribed` 仅含当段增量。
- `unresolved > 0` 时下一段只排空。原未知先 GET 同一效果和尝试，未查清就保留积压。其余待发责任仍按原键顺序交付。到达终点且无未决才完成。按原受管 REVOKE 协议停领，已发生的外部效果需继续按原件核账。
- 每段重验操作者、父运行、原修订、存储审批和固定槽。控制端重新签发交付代次，Worker 隔离旧 Kafka 事务，逐日志恢复已提交前缀，核对计算头、状态原文、入口头、交付锚点及订阅游标。计算许可仍属同一受管分区，每次提交或外发均需实时回查。原槽不存在、日志损坏或上次写结果不明会拒绝继续。这里验证同一进程会话内关日志重开，未实现跨进程重新签发、无限运行或异常半段自动补齐。重放成本随历史增长，资源和调用期限仍然生效。

## 代理和工作台复测接线

先按下节从 platform 构建。自包含后端复跑入口是 `& $env:PYTHON -B -X utf8 "$dir/verify.py" PRESSURE target/fresh-pressure.json`，均温换 REALTIME 和新文件名。它自动跑完并关闭，不能把已关闭的运行号当作可供浏览器接续的会话。

由代理侧自己发请求时，沿用 [代理联验](../../../../../workbench-ui/tests/acceptance/proxy-review/joint.md) 的回环限制、HTTPS、鉴权和工作台启动方式。在同一隔离探针进程复用本目录 verify.py 的 Lab 和 exercise 中到 `except Prepared` 为止的启动流程。该点已按正式 API 签收，env.api 是本轮控制端回环端口，env.facts["approval"] 中的 spaceId 和 runId 分别对应空间和 operationId。身份只经原受控登录或临时通道传递，禁止将 env.tokens、私有文件或内部接口转发到公共页面。把后续正向 /channel/segments 请求交给代理端唯一驱动，不要另启本脚本与它竞争。

1. 代理下访问原 managed-runs 资源及 /commands/prepare，核准 actor、START、version 和计划指纹，再发首段空轮。禁止网关重试、请求体和游标参数。
2. 按相同故障场景时由隔离夹具调用 `source(env, storage["sourceTopic"])`，第 2 段后才创建 env.root / "A" / "lookup-resumed" 标记让独立目标恢复 GET。该标记只控制回环目标，不传给服务。
3. 每段 POST 后 GET 同号，按 `GET /api/control/spaces/{space}/runs/{operationId}/progress` 核对 source.lanes、compute 和 targets。原始证据由本机 capture 读取，不向页面开放。终点无未决再撤权，查原命令后由夹具正常关闭子进程。联验需独立标注代理超时、证书、浏览器及身份来源，本目录的成功结果只涵盖服务直连。

## 后续同源多图

共同输入可用同一物理来源实例（集群、topic ID、解析声明）、分区、起止位点、原文摘要和追加时间对账。每图各走自己的授权，提交自己的 operationId、计划指纹、日志 topic/ID、订阅方和段号。独立控制进度和背压，不能拿 A 图的许可、查证或下一位点推进 B 图。冻结资产必须能解释共同原报。相同授权域和相同 Cursor 才可使用已有 `SharedKafkaReader.pollGroup`，不同运行不能借此合并写权。本次两图独立投料，未验证一次读取跨图扇出。

## 本机复跑

从 platform 运行。沿用 [隔离环境](../../../../../docs/local-integration/README.md) 工具及 Python 依赖，设置 MYSQLD、GEWU_JOURNAL_KAFKA_LIBS、NACOS_JAR、MINIO_EXE、LOOPBACK_JAR 和 PYTHON。LOOPBACK_JAR 使用 [代理联验](../../../../../workbench-ui/tests/acceptance/proxy-review/joint.md) 的回环代理。环境只接受本地工具，临时进程、空库、随机端口、临时身份和主题均由脚本创建。串行执行，失败保留报告，用全新名字复跑。

~~~powershell
$env:MAVEN_OPTS='-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
mvn.cmd -o -B -ntp verify
mvn.cmd -o -B -ntp -pl operator-examples/member-aggregation,operator-examples/field-calculation -am '-Pfield-pipeline,member-pipeline' test '-Dtest=SamplingChannelTest,ArchiveTest,MemberPipelineIT,FieldPipelineIT' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl operator-examples/group-temperature -am test '-Dtest=PackageArchivesTest' '-Dsurefire.failIfNoSpecifiedTests=false'
& $env:PYTHON -B -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -o -B -ntp -pl worker-service -am test '-Dtest=RuntimeSamplingGraphKafkaIT#segmentedChannel' '-Dsurefire.failIfNoSpecifiedTests=false'
Remove-Item Env:JAVA_TOOL_OPTIONS
$dir='control-service/src/test/scenarios/runtime-segments'
foreach ($case in 'PRESSURE','REALTIME') {
  $file="target/$case-$([guid]::NewGuid())"
  & $env:PYTHON -B -X utf8 "$dir/verify.py" $case "$file.json"
  if ($LASTEXITCODE) { throw "保留 $file.json" }
  & $env:PYTHON -B -X utf8 "$dir/audit.py" "$file.json" "$file.jsonl"
  if ($LASTEXITCODE) { throw "核账失败 $file" }
  & $env:PYTHON -B -X utf8 "$dir/test_audit.py" "$file.json" -v
  if ($LASTEXITCODE) { throw "负例失败 $file" }
}
~~~

## 取证口径

`verify.py` 借用现有 sampling_services 发布夹具及 Nacos 回环限制，按正式鉴权和准备执行到原签收后切入分段探针。每轮仅改夹具生成的授权区间，未替换服务返回。先在空源签收一轮，每段最多 17 条，再向单分区逐条写入 67 条及 1 条越界哨兵，写入前由独立公式确定分母。段号 1 至 6 的预期下一位点分别是 0、17、17、34、51、67。第 3 段只排空。按实际采样时钟生成新原报，Kafka 使用 LogAppendTime，逐条读至 EOF 并比对原文。压差按出减进，实时均温按两个成员最新值齐备后每报更新，第二个成员到达前没有输出。只在本组摄入时间间隔符合原有效期的样本上适用此参考值。

本机 `target/<名称>.json` 保存隔离服务报告，含独立预期、源分区原文、追加时间、准备收据、各段回查和独立接收端 PUT / GET 日志。相邻的 `.private.json` 包含控制授权范围内 Kafka 原始事务记录、受保护的输入正文、接收端效果文件及文件时间，仅用于离线核验。不要将其加入版本库、复制到 UI 或用于跨运行恢复。目标 A 是独立回环 Java 进程，先持久化第一笔效果再丢响应，首次回查返回 503，第二次按同一尝试取证。独立复算接收端收据 ID 与交付确认逐笔比对。点流 dp 以独立订阅接管值和日志确认为准。

`audit.py` 按 read_committed 原帧、输入摘要和上游引用核账。摘录每行是 [类别, 数据]。ID 仅对应一次性隔离环境，不包含写者许可和认证材料。时间单位为 Unix 毫秒，耗时另标纳秒。

| 类别 | 数据顺序 |
| --- | --- |
| source | 源位点、原报时间、Kafka 首次追加时间、原报字节摘要，含末尾哨兵 |
| ingress | 源位点、实际接管时刻、入口日志分区、物理偏移、Kafka 记录时间 |
| ranges | 各段起始位点、下一位点、Worker 开始时刻、观察时刻、未决数，另见 empty 空轮和 requests 段请求摘要 |
| frames | 阶段、提交序号、追溯到的源位点、本帧摘要、上游帧摘要、结果键数组、日志分区、偏移、记录时间。逻辑分区为 p0，结果键为空代表未产出 |
| delivery | 源位点、目标、绑定修订、结果键、输出 ID、载荷摘要、效果、原尝试、确认收据、Worker 确认时刻、交付日志分区、预留与确认物理位点、两条 Kafka 记录时间 |
| progress | 逐段来源位置和各目标累计状态。unknown 与 inFlight 不单独加到 backlog |
| lookups | 同一尝试的两次查证，按原顺序记录耗时和当次确认数 |
| http | 直接在 HTTP 请求处记录方法、段号、意图、单调纳秒起止、实际状态和脱敏业务码。advance 是首次派发，lookup 是未知查证，readback 是成功回读，negative 为有意拒绝。仅含通道请求 |
| heads | 各数据段和只排空段的阶段头映射，值为提交序号、阶段下一位置、末帧摘要 |
| operations | 段号、目标、操作、效果、尝试、耗时纳秒、当次确认数 |
| receiver | 来源位置、A 接收端效果、与 PUT 对上的尝试、接收端载荷摘要、独立计算收据、取值、效果文件修改时间纳秒 |
| subscribed | 来源位置、订阅事件、值、订阅日志分区、偏移、时间、dp 效果、点生产日志分区、偏移、时间 |
| timings | 段号、Worker 分解、控制端分解、探针请求。字段 Us 以微秒计。包含首个空轮 |
| unknown | 控制端 503 的原段号、查证标志、重验和 Worker RPC 耗时 |

按同号对照 timings。prepareUs、executeUs、deliveryAndReadbackUs 合计是泵内绑定开始至收尾计量的时间。replayUs 含开日志时重放，prefixUs、fenceUs 是其中子项。controlUs 是回调总耗时，含在泵内，不能再相加。准备和执行分别有 Calls、ControlUs，剩余回调属于交付及回读。check、register、settle、latest、original、delivery 的 Calls 与 Us 按协议操作分类。固定槽整段校验发生在泵外。控制侧 revalidateUs、ownershipUs 在 60 秒 Worker RPC 前，workerUs 还含远端排队、校验、关账和传输。若 lookup 为 1，成功行记录的是补查 RPC，首发失败的耗时看 unknown，不能混算。探针 elapsedNs 还含控制端收据核验及未知后查证。

Kafka 日志的记录时间不能当作事务决定时刻。未采到逐笔 HTTP 发起、观察及目标原子生效时间，接收端文件修改时间仅作旁证。没有代理、浏览器、跨机或小时容量结论。

## 原字节重投对照

留存首次运行的本机报告，仅取同图的 source 字段重投，不沿用原授权、运行号、消息追加时间或写者信息。在同一工作区用待比较 Worker 构建替换包，先核实基线与重投的精确算子包相同。下面以压差为例，均温将 PRESSURE 改为 REALTIME，并指定其自己的基线与新文件名。若用本次入库的脚本重建基线，先在 bcbec26c 构建并运行该版本的 verify.py。该版本已具备真实 HTTP 记录。只用新版本的 verify.py 运行重投轮。先结束一轮并保留报告，再执行下一轮。

~~~powershell
$dir='control-service/src/test/scenarios/runtime-segments'
$before='target/pressure6.json'
$after='target/pressure8.json'
& $env:PYTHON -B -X utf8 "$dir/verify.py" PRESSURE $after --replay $before
if ($LASTEXITCODE) { throw "保留失败 $after" }
& $env:PYTHON -B -X utf8 "$dir/audit.py" $after "$after.jsonl"
if ($LASTEXITCODE) { throw "核账失败 $after" }
& $env:PYTHON -B -X utf8 "$dir/test_audit.py" $after -v
if ($LASTEXITCODE) { throw "负例失败 $after" }
& $env:PYTHON -B -X utf8 "$dir/compare.py" $before $after
if ($LASTEXITCODE) { throw "对照失败 $after" }
~~~

compare.py 从两轮私有原件核对来源字节摘要、事件时间、追加时间、接管时间、各阶段产出顺序、各目标逐笔来源顺序及写入和交付回调数。入口时间来自 BranchTimeline 的 SAMPLE 读取。点事件按 sampleTime、effectiveAt 和 expiresAt 验证，历史订阅值与当前有效值分开解释。重投的旧样本不能作为实时新鲜度样本。

专项从 platform 串行运行，所需精确包和环境同前。

~~~powershell
mvn.cmd -o -B -ntp -pl worker-service,control-service -am package '-Dtest=ManagedStartDispatchTest,RuntimeSamplingGraphKafkaIT#segmentedChannel,SamplingChannelTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl worker-service -am package '-Dtest=RuntimeJournalReadIT,RuntimeSamplingGraphKafkaIT,RuntimeAccessIT,PointSubscriptionTest,TargetDeliveryTest' '-Dsurefire.failIfNoSpecifiedTests=false'
~~~

## 后续常驻固定会话的边界

以下是待实现方案。本次接口仍是一段一请求，持久进度由已核账的原日志决定。

1. 由原控制签发和固定槽持有当前运行、计划指纹、分区和资源预算。完成日志隔离、恢复、持久头和写权校验后才报告可领数据。正常在线验证应在就绪后再按真实时钟发数，单列空闲唤醒、首次进件和已积压排空。
2. 同一合法持有期内让图、算子、Kafka 客户端和订阅驻留。轮询每次仍按批准条数、位点、时间和内存额度有界，逐次核验实时授权、计划与分区归属，不把长期持有资源当作授权缓存。换代或写入结果不明时先隔离，按原日志和原意向恢复。当前 deliveryEpoch、辅助许可及其绑定随段变化，常驻前必须明确长期持有期和短次请求各自边界，禁止直接把现有写者跨段沿用。
3. 每个已提交原帧按独立目标的扫描游标登记责任，交付在独立有界执行池按目标和键保序，逐笔查证外发权。提交后只唤醒交付，扫描和恢复以持久日志为准，无需等全段结束。未知只查原尝试，目标积压或在途达到额度即反压相关计算及入口。订阅独立推进，不能用生产成功替代订阅确认。
4. 撤权事务先落定并停领，拒绝后续接管、登记、事务提交和外发。外部已发生或响应不明的效果保留原件，需另获查证权限。在途持有者退出后才释放资源。控制端独立回查原段，分别展示源位置、计算前沿、待发、未知和确认。新鲜度按业务时钟和到期责任单列。
