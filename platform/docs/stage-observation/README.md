# 分段进度与受限诊断 · [#171](https://github.com/dengmawei/multimodal-rule-engine/issues/171)

2026-12-27，北京时间。仓库 `dengmawei/multimodal-rule-engine`，工作区 `m3-c100-diagnosis-api`，交付分支 `dengmawei/m3-c100-diagnosis-api`。启动时工作树干净，HEAD 与远端 main 都是 `d5b4563157e7ffc23990092ab45d9fa36d0201e5`，远端没有同名分支。代码、测试与跨模块探针提交 `daf54adc5b102812d41e8d5fdac9a20cfe81dd9a`。乱序样本校正提交 `85686e30f8825e1bc780ca51cdea8bce180ae205`。本目录单独提交，可用 `git log -1 --format=%H -- platform/docs/stage-observation` 回读。集成提交与主线复测待协调端记录。开发中 main 前移至 `ec0535e`，新增 #208、#209 未改控制服务，未并入本分支。

## 已合入前置

GitHub CLI 核对本议题 OPEN、以下五项 CLOSED，合入点逐一通过 `git merge-base --is-ancestor <合入点> HEAD`。

| 议题 | 代码、证据与合入点 | 本次使用和复测 |
| --- | --- | --- |
| #138 | 629ffe6、1b56816，[9d3b5a9](../../contract-json/src/test/resources/workbench/VERIFICATION.md)，04bd3a4 | 工作台消息集 2.0.0、严格信封与原窗、原尝试，WorkbenchJsonCodecTest 12 项 |
| #144 | 73a172d，[1b407cd](../shared-ingress/joint-verification.md)，5cfb89c | 真实 IngressRun 接纳双设备进度标记，按 IngressBranch 对齐依赖。BranchTimelineTest 8 项、KafkaRawBackupTest 6 项 |
| #150 | a77bf65，[9ec4898](../runtime-recovery/README.md)，f1ad4c3 | RuntimeCheckpoint 本机留存回读、双时间域和投影前缀。RuntimeRecoveryTest 7 项 |
| #151 | a35d4f7，[db69917](../target-delivery/joint/README.md)，fea59dd | DeliveryJournal 原责任与 TargetDelivery 按绑定重建、查证。TargetDeliveryTest 9 项 |
| #152 | 69a1f3b，[a3e64f7](../worker-execution/partition-verification/README.md)，47cc186 | 按许可使用 ServiceStats 的等待、计算和提交耗时。PartitionSchedulerTest 14 项、StageInboxTest 4 项、PartitionExecutionTest 1 项 |

## 对接方式

[控制服务](../../control-service/src/main/java/io/gewu/platform/control/api/StageObservationController.java) 沿用 `gewu.run-start.enabled`、原 Bearer 会话及 RUN_VIEW。根路径为 `/api/control/spaces/{space}/runs`。所有 GET 为空体、只读、no-store，禁止发新请求到目标或驱动计算。缺少登记、定位失效或范围外返回 404，读证据异常返回 503，均不构成已完成证明。禁止以离线样本代替。原 GET runs、deliveries、frames 格式保留。

| 相对路径 | 返回与约束 |
| --- | --- |
| `GET /{run}/progress?after=0&limit=16` | 阶段页 items、nextAfter、hasMore、truncated。游标用返回的十进制字符串，默认和上限 16。每个登记最多 128 点，每点最多 32 KiB，丢弃旧点后从旧游标查询会标明截断。页面可保留原上下文，不能把缺段补零。 |
| `GET /alerts` | 工作台 v2 home。按分区、来源、对象、节点、分支分别取最新状态，再选一条有提示的入口。无可见提示时 404。 |
| `GET /{run}/events/{event}/windows/{start}/{branch}` | v2 observation。分支为 TIMELY 或 COMPLETE。多次观察返回 409，追加 `/at/{observedAtMillis}` 固定原时刻，仍有歧义时拒绝。回读必须与原上下文、分支、时间依据、状态和原回执相符。成员和样本各最多 128 条，信封最多 1 MiB。 |
| `GET /{run}/targets/{target}/bindings/{revision}/effects/{effect}/attempts/{attempt}` | v2 attemptReceipt。只读已登记的原尝试，查证证据不能更换效果、绑定、尝试或发送次数。矛盾确认拒绝，不通过 GET 写回。 |
| `POST /{run}/captures` | 沿用 DiagnosticCapture.Request、Reply。新运行使用 operationId = runScope = runId、groupId = objectId，核对 graphId、version、ownerEpoch、nodeId、eventId，按最新唯一匹配截面取样。首次 windowId 为空，续取与停止传回同一 windowId，stop=true 停止。 |

敏感证据与显式采样都要求 `gewu.run-start.diagnostic-capture-enabled=true`（Nacos 默认关闭）、SAMPLE_RESULT_READ、外置 `sample.result-fields` 授权 entityKey、eventTime 和宿主声明的全部输入、派生角色。正式接线需由宿主根据冻结计划提供完整角色集及不可变的历史证据。历史 GET 不启动采样。采样另经固定宿主核实运行门、成员与来源节点，控制服务只持有窗口身份、凭据摘要、时限及位置，不保留原值。保留 15 秒、8 个不同位置、最多 128 个活动窗口的限制，原授权有效期只缩短，令牌轮换后显式新开。撤权、过期、换主、停止、慢请求迟到时不返回正文。403 的 v2 错误不携带对象或查证引用。

### 宿主与下游

- [StageObservations](../../control-service/src/main/java/io/gewu/platform/control/application/StageObservations.java) 供正式宿主装配。用 `PointRunObservations.stages().track(scope, graph, runId, version, roles, archive, sampler)` 绑定已授权租户、组织、空间、服务和发布修订。实例最多 128 个登记。宿主记录 `Registration.record(StageProgress)`，换主前 close 释放并终止窗口。Archive 只读原窗和原回执，Sampler 只按原登记取样。无宿主适配器时不会向未知 Worker 探查。仅旧运行沿用 SamplingLifecycle。
- [StageProgress](../../control-service/src/main/java/io/gewu/platform/control/domain/StageProgress.java) 分列来源设备分区与阻塞、计算队列和权威头、两种时域的已提交动作、Redis 应用位置与检查点、交付扫描和逐绑定未结、独立备份回执。Lag.items 为本队列条数，oldestMillis 为最老等待时长。目标 backlog 含在途，unknown 属于在途。未扫描部分单列，空目标列表不证明所有目标已确认。不同单位不能相减，空值表示未观测。
- C103 仍须把正式运行注册、冻结成员、固定会话、实时授权、已核验的各阶段位置和历史证据接到上述端口。历史页为实例内短期快照，注销、重启或淘汰后需从授权档案重建，不能据此裁剪原日志。FE20 用 context + branch + observedAtMillis 定位，失权清理敏感值，迟到响应不得覆盖已固定的证据。参考 [C76 原窗](../../contract-json/src/test/resources/workbench/v2/diagnostic.json) 与 [本次阶段页](stage-progress.json)，两组向量的运行与绑定不同。

## 验证环境与复跑

Windows 11 amd64、Temurin 17.0.19、Maven 3.9.10、Node 24.14.1、npm 11.11.0，平台 0.1.0-SNAPSHOT。父 POM、control-service POM、application.properties、Nacos 控制服务模板、外置运行模板的 Git blob 分别为 `5fdd24f`、`e33992b`、`4480fe4`、`522c219`、`cea69d5`。未新增配置、DDL 或服务间依赖。以下在 platform 目录起跑。

~~~powershell
mvn -o -fae -pl control-service,worker-service -am verify
mvn -o -pl control-service -am verify
Push-Location workbench-ui
npm.cmd ci --offline --no-audit --no-fund
npm.cmd test
Pop-Location
Push-Location worker-service
$report = [xml](Get-Content -Raw -Encoding utf8 ../control-service/target/surefire-reports/TEST-io.gewu.platform.control.api.StageObservationControllerTest.xml)
$cp = ($report.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
$cp = "target/test-classes;target/classes;../control-service/target/classes;$cp"
javac --release 17 -encoding UTF-8 -cp $cp -d target ../build-support/local-integration/StageObservationProbe.java
if ($LASTEXITCODE -ne 0) {exit $LASTEXITCODE}
java -cp "target;$cp" io.gewu.platform.worker.commit.StageObservationProbe
if ($LASTEXITCODE -ne 0) {exit $LASTEXITCODE}
Get-Content target/stage-progress.json -Encoding utf8
Pop-Location
~~~

[跨模块探针](../../build-support/local-integration/StageObservationProbe.java) 单独编译，使用 Worker 的测试日志和目标夹具，输出 `worker-service/target/stage-progress.json`。检查点在本工作区 worker-service/target/stage-checkpoint-* 下创建并按原摘要回读。查证回执取 Worker 实际系统时间，原帧使用固定向量的相对毫秒，不能用两点相减计算时延。

## 预期与实际

| 核对项 | 预期 | 实测 |
| --- | --- | --- |
| 缺依据和等待 | 无效前值、缺报与有能力但仍在等待进度的分支分开 | expired 和 missing 返回 MISSING_EVIDENCE，complete-10 仅 WAITING。明确 NOT_COMMITTED 单列。未决前驱标注 COMMIT_UNKNOWN，原 42 帧查证未知时不能构造交付证据。 |
| 分段曲线 | 每段保持各自的计量单位和确认边界 | MockMvc 读到来源待接管 54、计算队列 6446、到期动作 1、投影 41、扫描 41、计算头 42。A 确认 5000，B 确认 4510、未结 490 含未知 1，备份 RETRYING。模拟值仅测字段与诊断分流。 |
| 原事件和收敛 | 同事件保留 12 s 与 13 s 两次观察，不随 B 的查证替换原时间位置 | t5 直接定位冲突 409，指定时刻分别回读 WAITING 和 28 ℃。B-1 查得 14 s 确认、发送 1 次，13 s 原窗仍为 UNKNOWN。迟到未知不能重开已确认尝试，另一对象的等待单独提示。 |
| 跨模块与恢复 | 已提交工作集双时域、交付前缀和 Redis 位置相互独立 | 探针读取双设备 W=10000、基点 42、扫描 42、事件动作 20000、时钟动作 15000。原 A 确认 1、B 未结 1 条 12 字节。只调用 B 原尝试 LOOKUP，B 确认 1、未知归零、原尝试仍仅 1 次，释放前缀达 42。模拟投影从 41 到 42。错误分区、同序异摘要、异来源备份拒绝。 |
| 权限与过期 | 概况不触发取样，越界、迟到或停止不发样本 | MockMvc 及可控时钟验证未认证 401、异租户 404、字段不足 403、读中换人和撤权丢弃响应、异代次拒绝。重复位置不占新名额，第 8 条 LIMIT，15 秒边界 EXPIRED。撤权、显式停止与注销后旧窗口均不能恢复。 |
| 读取预算 | 旧游标标明丢失，错误分页参数拒绝 | 130 次写入保留 128 点，前两条已淘汰，首个两条页 nextAfter=4、truncated=true，末页无后续。非法、越限和重复参数 400。 |

详见 [HTTP 与权限测试](../../control-service/src/test/java/io/gewu/platform/control/api/StageObservationControllerTest.java)、[阶段与前缀](../../control-service/src/test/java/io/gewu/platform/control/domain/StageProgressTest.java)、[取样窗口](../../control-service/src/test/java/io/gewu/platform/control/application/DiagnosticCaptureTest.java)。阶段页原始文件 SHA-256 为 `5538111ad7ad22be3d39f744cdbe0d9bc629ea52349cfa1766b7e21a9868ea67`。

## 复测过程与限制

- 未安装前端依赖时直接运行 diagnostics 与 workspace，前者 8 项通过，后者缺 Vue 无法加载。按锁文件离线安装后 npm test 共 246 项通过。未修改工作台、路由或依赖。
- 18:01 首轮联合 verify 在 plugin-verifier 的 ProcessSupervisorTest 取消场景结束后遇到 Windows 文件占用，JUnit 临时目录清理报错，后续模块未执行。原断言复跑，18:05:50 联合 verify 成功，607 项全部通过，含 control-service 199、worker-service 163。随后增强按对象收敛和乱序确认，补齐来源修订、授权截止复核，对控制服务及其上游重新验证。
- 18:09 首轮最终控制服务回归 200 项中 1 项失败。乱序测试构造已排空截面时仍复用了 6446 条计算积压，首页实际 200、预期 404。在 85686e3 仅校正新截面的计算队列为零，保留原 404 断言。18:11:14 最终 verify 通过，控制服务及依赖共 414 项、失败错误跳过均为 0。其中控制服务 200 项，含 StageObservationControllerTest 7、StageProgressTest 3、DiagnosticCaptureTest 6、既有 PointRunObservationsTest 7 与 SamplingObservationTest 2。最终探针复跑通过。
- GitHub 插件需重新认证，使用本机 gh 读取议题。远端复核曾遇到连接重置，改用单次 HTTP/1.1 回读成功。提交期间 Git 曾提示共享 packed-refs.lock 已存在，未操作共享锁。本地分支、父提交及工作树均已复核。
- 本次是本机模块构建、受控鉴权、MockMvc、内存日志和本机检查点文件验证。调度耗时、备份与 Redis 位置采用受控样本，未直接操作 Kafka、Redis、ClickHouse 或客户目标。未跑全仓构建、浏览器、代理、正式多实例、压力与线上撤权。上游真实存储记录只作版本依据。联调需同候选接 C103 宿主和 FE20，核实真实积压、失权、时限、慢目标、投影追平与归档定位，再由协调端记录集成 SHA、主线回归和签收。
