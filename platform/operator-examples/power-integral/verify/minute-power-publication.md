# 分钟功率图的正式发布、控制签发与原点核验 · #179

2026-12-29。在 `dengmawei/m3-c107-shared-load` 干净的 `f5d64ee9ec2896d4d9146d640fa5108382225c48` 上接续[四点实测功率功能回归](minute-power.md)。代码截至 `b46db08476c7d9c3d17f8e9e05302b9abc811b5e`。本轮验证到固定 Worker 被动预留、控制 START 和撤权为止，未签收原议题。

## 接口与准入

- 工作台沿用 POWER 原图，表单默认 1800000 ms 未改。当前目录批准来源后才附加 `source.out → integral.in`。正式修订必须显式保存 `{"field":"power","direction":"IMPORT","periodMillis":60000,"offsetMillis":0,"validForMillis":15000}`。本次授权寿命为 15000 ms，其他寿命须与来源许可严格一致。终端限 `DISCARD_AUDITED`，无目标写者。
- Nacos 的 `gewu.graph-workbench.power-source-grants` 与 `gewu.graph-workbench.power-publications` 都默认空数组。来源项包含 `source`（WindowSourceDirectory.Grant，含主体、空间、组与修订、绑定摘要、快照修订和摘要、来源包摘要及代次、到期时刻，connectorDigest 必须等于 snapshotDigest）、`evidence`、`validForMillis`、`integralDigest`、`integralGeneration`。全流实测合格承诺用 MEASURED_GOOD，逐报声明用 PER_REPORT。发布项沿用 WindowPublication.Grant，核对主体、空间、图号、修订、绑定摘要、快照摘要、原图摘要和有效期。场景时间授权 `gewu.graph-workbench.scenario-time-grants` 要求 VERIFIED_MARKER。原四点快照与当前目录逐设备核对，不以到报替代进度。
- 规则为 `managed-power-integral-v1`，固定会话使用 POST `/internal/worker/power/{format,reserve,origins,release}`。控制端及 Worker 分别复编计划。使用现有控制开关和授权，未改变默认关闭状态。POST `/api/control/spaces/{space}/rules/{rule}/managed-runs/{run}/commands/{requestId}` 以控制修订 0、START、原图对应 V 版本、**编译指纹**和显式确认签发。GET 同号查原决定。历史 START 不代表撤权后的当前权限。没有功率通道或目标写入证明，通道查询和推进均拒绝，返回 409 POWER_CHANNEL_UNAVAILABLE。

## 本地功能证据

按测试类去重共 61 项通过，无失败、错误或跳过。以下为 Java 17、Maven 3.9.10 的定向复跑方式。预热仓库由环境提供，REPO 取其实际路径。在 platform 目录运行，先按[前项说明](minute-power.md)生成或核对两个 ZIP。各命令应成功且目标类有实际计数才可继续，不使用失败轮次的 target 文件。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$common = @('-B','-ntp','-o','-gs','build-support/maven-central.settings.xml',
  '-s','build-support/maven-central.settings.xml',"-Dmaven.repo.local=$env:REPO",
  '-Dsurefire.failIfNoSpecifiedTests=false','-am','test')
mvn @common -pl execution-plan '-Dtest=OperatorPlanAdmissionTest'
mvn @common -pl workbench-service '-Dtest=ScenarioPlanningTest,PowerPublicationIT'
mvn @common -pl worker-service '-Dtest=PowerPublishedProbe,PowerSessionIT,PowerGraphIT,BranchTimelineTest'
mvn @common '-Daether.priority.SimpleLocalRepositoryManagerFactory=100' -pl control-service '-Dtest=PowerStartProbe,ManagedStartDispatchTest,SamplingAuditSummaryTest'
```

| 入口 | 通过 | 关键核验 |
| --- | ---: | --- |
| OperatorPlanAdmissionTest | 10 | 计划准入基础回归 |
| ScenarioPlanningTest、PowerPublicationIT | 18 + 1 | 真实包规划、保存、承诺与授权、受保护的 sampling/admission 原修订回读。拒绝默认窗口、错寿命、错来源包、错积分包代次、错修订、其他主体、缺少服务身份及撤销来源 |
| PowerPublishedProbe、PowerSessionIT | 1 + 1 | 读取上述原图响应与快照，实际装载两个 ZIP，复编并独立回读原点。另经 MockMvc 校验固定会话、缺权、跨通道、串包回执、改版本、重复预留、原点损坏和释放后拒绝 |
| PowerGraphIT、BranchTimelineTest | 5 + 8 | 独立回归两种四点映射、逐泵进度、边界、重发、缺测、迟到和非实测。每轮两台泵各两分钟，四个 1 kWh，来自正式积分回调 |
| PowerStartProbe、ManagedStartDispatchTest、SamplingAuditSummaryTest | 1 + 13 + 3 | 原装配、引用和固定会话再核验，控制签发、原号查证、冲突、缺权、失效包引用、缺失二次回读、拒绝通道、撤权释放与原决定隔离 |

本次跨模块样本的原图修订为 1，运行版本 V1。两阶段都在 p0，从零原点开始，各含两个业务键。包代次均为 1。下列值仅用于定位本次合成样本，重新验证产生的新尝试和指纹可变化。

| 原件 | SHA-256 |
| --- | --- |
| 来源 ZIP | `aa6d0a16cefc8d0ab566bf9b835c5e13aeed528e5f68158ff9a2aa9eff839c3e` |
| 积分 ZIP | `e42a1e8bdf24e1c5086a1aa5bdbc46b7eb8541f52c23b524b75edf49e05824d1` |
| 四点快照 | `20f43adba5475b7c20a817db1f8797f2b7bda2298b94c1129116d533b0d4880a` |
| 发布计划指纹 | `ab5cfccc5cc68c4f8fa2a10e2b7dbfdec6b844dd7e9daebb36955ae048e50428` |
| 计划正文 | `98fc0f1d6519ed51137bb052ac5c33ba6ca6ae4ef9db99a6c38ff2352aacdb08` |
| 编译指纹 | `1f90d043e99a147b01c23e794f8c75bb023d443edc1275cb59438d11e325df82` |

## 失败与未覆盖

- 工作台首轮误以为来源排第一，默认周期断言读到 0。改取实际积分节点并先断言其身份。Worker 测试首次编译因调用包内快照访问器、漏导入 RuntimeAccess 中止，改为使用原夹具快照并补导入。控制端首次离线构建无法解析 commons-csv 1.14.1 与 poi-ooxml 5.5.1，预热仓库来源标识不同。核对两者 JAR 和 POM 的本地 SHA-1 旁文件后，仅控制模块通过 Maven 简单本地仓库管理器使用同一离线缓存。上述复跑均通过，未改本机配置或缓存标识。Git 提交期间提示共享 packed-refs.lock 已存在，未清锁，逐层回读提交和父提交。
- 工作台使用测试目录、保存行替身、回环包服务与验证子进程。Worker 的取材使用回环夹具。控制端使用本次导出的真实装配和预留回执，替代授权服务、父运行存储、远端传输和事务表。通过正式控制生命周期和 TransferChecks 作出决定。跨模块仅在各自 target 下传递测试原件，未提交这些文件。
- 未验证真实 MySQL、Nacos 下发、服务间线上鉴权、服务栈、代理、浏览器、真实来源进度、Kafka 持久接管、目标交付、故障恢复、五图联验或性能容量。未运行 C104、全量构建或迁移。班日计量、旧窗口及其他图的完整联验未开展。
