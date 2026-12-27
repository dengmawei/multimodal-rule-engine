# 正式服务联调候选

从 platform 运行。基线 84d72325f7fc3bacd380b3ab6f8ef49f317ab24d。以下接口需要直连本轮服务或已授权的网关，不能从静态页面、502、空目录或启动失败推断运行成功。

## 运行控制

沿用 config-examples/README.md 的包、控制、工作台和 Worker 配置，按原顺序在独立控制库应用至 V047（含 V046）。服务本身不执行迁移。开启 run-start 后再开启 Nacos 的 gewu.managed-runs.enabled，grants 默认为空。按 ManagedRunHost.Policy 配置 tenantId、orgId、spaceId、serviceActor、actorId、ruleId、runId、expiresAtMillis 和 operations 数组。授权仅限定访问，不能替代准备。由受信宿主通过 ManagedRunHost 准备命令及证明、登记当前写者，按持有期释放。未接生产计划发布者时不会自动创建运行。

* GET /api/control/spaces/{space}/rules/{rule}/managed-runs/{run} 读取当前修订、版本、是否中断、各分区接管原点和授权操作。origins 只表述接管责任。实时阶段读数由 ManagedStageSession 接入已有阶段观察服务。
* 同路径追加 /commands/{requestId}。POST application/json 必须带 Bearer 及五个字段，例如 {"revision":"0","operation":"START","version":"v1","fingerprint":"<准备时的完整 sha256 摘要>","confirmed":true}。REVOKE 的 version 和 fingerprint 必须为 null。读取要求 RUN_VIEW，提交还需 RUN_START。只使用已准备的请求号。
* 超时或 503 后用相同主体 GET 原请求路径查 atDecision，再独立刷新当前状态。404 COMMAND_NOT_OBSERVED 不证明失败。409 RUN_PREPARATION_REQUIRED 表示没有受信准备，禁止轮换请求号碰撞重试。未运行时当前态 404 MANAGED_RUN_NOT_FOUND。接口不接收许可、帧或 Worker 身份。

## 窗口试算

按原流程打包并安装 window-reading、window-statistics 和均温包，禁止使用测试来源。Nacos 的 gewu.graph-workbench.window-source-grants 默认为 []。逐主体填 WindowSourceDirectory.Grant 的 tenantId、orgId、spaceId、actorId、groupId、groupRevision、bindingDigest、snapshotRevision、snapshotDigest、packageDigest、generation、connectorDigest、expiresAtMillis。精确组绑定、冻结快照和来源包由授权方提供。原时间授权及包准入仍生效。

隔离目录按 TrialCatalog.file 的租户、组织、空间、主体、图和修订分文件。除旧完整 Bundle 外支持 WindowTrialBundle.Inputs，含 graphDigest、targetRevision、partitionBytes、partitionTimers、memberBytes、memberTimers 和 scripts。用本次同主体包回执和资产冻结正文按边重建分区。脚本、时钟、预期和预算须预置，示例见 WindowFormTrialIT。禁止将脚本当作正式来源。

## 复跑

先按 docs/runtime-recovery、docs/partition-journal/worker 准备独立 Redis 与 Kafka 依赖，指定 MYSQLD、GEWU_TEST_REDIS_SERVER、GEWU_JOURNAL_KAFKA_LIBS。测试用本机 Windows 回环端口，勿指定现有数据目录。依次运行：

~~~powershell
mvn.cmd -B -ntp verify
python -B -X utf8 control-service/src/test/scenarios/run-transfer/mysql_probe.py
python -B -X utf8 control-service/src/test/scenarios/run-transfer/mysql_probe.py --worker
mvn.cmd -B -ntp -pl workbench-service -am test "-Dtest=ArchiveTest,WindowFormTrialIT,ScenarioPlanningTest" "-Dsurefire.failIfNoSpecifiedTests=false"
~~~

第一项生成四个服务 target 下的 0.1.0-SNAPSHOT.jar。MySQL 探针输出 control-service/target/managed-start.json、managed-progress.json 和 worker-transfer/joint.txt，含受控提交、回复丢失后查原意向及交付租约。先运行 PartitionExecutionTest 和 ManagedRunLifecycleTest 保留测试类路径。受控回执不代表生产目标授权。五图启动、持续运行、独立订阅和原始备份另行验收。

## 服务制品与接口联调

先安装 build-support/local-integration/requirements.txt。以下脚本仅适用于 Windows 隔离验收，使用本轮新建随机目录、端口、库、账号和主题。使用者负责提供独立的可执行文件和依赖包，不能指向共享的运行实例。退出时自动释放。只保留结构化收据，不发布工作目录和日志。

~~~powershell
$smoke = 'build-support/local-integration/managed_services.py'
$labArgs = @('--mysql', $env:MYSQLD, '--kafka', $env:GEWU_JOURNAL_KAFKA_LIBS, '--redis', $env:GEWU_TEST_REDIS_SERVER)
python -B -X utf8 $smoke @labArgs --report target/disabled.json
python -B -X utf8 $smoke @labArgs --clickhouse-port $env:RAW_TEST_PORT --report target/live.json
~~~

第二行测试命令需要按 [原始备份验证](../raw-backup/verification.md) 新建专用回环 ClickHouse，用 RAW_TEST_USER 与 RAW_TEST_PASSWORD 注入仅本轮有效的身份。脚本会建随机临时库，整个实例验毕销毁。不能使用生产用户或共用端口。若没有专用服务，只运行停用分支，并将真实归档核对记为未覆盖。两次均启动包、工作台、控制与 Worker 的正式 JAR，走固定回环地址和隔离身份。它们检查了缺准备、空图、跨主体、无运行和无原意向的拒绝路径，均不能签发成功收据。

窗口联验另用独占 Nacos、MinIO、MySQL 和 Kafka，读取本次 WindowFormTrialIT 输出的事件与时钟脚本。工作台只加载三个 ZIP 内的正式工厂。安装、信任、机组快照、分区与主体证明必须在本轮重新产生。

~~~powershell
python -B -X utf8 build-support/local-integration/window_services.py --mysql $env:MYSQLD --kafka $env:GEWU_JOURNAL_KAFKA_LIBS --minio $env:MINIO_EXE --nacos $env:NACOS_JAR --report target/window.json
~~~

NACOS_JAR 指 Nacos 发行包 target/nacos-server.jar，保留同版 conf/application.properties。MinIO 使用独立可执行文件，每轮随机桶前缀。工作台保存的新窗口仍为 PARTIAL，此命令只验证原修订隔离试算。任何步骤连接失败或未达到断言，脚本非零退出。执行前请为每次报告选择新路径，不能把旧文件当成本轮结果。

## 采样发布与固定会话

以下命令使用本轮临时 Nacos 分组、MinIO 桶、回环接收端和随机 Kafka 主题。运行前先生成 field-calculation 和 member-aggregation 的 2.0.0 归档、result-output.zip，确认安装及受信摘要。服务启动后不要同时重打包正在加载的 JAR。脚本逐项核对图版本、未授权拒绝、授权后的计划指纹、原命令、当前运行与分区编译。报告只在全部步骤成功后写出。

~~~powershell
python -B -X utf8 operator-examples/result-output/package-operator.py
python -B -X utf8 operator-examples/result-output/verify/joint/confirm.py
mvn.cmd -B -ntp -pl operator-examples/member-aggregation -am -Pfield-pipeline,member-pipeline test "-Dtest=ArchiveTest,MemberPipelineIT,FieldPipelineIT" "-Dsurefire.failIfNoSpecifiedTests=false"
$sampling = 'build-support/local-integration/sampling_services.py'
$deps = @('--mysql', $env:MYSQLD, '--kafka', $env:GEWU_JOURNAL_KAFKA_LIBS, '--minio', $env:MINIO_EXE, '--nacos', $env:NACOS_JAR)
python -B -X utf8 $sampling @deps --scenario PRESSURE --report target/pressure.json
python -B -X utf8 $sampling @deps --scenario REALTIME --report target/realtime.json
python -B -X utf8 control-service/src/test/scenarios/sampling-admission/verify.py --mysql $env:MYSQLD
mvn.cmd -B -ntp -pl worker-service -am test "-Dtest=RuntimeSamplingGraphKafkaIT,PointSubscriptionTest" "-Dsurefire.failIfNoSpecifiedTests=false"
~~~

工作台安装审批由 profile-file 精确绑定来源、算子与逐目标输出包。多角色模型从冻结回执取得 groupId、revision、contentDigest，经审批引用逐次按用户授权核读正文。先登记无绑定的输出业务点，再冻结输入、保存模板及 publicationPanel。发布新增测点会推进机组版本，此时须重读原始绑定并重新审批。不能代用户更新旧草稿或授权。

Nacos 的 gewu.graph-workbench.sampling-publications 默认为空。每条 Grant 固定 tenantId、orgId、spaceId、actorId、graphId、graphRevision、bindingDigest、snapshotDigest、输出 packageDigest、generation、directoryRevision、createAssets 与 expiresAtMillis。createAssets 是目标至拟新增资产 ID 列表的映射，已有业务点使用空对象。精确目录与拟建选择不能免除实际写权、防环、RUN 引用和持有者核验。

1. GET /api/workbench/spaces/{space}/graphs/{graph}/revisions/{revision}/scenario-publication 取得 graphId、graphRevision、planFingerprint。采样支持已授权的压差或实时均温原修订，及时窗口另按下节签发。要求图主可写，原草稿仍为 PARTIAL，通用启动继续拒绝。
2. POST /api/control/spaces/{space}/point-rules/{graph}/commands 使用上述三个字段，附 action、requestId、controlRevision。PUBLISH 使用当前修订，确认后再以新请求号和新控制修订 START。提交未知时仅 GET 同路径追加 /{requestId} 查原决定。GET /api/control/spaces/{space}/point-rules/{graph} 查看当前运行。RUNNING 证明固定会话激活，交付与订阅需分别核账。
3. GET /api/control/spaces/{space}/point-rules/{graph}/runtime-plan 核对运行版、分区摘要、编译指纹与各阶段分区及键数。Nacos 的 gewu.run-start.sampling-runtime-profile 为空时拒绝。按 sampling_services.py 中 PROFILE 声明真实分区与单键预算、能力、资源类、编码格式和恢复能力。该接口不会发放写权或返回包回执。包服务必须启用 run-references、run-materials 和独立工作目录，固定 Worker 仅使用获授 RUN_MATERIAL_READ 的服务身份。

回归样本见 [联验记录](verification.md)。受控 Kafka 写点用独立主题、独立写者、下游订阅运行及历史读权查证。点目标只接受已登记交付责任，不能把 HTTP 确认或上游计算进度投影为订阅确认。

## 受管分区与有界数据通道

按上节生成依赖与四个 JAR，以下用例各自创建独占环境。--managed 只到控制签发，--channel 包含签发与一次有界接管。读数、包与授权全部在本轮建立，不沿用旧报告的操作号。

~~~powershell
python -B -X utf8 $sampling @deps --managed --report target/pressure-signed.json
python -B -X utf8 $sampling @deps --channel --report target/pressure-channel.json
python -B -X utf8 $sampling @deps --scenario REALTIME --channel --report target/realtime-channel.json
mvn.cmd -B -ntp -pl worker-service -am test "-Dtest=RuntimeSessionIT,RuntimeAccessIT,RuntimeSamplingGraphKafkaIT,PointSubscriptionTest,TargetDeliveryTest" "-Dsurefire.failIfNoSpecifiedTests=false"
python -B -X utf8 worker-service/src/test/scenarios/runtime-sampling/reconcile_session.py worker-service/target/runtime-session-graph.txt worker-service/target/runtime-session-attempt.txt
~~~

1. Worker 端按[固定会话](../../worker-service/src/test/scenarios/runtime-sampling/session.md)配置独立额度、身份和控制服务发现。仅启用 gewu.worker-runtime.channel-enabled 时读取 gewu.worker-runtime.bootstrap-servers 与 http-targets。后者按目标 ID/绑定修订/地址组成逗号列表。主机私有准备文件的 channel.kafka-file 指向 Kafka 客户端 Properties 文件，point.target.<目标>.<修订>.token 为逐目标秘密。均由宿主直接读取，不能使用 Spring 占位符。
2. 父运行签收后取 operationId。使用 gewu.managed-runs.enabled 和 sampling-enabled，grants 实配该主体、该运行、stage-planner-v1 和授权操作。规则值是冻结计划的 rules，业务图仍须从原运行号重新核对。POST /api/control/spaces/{space}/rules/stage-planner-v1/managed-runs/{operationId}/commands/prepare 使用 revision 为 0 的字符串、operation 为 START、version 与 compiledFingerprint 对应的 fingerprint 及 confirmed 为 true。先查询原 prepare，再查当前态核对版号及分区原点。未知不得另起请求号。
3. 另由部署方在 gewu.managed-runs.sampling-channels 绑定 SamplingChannel.Storage。必须指定同运行、同空间、同 planFingerprint 和 Kafka 集群实例，独占的来源分区和起始位置，专属 journalTopic 与 journalId，validMillis、订阅运行、接管上限和剩余磁盘预留。来源要求平台 LogAppendTime，计算日志要求无限保留、delete 策略且预分配至少两倍逻辑分区数加三个物理分区。不可共用日志、复用旧主题名推测身份或自动重置起点。
4. 同一 managed-runs/{operationId} 后接 /channel。POST 空请求体启动本次有界接管，GET 只读当前会话回执。需要 RUN_START、RUN_VIEW、SAMPLE_RESULT_READ 和明确的 payload.value 白名单。仅支持单源物理分区、逐阶段一个 p0、最多一个点目标及独立订阅，最多 32 条输入。原调度返回未知时先核实原记录，禁止重建日志或另发新命令。未取得控制意向与原帧一致证明时不提供成功读数。
5. GET /api/control/spaces/{space}/runs/{operationId}/progress 查询当前观察区间。各阶段取末次提交头和对应的交付尝试，累计确认数按目标另列。区间是本次接管的实测始末，没有生成业务聚合窗口。未接入或未测得的值保留空，不能解释为零积压。采样值与原文不从进度接口返回。

如需同批原始备份，在 --channel 命令追加 --redis $env:GEWU_TEST_REDIS_SERVER --clickhouse-port $env:RAW_TEST_PORT。按上节提供专用回环 ClickHouse，脚本在独立临时库核对本批全部原始位置和内容、消费组位置以及固定 Worker 回执。Redis 只校验隔离实例、鉴权和键空间，恢复证据需另跑 RuntimeRecoveryIT。未选此项时不得把独立备份收据移植为本次运行的备份结论。

## 及时窗口的独立签发与审计

沿用上节四服务、独占依赖和正式归档。窗口使用 window-reading、window-statistics 和 same-window 三份 1.0.0 归档，运行无需读取试算脚本。固定会话必须同时支持新存储规则和事件接口。回退旧版前须先停领并保管原版本、原点和日志，旧读取器应拒绝新格式。

~~~powershell
python -B -X utf8 $sampling @deps --scenario WINDOW --channel --report target/window-channel.json
python -B -X utf8 build-support/local-integration/window_services.py @deps --boundaries --report target/event-boundaries.json
~~~

1. 工作台 Nacos 同时提供 window-source-grants、scenario-time-grants 和 gewu.graph-workbench.window-publications。后者是 Grant 数组，须精确匹配 tenantId、orgId、spaceId、actorId、graphId、graphRevision、bindingDigest、snapshotDigest、graphDigest 及 expiresAtMillis。脚本先核对缺许可 403，再为原图签发。控制端按同一主体重读三份包回执、目录快照和换键关系。发布或包引用不能赋予分区写权。
2. 沿用 point-rules 的 PUBLISH、START 与 runtime-plan。父状态 RUNNING 只证明原命令与预留。受管规则 ID 为 managed-window-timely-v1，按 operationId 和编译指纹新建授权。采样通道的 subscriber 为空，启用独立主题和固定 p0。控制端按原命令 runId 绑定存储，每个分区以 operationId 为 runScope。
3. Nacos 的 gewu.managed-runs.event-cutoffs 是 Approval 数组。每项绑定 spaceId、operationId、fingerprint、sourceTopicId、nextOffset、marks 及 expiresAtMillis。每个成员一个不可重用的 proofId，指定 member、已确认的 nextOffset、窗口末端 throughMillis 和真实签发时刻 plannedMillis。Worker 按日志位置核对并向控制服务复验原请求。示例确认 Kafka 前三笔后签发双截止，第四笔才写入，避免用空轮询代替进度。没有可信事件标记时不启用 STRICT。
4. 必须显式授权 SAMPLE_RESULT_READ 和 payload.mean。原路径 /channel 回读已遮蔽的审计值，/progress 回读真实末帧。输出为 DISCARD_AUDITED，不能计作目标交付。窗口用样本时间 [0,10000)，两泵按前值保持后等权。撤权后查原 START 决定，保留已提交的证据。
5. 第二条命令复用独立 Nacos、MinIO、MySQL 和 Kafka，须先生成 condition-routing、sustained-alarm、event-count、measurement-change 和 meter-shift 的正式归档。使用历史班表发布本轮口径和日历，核对缺可信事件进度时的阻断。此轮不签发运行、不写目标。

通道联验的最后一步撤回受管写权并再次回读初始命令，检查同通道请求被拒绝且无新增 PUT。已撤销的运行不能继续写入。固定宿主在事务外回收写者和子槽，失联等待原命令查证。只适用于隔离服务配置，未提供持续调度、控制端重启后自动恢复已激活的通道或跨宿主迁移。原日志与受管权威表须保留以便查证。

## 严格机组告警

使用同一节声明的独立服务依赖。先由实际入口构建受信机组来源、条件、持续告警、映射和事件计数五个包。来源 ZIP 不含持续告警入口，配置仅允许空对象。

~~~powershell
mvn -pl operator-examples/condition-routing,operator-examples/sustained-alarm,operator-examples/event-count -am test
python -B -X utf8 $sampling @deps --scenario ALARM --channel --report target/alarm-channel.json
~~~

工作台从 Nacos 的 gewu.graph-workbench.alarm-source-grants 读取独立清单，字段沿用窗口来源，connectorDigest 必须与冻结快照摘要一致。scenario-time-grants 需要 VERIFIED_MARKER 与实际安装的回调能力。alarm-publications 仅批准原图、主体、快照、修订和未过期期限。四节点旧草稿和窗口试算授权不能用于签发。

控制服务按 managed-group-alarm-v1 登记 START 与 REVOKE。gewu.managed-runs.alarm-markers 每项指定 spaceId、operationId、fingerprint、snapshotDigest、sourceTopicId、nextOffset、deviceIssuers、marks、expiresAtMillis。只允许受信来源管理方发布到隔离 Nacos，同一设备按分区登记物理右端和已确认的 throughMillis。脚本掌握有限输入的完整计划，逐笔核对 Kafka 后才登记进度。不可把空轮询或其他设备的进度当作证明。没有点写者、外部目标和交付租约。审计字段清单见 alarm_services.py，复跑应核同一原命令、末帧、进度与撤权。

## 表底差值与独立班日结算

先在 platform 生成来源、差值和区间报告归档。以下两个命令各建一套身份、图、日历、主题、日志、运行与截止授权，须串行执行。第二条使用新建的独立全天班，不移用第一条历史原报。

~~~powershell
mvn -pl operator-examples/measurement-change,operator-examples/meter-shift -am test
python -B -X utf8 build-support/local-integration/test_sampling_modes.py
python -B -X utf8 $sampling @deps --scenario METER --channel --report target/meter-history.json
python -B -X utf8 $sampling @deps --scenario METER --channel --timely-meter --report target/meter-timely.json
~~~

* 采集目录登记 reading、sampleId、meter、previousSample 和 rollovers 五个同报字段，计量口径只绑定 reading。独立签发 gewu.graph-workbench.meter-source-grants、scenario-time-grants 和 meter-publications。预检后保存草稿，按原修订逐项复核已存图、节点参数与编辑意图，graphDigest 取服务已保存的规范字节。草稿保留 PARTIAL。
* 控制规则为 managed-meter-reports-v1。按 MeterDispatch.Approval 配置 gewu.managed-runs.meter-progress。除告警同名的运行、主体范围、指纹、源主题 UUID、快照、右端、设备签发者和 marks 外，另需 cutoffIssuers、cutoffs 与到期时间。限受信来源与日历管理方写入。每次截止的 stage、member、nextOffset、throughMillis、plannedMillis、issuer、proofId 均须与支路、进度、冻结日历和延迟相符。本次完整输入的每个设备已回读的严格前缀包括周期末表底，throughMillis 至少为周期末加 1 毫秒。不得用接管时刻替换业务时刻。
* source、delta、shift、day 各一分区。两条支路分别消费同一已提交差值的原区间和覆盖边界，各自确认接管与截止。首次接管和封闭时刻取已确认原件。GET /channel 返回受 SAMPLE_RESULT_READ 与 meter_services.FIELDS 限制的末端审计，GET /progress 逐阶段核对提交头。此图没有外发目标。
* 历史三班延迟五分钟，检查未结队列，不追认为按时。另一次使用上一完整 UTC 日及单一全天班，原修订保存前规划约七分钟后的实际截止，输入为专用新样本。截止前约 50 秒启动通道，等待时仍复核写权。实际延迟必须在一天以内，截止须早于授权失效。接近 UTC 换日、启动过慢或超过固定会话 60 秒上限时，本轮无法认定成功。保留原号和查证结果，禁止修改原批或调整已冻结的截止。

## 收据复算

执行 `python -B -X utf8 docs/managed-services/reconcile.py` 可复查归档的分区与目标，或追加一个或多个报告路径复核新一轮。校验同图同版、原 START、分区授权代次、提交头和阶段读数，每个实际目标还核对效果、原尝试与剩余积压。targetElapsedNanos 为该目标所有 SEND 和 LOOKUP 的本次调用时长之和，不能当作端到端延迟。没有目标时只核对审计与撤权，不产生目标计时。

运行 `python -B -X utf8 docs/managed-services/test_reconcile.py` 在已归档原件的内存副本中复核拒绝路径。换图修订、错写者代次、混入其他运行的计算或阶段读数、错原尝试、缺计时、重复发送、隐藏未结与改写截止均须被发现。不连接服务，不改写原文件。

## 撤权后的父运行回读

五图的 sampling_services.py 命令均可在 --channel 后加 --parent-summary。需要同一操作者在受管授权有效期内具备 RUN_VIEW 与父运行操作权。撤权完成后按原请求号复查 START，读取 /api/control/spaces/{space}/runs，检查同操作号恰好一条父摘要。必须保留同图修订、计划指纹与版本，父生命周期 RUNNING、控制修订 2，受管计算 INTERRUPTED、原因 MANAGED_INTERRUPTED、受管修订 2，动作只剩 STOP，旧阶段曲线、历史及帧均不可见。父摘要不替代撤权前 /progress 的提交原件。默认关闭该附加检查以兼容原脚本调用。

共同候选的复核命令为 `python -B -X utf8 docs/managed-services/reconcile.py --joint`。可在 --joint 后指定一个新的收据目录，其中存放 pressure.json、realtime.json、window.json、alarm.json、meter.json、meter_timely.json、trial.json。前六份须带 --parent-summary，压差须启用同次备份，末份只来自 window_services.py 的独立试算。复算检查独立轮次、原操作归属、撤权后摘要、同批进度、交付计时、班日各自的接管与封闭，不能代替服务启动。
