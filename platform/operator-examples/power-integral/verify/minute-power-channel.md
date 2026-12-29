# 分钟功率独立受管通道与原批查证 · #179

2026-12-29，基于干净的 `79cc013331992b95acccd415e8c93a37d1d7c160`。Worker 与计划提交 `8a79dd69`，控制提交 `6c368be6`。本轮只验证计算持久原批。原图终点为 DISCARD_AUDITED，计算已提交时返回 `calculation=COMMITTED` 和 `delivery=NOT_DELIVERED`。独立目标实际生效仍待接入，没有完成或签收结论。

## 接线与授权

- 按[正式发布与控制签发](minute-power-publication.md)显式保存一分钟、有效期 15000 ms 的 POWER 原图。START 只签发两阶段零态与固定会话写权。沿用原有主体、空间、运行、样本读取权限和白名单，必须允许 `payload.confirmed`，其他字段按授权投影。未调整默认窗口或班日计量。
- Nacos 独立目录 `gewu.managed-runs.power-channels=[]` 默认拒绝。每项为 PowerDispatch.Approval，包含 tenantId、orgId、serviceActor、actorId、route、deviceIssuers、marks、expiresAtMillis。route 包含 spaceId、operationId、planFingerprint（原计划指纹）、snapshotDigest、clusterId、sourceTopic、sourceTopicId、sourcePartition、startOffset、nextOffset、journalTopic、journalId、validMillis、maxRecords、reserveBytes。来源实例必须对应实际 Kafka 集群和主题 ID。单分区半开区间跨度不超过授权额度，独立上限 64，原通道上限不变。磁盘保留至少 1048576 字节。计算日志独占，物理分区 0、2 分别归来源和积分，清理策略 delete，retention.ms、retention.bytes 均为 -1。
- deviceIssuers 按设备登记可信签发方。每条 mark 由 member、device、partition、nextOffset、throughMillis、issuer、proofId 组成。最多 128 条，证明号唯一，按来源位置有序，同成员进度严格递增。每台设备都要有到达末位置的 VERIFIED_MARKER。核对绑定和原采样前缀，禁止由浏览器、读数时间或空轮询补造证明。目录本身为受信输入，本轮未对接外部签发系统。
- 沿用固定 Worker 的 `gewu.worker-runtime.channel-enabled` 和受控 Kafka 连接，默认关闭。来源须能证明首次追加时间。未授权、已撤权、通道未接、可读区间不足、配额不足或日志冲突均不得报告计算成功。控制回调核验完整派发与原分区许可，拒绝外部目标写权。
- 控制路径为 `/api/control/spaces/{space}/rules/managed-power-integral-v1/managed-runs/{run}`。空体 POST `/channel` 显式推进或同号恢复。GET `/commands/{requestId}` 只查原决定。GET `/commands/{requestId}/power` 先查持久 START 决定和当前权限，再核对固定会话、原号及原批。GET `/channel` 同样只读。内部 Worker 使用 `/internal/worker/power/advance` 与 `/internal/worker/power/original`，按 `/internal/control/runtime/power` 回查授权。只读路径不接管生产者、不结算未知意向、不回源或调用积分算子。原件缺失、归档损坏或两阶段未齐全时不返回已提交摘要。

## 定向功能证据

本轮 34 项通过，失败、错误、跳过均为 0。Worker 的 PowerKafkaIT、PowerSessionIT、PowerGraphIT、BranchTimelineTest、PowerPublishedProbe 分别 1、1、5、8、1 项。控制的 PowerStartProbe、PowerDispatchProbe、ManagedStartDispatchTest、SamplingAuditSummaryTest 分别 1、1、13、3 项。

隔离 Kafka 4.1.2 单节点、单副本、随机主题，来源采用 LogAppendTime。按 `build-support/local-integration/pump-samples/v2/two-minutes.json` 取四点实测样本。P101、P102 各 60 kW。下表来自两阶段事务日志与 Worker 不可变归档查回的正式积分输出，逐设备逐窗断言。

| 输入 | 两阶段计算原批 | 每台第 1 分钟 | 每台第 2 分钟 | 每窗依据与质量 |
| --- | --- | --- | --- | --- |
| 50 报，位置 24、50 各两条进度 | 各 54 批 | 1.000000 kWh | 1.000000 kWh | coveredMillis=60000，missingMillis=0，GOOD，full 等于 confirmed。末依据为第 55、115 秒，120 秒两报不计入已封窗口 |
| 仅第 0、60、120 秒的 6 报，4 条进度 | 各 10 批 | 0.250000 kWh | 0.250000 kWh | coveredMillis=15000，missingMillis=45000，UNKNOWN，EXPIRED，full 为空 |

- 完整样本在积分第 25 批 Kafka 已提交后模拟控制结算丢失。原意向为 UNKNOWN，查询返回 QUERY_ORIGINAL_COMMIT，登记和结算调用各停在 50 次。同一派发显式接管后查回该原件并结算为 COMMITTED，最终共 108 个不同登记。两组重复 GET 与已成功 POST 都不增加登记或结算。篡改末批状态正文后查证拒绝。
- 稀疏样本暂缓最后一报，来源实际可读范围小于授权范围时返回 POWER_SOURCE_RANGE_UNAVAILABLE，零登记、零结算。补齐后同号通过。另验 49 条额度拒绝 50 报、未授权、错设备、同号证明、缺末进度、撤权、签发方错配、缺字段权限、日志冲突、原号错误和未接通道。控制端从隔离测试输出查验真实派发摘要、阶段与投影，另用测试授权和分区许可检查签发及撤权。
- 本次完整样本派发 SHA-256 为 `357c0b08645d58eec4e89ca9a226ea7ee0f375847fffd201ef570bcf57f1838c`。来源第 54 批为 `ff5ed31653dc261566e31cda6642af4486469b06255c683258ee01c0fd4bca72`，积分第 54 批为 `5bf1dd43afd733fad4b401ac5ba6c01dae8609e0445490cf31c4d7b59f92ed1f`。随机主题、追加时间与会话变化时摘要会变化。

## 复跑

Java 17，在 platform 目录的独立 PowerShell 进程运行。REPO 指向预热的离线仓库。本轮沿用前项生成的两个 ZIP 与 PowerPublicationIT 原件。从干净目录复跑时先执行下列前两条测试命令。每一步须成功且目标测试有实际计数，再继续使用同一工位的 target 文件。只使用仓内无凭据配置。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$settings = (Resolve-Path build-support/maven-central.settings.xml -ErrorAction Stop).Path
$repo = (Resolve-Path -LiteralPath $env:REPO -ErrorAction Stop).Path
$common = @('-B','-ntp','-o','-gs',$settings,'-s',$settings,"-Dmaven.repo.local=$repo")
$tests = @('-Dsurefire.failIfNoSpecifiedTests=false','-am','test')
mvn @common @tests -pl operator-examples/power-integral '-Dtest=io.gewu.examples.power.ArchiveTest,PowerIntegralTest'
mvn @common @tests -pl workbench-service '-Dtest=PowerPublicationIT'
$simple = '-Daether.priority.SimpleLocalRepositoryManagerFactory=100'
$env:GEWU_JOURNAL_KAFKA_LIBS = "$((Get-Location).Path)/worker-service/target/power-kafka-libs"
mvn @common $simple -f build-support/local-integration/broker.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DoutputDirectory=$env:GEWU_JOURNAL_KAFKA_LIBS"
if ((Get-FileHash "$env:GEWU_JOURNAL_KAFKA_LIBS/kafka_2.13-4.1.2.jar").Hash -ne '965af2d9c19be0c169110eb18468a0bee24e24d14071a57c7f8a57bc4d3f990e') { throw 'Kafka archive mismatch' }
mvn @common @tests -pl worker-service '-Dtest=PowerKafkaIT,PowerSessionIT,PowerGraphIT,BranchTimelineTest,PowerPublishedProbe'
mvn @common @tests $simple -pl control-service '-Dtest=PowerStartProbe,PowerDispatchProbe,ManagedStartDispatchTest,SamplingAuditSummaryTest'
```

## 失败和未覆盖

首次隔离回归在无授权场景遇到控制替身空指针。已将整份派发核权放在分区核验之前，替身对缺失授权显式拒绝，保留原安全异常断言。Git 提交时共享 packed-refs.lock 已存在，未清锁，逐层核对提交及父提交。

持久化覆盖真实 Kafka 事务与本地归档，恢复限当前固定会话同号重开日志。隔离用例使用动态 Kafka 身份的四点原图夹具，控制意向存储与外部授权使用替身。工作台发布到 START 的回归另用前项原件。尚未验证同一次真实跨服务调用、MySQL、Nacos 动态下发、进程重启、跨机会话接管、目标交付或多副本故障。未启动 C104、服务栈、代理、全量测试、性能或五图联验。
