# 压差与实时均温常驻会话联验

2026-12-29，按原分支 c7c0b2c4 接续。既有[分段报告](../runtime-segments/README.md)只证明相应历史轮次。下列常驻专项正常和故障分开运行，拒发或未生效均保留原分母与失败。

## 控制端接线

1. 沿用原受管运行的发布、固定槽、精确包、签发、读样本权限和身份校验。在 Nacos 的 `gewu.managed-runs.sampling-channels` 原审批行显式增加 `"resident":true` 和 `"endOffsetExclusive":67`。此处示例起点为 0，实际终点应是获批物理末条 offset 加一。每运行独占日志和订阅身份。原单次与分段请求均不需要增加字段，常驻运行拒绝两种旧入口。
2. Worker 仍要开启原 runtime 和 channel。Nacos 的 `gewu.worker-runtime.resident-threads` 默认 0，单组需计算一条和每个独立目标一条。压差至少 3，均温至少 2。同时运行按组累加，原 slots、包、存储与状态预算另算。准入失败返回 WORKER_RUNTIME_CAPACITY，固定命令槽保留原拒绝，不能靠 GET 或重放重新准入。落在派发前后的真实失联可能只能查到 503，不得补发。
3. 在 `/api/control/spaces/{space}/rules/stage-planner-v1/managed-runs/{operationId}` 下，原操作者先复核 GET `/commands/prepare` 的 START、计划和原点。空 POST `/channel/resident` 一次，GET 同路径只读。继续使用原鉴权头、application/json、无查询参数。禁止代理自动重试。未派发时 GET 返回 CHANNEL_NOT_OBSERVED。失联后仅 GET 原运行，核对 request、generation 和 phase，未决不得换号继续。
4. STARTING 不是供数许可。首次 READY 必须核对原始 nextOffset、各阶段原头和 dp 独立订阅切点。本专项还等待 emptyPolls 大于零。保留 readyAt 与 observed，二者分别是 Worker 就绪与快照时刻。nextOffset 来自入口持久游标，不能从阶段帧数推算。targets 按目标和版本列出积压条数、字节、在途、当前执行、未知、确认、最老排队时间和反压。backlog 含在途，active 和 unknown 划分在途。oldestMillis 按本代队列登记的单调时钟计，重开会重建，端到端年龄须回查原始追加时间。
5. 一次只读一条。每目标在 maxRecords 处阻止新原报进入，另沿用 128 项和 1 MiB 硬上限。独立目标只能领取已提交责任，未知只查原尝试。到达上界不再读，DRAINING 等待已接管计算、目标及 dp 独立订阅和末值到期。COMPLETED 需要停稳、核对原头与各目标责任并成功关日志。FAILED 不给续领凭据。GET 状态不会推进计算，旧 `/progress` 的分段摘要不作为常驻验收依据。
6. 空 POST `/channel/resident/quiesce/1` 停第一代，等 GET 为 STOPPED 并核实原入口、各提交头、无活动投递和在途原尝试。启动时早停可没有 readyAt。空 POST `/channel/resident/reopen/1` 接续第一代，GET 核对 generation 为 2，真实进度不得回退。操作参数均指原代，独立于写权 epoch。旧代迟到不得影响新代，跨身份拒绝。真实 REVOKE 使用原受管命令，INTERRUPTED 后不能通过 reopen 或 MOVE 复活。父槽回收先禁领，工作线程未退出或资源关账失败仍占额，等待原命令回收重试。

## 本机隔离复跑

只用已授权回环工具和新建 target 路径。从 platform 运行，依赖与包准备同[分段版](../runtime-segments/README.md#本机复跑)。设置 MYSQLD、GEWU_JOURNAL_KAFKA_LIBS、NACOS_JAR、MINIO_EXE、LOOPBACK_JAR 和 PYTHON。先按分段版执行全量 Maven verify 与精确包生成，再执行下面专项。每次只启动一轮，检查每个退出码，失败时保留原名和差额。

~~~powershell
mvn.cmd -o -B -ntp -pl worker-service,control-service -am test '-Dtest=SamplingChannelTest,ManagedStartDispatchTest,ResidentPoolTest,PointSubscriptionTest,RuntimeSamplingGraphKafkaIT#residentChannel+revokedResidentStopsIntakeBeforeRelease+segmentedChannel+serviceChannel' '-Dsurefire.failIfNoSpecifiedTests=false'
if ($LASTEXITCODE) { throw '保留专项失败' }
$dir='control-service/src/test/scenarios/runtime-resident'
foreach ($mode in 'normal','fault') {
  foreach ($case in 'PRESSURE','REALTIME') {
    $file="target/resident-$case-$mode-$([guid]::NewGuid()).json"
    & $env:PYTHON -B -X utf8 "$dir/resident.py" $case $file --mode $mode
    if ($LASTEXITCODE) { throw "保留现场 $file" }
    & $env:PYTHON -B -X utf8 "$dir/audit_resident.py" $file
    if ($LASTEXITCODE) { throw "保留核账差异 $file" }
  }
}
~~~

入口复用原隔离发布、回环 Nacos、控制端鉴权、Kafka、精确包、固定 Worker 和 Java 接收夹具。normal 将原接收夹具的丢回复序号设为 0。fault 单列第一笔 HTTP 已生效丢回复、临时阻断 GET、另一目标前移、反压、停领及重开。仅接收夹具读取 lookup-resumed 文件。验证身份、签发、目标绑定和旧入口拒绝路径不走测试开关。另有 KafkaIT 以夹具控制许可，覆盖活动中撤权、换身份拒绝及释放。均温仅有 A/7，不宣称双目标隔离。

代理方可从同目录导入 resident.py，沿用 main 的场景和工具配置。调用 `prepare(env, mode)` 后自行通过代理做唯一控制驱动，env.api 是控制端回环端口。只有原代首次就绪且至少一次空读后才从独立生产线程调用 `feed(env, ready)`。用 `ReceiverWatch(env.root / "A", env.facts)` 覆盖供数与排空。正常入口自动关闭环境，不能在其退出后再接续。不得转发 env.tokens、私有日志或内部核账 RPC。当前脚本只验证服务直连。

## 逐笔证据和差额

离线核验先交叉检查签发时的 origins 和当前单分区计划。计算、交付每写者占两个分区，已批准点订阅时另占生产和订阅各一分区，随后才是入口。五阶段压差的点、订阅、入口依次是 10、11、12。四阶段均温入口为 8，开启有效性时钟时另占 9。原头和后续记录均按此布局核查。

仅常驻点目标支持 `resident-point-late-v1` 未生效原件。原绑定已提交到期 TIMER，后到样本时间晚于上个样本且早于该 TIMER 的业务截止，样本自身也已到期时，单独保留原尝试、原点正文和判定毫秒。原点日志仍按绑定复核写权，重开逐字重验正文及原尝试。此记录不写最新值、不增加点事件或新的到期责任。目标返回 `NOT_APPLIED`，原责任未结且继续占额，该代停领失败，不能重发或无限查证。旧空记录、重复更新异文和无法证明的迟到仍拒绝。HTTP 和原分段入口不采用此逻辑。

核账文件中 `gaps` 逐目标列出总数、确认、已接管未结及未接管，`expiredNotApplied` 是已接管未结的位点子集。单笔详情在 `rows[].expiredOriginal`。即使保留到期历史也不能计作点生效。单个 Worker 调度线程仅在结束时记录 `resident-cost`，计算和各独立目标的时间会重叠。每轮 `planningTimings` 按日志原时刻保留节点复核、原图与扩图耗时及签发重验分解，须按 at 排序；只把节点和阶段齐全并有对应 planning 结果的组列作完整对照。

- 报告 JSON 留服务与包摘要、审批、原命令、正反向调用边界、状态采样、供数计划、独立预期、来源回读、文件首次可见区间和 Worker 日志。原始 Kafka 分区、offset、正文、输入归档和外部接收文件另在同名 .private.json。只存本机 target，不入库。按 request 摘要关联运行、原代和审批来源，再用 sourcePartition、stage、partition、target、revision、seq 关联。多运行时须先按 request 过滤。
- 首次空读后冻结时基，按计划独立送入 67 笔及一笔界外哨兵，不等目标或前一笔回执。均温双泵同一采样时刻保持原定顺序，首笔等待，末笔单独触发。这是定位用小样本，未覆盖两分钟分档、五图同源或容量要求。不得重投旧报冒充新鲜输入。
- .ledger.json 按原采样时间、真实 Kafka LogAppendTime、入口 takenAtMillis、计算提交调用区间、HTTP sendAsync 调用区间、独立目录观察区间和日志 confirmedAtMillis 分开。目录检查的上下界不是精确落盘时刻，点效果另列真实生产分区和位点。计算区间包含核权和结算。按最后必要输入首次追加到确认，分目标报告最近秩 P99 和一秒内比例。缺确认保留在分母，P99 不足时为空。失败轮只能排障，不能用已回读的子集代替有效分母。
- dp 的首次切点来自独立订阅 initial.at、startAfter。当前有效性取消费者已确认位置对应的 PointEvent 和实际读时刻，必须在 effectiveAt 至 expiresAt 的左闭右开区间。末值到期须同时看到生产日志 TIMER、订阅分区连续推进、原样本与 EXPIRED 空值，不能增加业务目标效果。监测器观察时钟和原切点 MISSING 均不能证明当前有效。故障轮积压可能使样本到期，按原判定保留差额。
- 不可由本轮结算的事项包括均温无输入到期 UNKNOWN、跨进程换身份接续、服务重启后控制派发索引恢复、同源多图并发及代理回归。尚未执行各项动态验证。

## 首版 ab0bfcde 的阻塞边界

均温原图只发 A/7 HTTP。冻结成员年龄来自 relation.group 的 ageMs 和成员 SAMPLE 时间。MemberPlan.status 在新事件时间检查，SamplingKernel 对非 SINK 只接收 INPUT。空闲时没有能独立读回的失效动作。下一步在正式及时分支用已提交成员贡献、冻结名册与 ageMs 登记可恢复截止。以运行、计划版本、来源身份及分区、成员、原报位点和贡献版本区分动作，按原提交前缀重建。用真实时钟唤醒，提交前重新核权、核原头和当前贡献，刷新必须覆盖旧截止。同刻接替应先核实该时刻已提交的替代贡献，未证明交接顺序时保留未决。缺员保留全名册分母。原末报第 120 秒后第 135 秒只产生一条 expiry UNKNOWN，不能补发业务、撤回已确认 HTTP、伪造输入、添加点订阅或改算子包。

独立 read_validity 需按受控运行和授权范围回读已提交的有效性事件，携带计划修订、冻结成员摘要、物理来源实例及分区、原位点和采样时刻、事件有效截止、真实唤醒及提交时钟、消费与计算前沿、原动作引用和观察位置。验证提前、恰到、刷新、同刻替代、缺员、重开、未知及撤权。此接口与空闲唤醒尚未接通，不能用 dp 订阅、HTTP 历史值或 observed 代替。

同身份重开依赖原固定槽的 Checkpoint、独立入口头、交付链锚点、订阅进度和真实归档。跨进程要在旧代停止并完成隔离后，逐分区确认新归属与新许可，核对每个权威原意向、持久头和归档，逐目标签发独立交付租约并衔接原未知尝试，再恢复订阅切点和入口前沿。TransferChecks 的一次 MOVE 只迁一个分区，仍缺整组切换及新进程接管证明。禁止借旧许可或以身份漂移拒绝代替恢复通过。

## 可选的正式均温有效时间

保留 ab0bfcdeaf201c4690f2f98752e62d281c118f1e 作独立对照。6278ce37 单独修正隔离供数双钟。22f3ef4a 加入可选有效性日志，8749efcb 修正补到历史贡献的边界。以下为源码接线说明，动态验证须另行放行。

- 在同一条 Nacos 运行审批中增加 `validitySourceKey`。默认省略，保留原请求字节，拒绝专用查询。由受信宿主核对登记原件、物理 topicId、分区、获批起止、解析版本、目录修订与快照后对完整冻结 source 按 `same_source.scope_key` 计算 64 位小写 SHA-256。仅由审批配置传递，调用方没有覆盖字段。值只关联清单，真实目录和范围须另行查证。本地双点清单与代理四点清单不可互换。
- 只接受常驻单物理分区的 temp、关系集合、均温、HTTP EVERY_RESULT 图。年龄从冻结关系配置取，并与 validMillis 核对。按实际分区写者数量 N 分配日志，入口为 2N，有效性为 2N+1。四阶段各一分区时分别为 8 和 9。每个运行必须独占原日志，分区不存在、旧日志归属错误或物理主题变化都不能放行。
- 经原受管路径 GET `/channel/resident/validity`，无请求体和查询参数。使用原主体、读样本、原计划与完整派发授权。成功响应根下 `validity` 仅含 clockId、runId、sourceKey、throughMs、validMillis、proofSha256，代理 read_validity 可直接取这个对象。`progress` 另列原请求摘要、会话代次、快照、物理来源和分区、原 nextOffset、入口与关系头、冻结分母、当前有效数、下个截止、日志序号摘要、唤醒、提交起始及确认时刻和累计失效次数。`lastExpiry` 为空或包含 sequence、dueMs、wakeMs、state。摘要按 WorkerPreparationCodec 编码的协议版本、原请求标识、有效前沿、进度与末次失效计算。原件和许可不出宿主。无原派发返回 404，当前代没有已核实证明返回 503，原操作未知只查原号。
- 计算线程在完整处理已接管前缀后独立取系统时钟，并核实实际来源、已提交及物理高水位。空轮询和 GET 都不贡献进度。时钟批的 throughMs 为 wakeMs 前一毫秒，保留同毫秒已入队接替的处理顺序。它表示该运行有效性已结算到何时，不替代事件水位、采样时刻、签发时间或客户端观察时刻。提交区间为 submitMs 至 confirmedMs，包含核权、写入及原尝试复核。首报前可提交前沿为零的时钟批。出现未接管追加、未决事务或未完成计算时保持原前沿。已过前沿的迟到贡献仍存原件，不能复活已过期版本。
- 仅从原入口报告和已提交的关系集合取贡献。原 SAMPLE 加冻结年龄得到截止，完整名册首次失去有效成员时登记一条 UNKNOWN，失效不缩分母。没有新增业务输出，不动历史 A/7，不新增点订阅。输入达到上界后仍要等全部截止和交付清账才能完成。停稳保留原辅助头，重开逐批按原引用、真实贡献和新代授权复核，先处理尚未完成的原帧。有效性日志写入本身失联时封存并查原尝试，无法确认时保留失败，不能靠 reopen 补交。跨进程换身份及控制服务派发索引恢复仍未接通。

### 放行后串行复跑

沿用上节隔离工具和环境变量，在 platform 下先完成原构建、精确包和旧回归。以下每轮都保留新文件，失败不得换号补发。

~~~powershell
$dir='control-service/src/test/scenarios/runtime-resident'
& $env:PYTHON -B -X utf8 -m unittest discover -s $dir -p 'test_*.py'
if ($LASTEXITCODE) { throw '保留时钟反例失败' }
mvn.cmd -o -B -ntp -pl worker-service,control-service -am test '-Dtest=SamplingChannelTest,MemberValidityTest,ManagedStartDispatchTest,PartitionJournalTest,KafkaBatchLogIT,RuntimeSamplingGraphKafkaIT#residentChannel+revokedResidentStopsIntakeBeforeRelease' '-Dsurefire.failIfNoSpecifiedTests=false'
if ($LASTEXITCODE) { throw '保留有效性专项失败' }
foreach ($mode in 'normal','fault') {
  $file="target/validity-$mode-$([guid]::NewGuid()).json"
  & $env:PYTHON -B -X utf8 "$dir/resident.py" REALTIME $file --mode $mode --validity
  if ($LASTEXITCODE) { throw "保留现场 $file" }
  & $env:PYTHON -B -X utf8 "$dir/audit_resident.py" $file
  if ($LASTEXITCODE) { throw "保留差额 $file" }
}
~~~

审批前冻结整分钟锚点和真实来源。首次 READY 后和锚前五秒分别只读原件，同一 clockId、不同证明、前沿不倒退、末次仍新鲜且在锚前完成。记录目录、空水位、原签发、GET 各段墙钟与单调钟，控制日志单列 revisionNanos。两次读取只证明这条链路，不代表代理多个证明方已整组放行。供数按每五秒同刻两台共 50 报，另加一条界外哨兵。原计划、实际发送和 broker 追加逐条核对，两钟均到才发送，累计漂移超过 100ms 或回拨就记录 feedRejected。供数不等目标回执。

`.private.json` 仅供本机授权离线复核。本专项额外收集已提交交接原件，核对成员集合、样本时间、原位点、有效性批、控制读回和实际交付。排空时应能查到两个有效成员，第 120 秒末报后，第 135 秒为唯一 UNKNOWN 的业务截止，实际唤醒和确认单列。沿用 49 条 HTTP 预期，首报缺员。故障轮另核首笔丢回复只查原尝试、整组背压、停稳重开和撤权拒绝。身份由隔离账户提供，接收端和故障控制仍为本机夹具。两轮均不作为容量或同源多图通过证据。

### 有效性查询逐次复核与两分钟口径

离线核账从 `requests` 逐次关联 `validityReads` 和原修订重验记录。每个成功 GET 都要匹配当时会话的请求摘要、代次和对应的时钟原批。序号从 1 起，可跳过未读取的提交，不能越界或倒退。同一原件可以多次读取，每次都独立核对。首报前两次指定读取仍要求不同证明。503 保留耗时和状态，关联的 `sequence` 为空，不充当成功证明。越界、漏读、错序、同序异文或替换摘要均使本轮失败。

按 `SamplingValidity.report` 复算 proofSha256 时，先从私有日志、真实关系帧、冻结来源及原提交时钟重建进度和失效记录，再按 WorkerPreparationCodec 的记录声明顺序编码 UTF-8 紧凑 JSON 数组，依次为协议名 `sampling-validity-v1`、原 clockId、throughMs、进度、失效记录或 null。HTTP 字段排列不影响核对。结果文件的 `readCosts` 按实际请求排序，保留每次读取的请求下标、状态和耗时，成功时另列代次、序号和证明摘要。

双点 timed 专项按独占来源分区 0 的实际位点拆分 `.ledger.json` 中的 `timedHttp`。首 48 报中，位点 0 等待另一成员，位点 1 至 47 对应 `interval` 的 47 个结果。第 120 秒位点 48 与 49 单列为 `boundary` 的两个结果。两组按位点关联原 `rows[].index`，可查每笔效果、尝试、确认和耗时。`total` 与原 `metrics.A` 共用 49 笔 HTTP 分母，缺确认保留在原组。第 135 秒唯一 UNKNOWN 和位点 50 的界外哨兵均不得增加目标效果。正常轮、故障轮和原失败分别保留，单图专项不代表五图联验。

只跑离线反例时，在 platform 下执行以下命令。合成原件用于校验离线判断逻辑，真实服务和 Java 编码互通仍需单独实测。

~~~powershell
python -B -X utf8 -m unittest discover -s control-service/src/test/scenarios/runtime-resident -p 'test_*.py' -v
~~~
