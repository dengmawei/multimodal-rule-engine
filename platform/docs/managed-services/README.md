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

NACOS_JAR 指 Nacos 发行包 target/nacos-server.jar，保留同版 conf/application.properties。MinIO 使用独立可执行文件，每轮随机桶前缀。工作台保存的新窗口仍为 PARTIAL，只允许原修订隔离试算。任何步骤连接失败或未达到断言，脚本非零退出。执行前请为每次报告选择新路径，不能把旧文件当成本轮结果。
