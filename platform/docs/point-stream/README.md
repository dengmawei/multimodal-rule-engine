# 点流、失效和最近值

[任务 #102](https://github.com/dengmawei/multimodal-rule-engine/issues/102) · [分区日志](../partition-journal/worker/README.md) · [状态恢复](../partition-projection/README.md) · [影响和订阅](../point-impact/README.md)

## 接入与恢复

1. 正式宿主核验已决定发布、空间、运行门、目标分区和实际影响边，隔离旧执行者并查清原尝试。按冻结计划在计算分区的 `PartitionJournal` 上调用 `trackPoints(owner, bindings, access)`，再注册投影和调度。每个实际点在该绑定期间由一个分区独占。绑定指定输出目标、空间内资产和业务点、来源修订、输出节点、标量字段、正数有效毫秒数和合法上游。有效期无隐式默认。写入前及事务提交前复核实时写权，读取时独立复核订阅者。不允许试算、预留或过期许可代替正式写权。
2. [发布策略](../../worker-service/src/main/java/io/gewu/platform/worker/publication/PublicationPolicy.java)提供原始点正文。明确知道故障来源时用带 `reason, cause` 的 `invalidate`。行内保留字段使用原字段时间。输出时间、处理时钟和重建时刻均不能延长有效期。空值撤回沿用 `INVALIDATED`，不猜测上游。连续失效只占一个位置。恢复和同值新采样各自占新位置。
3. [分区调度](../../worker-service/src/main/java/io/gewu/platform/worker/host/PartitionScheduler.java)在保管原尝试前调用 `preparePoints`。手动组批也须先调用它，保管和提交返回的完整批。按批、步骤和输出顺序分配连续单点位置。触发重投由入口和日志核对，更新身份同文合并、异文阻断。点与最近值槽一起提交，未决时会话停止对外读取，只能隔离旧会话后查证原尝试。Redis 使用现有分区镜像的 `point-latest-v1` 状态槽，撤回后保留原因和原时间。重建不调用算子或追加 HTTP 责任。
4. 注册后用 `startPointClock(permit, clockPool, clock, interval)` 开启轮询，或由宿主按同一逻辑时间调用 `expirePoints`。到期时刻为原时间加有效期，恰好到期即无效。每轮每分区最多排一笔，队满或暂停时保留责任，下轮再查。已排队的更新先处理，旧定时器发现原样本已被替换时归还额度。持有者监测返回的任务及分区状态，撤权停机先取消任务，再停调度并关闭资源。按峰值同时到期点数分配分区和时钟容量。轮询延迟和背压可能延后通知，初始化仍按原时间判断。
5. [点流](../../worker-service/src/main/java/io/gewu/platform/worker/commit/PointStream.java)的 `initialize(point, subscriber, boundary, now)` 校验完整提交边界，在已确认前缀内查最近位置。返回 `MISSING / VALID / EXPIRED / INVALIDATED`，仅有效时返回值。首次订阅以 `startAfter` 为起点，不触发计算。恢复使用原确认位置调用 `read(point, subscriber, boundary, after, limit)`，每页 1 至 1000 条，左开右闭。翻页期间固定边界，成功消费后由原消费者单独确认。重读和获取初值均不推进确认。发生缺批、异文、授权拒绝或边界不符时保留原进度。
6. [资产侧](../../asset-service/src/main/java/io/gewu/platform/asset/PointProduction.java)由受信调用方将末页 [PointEvent](../../contracts/src/main/java/io/gewu/platform/contracts/PointEvent.java)、单点头、观测时间、代次、窗口序号和原消费者确认区间交给 `observeCommitted`。事务复核原发布、来源修订及实际影响边。前端沿用只读 `GET /api/control/spaces/{space}/assets/instances/{asset}/points/{point}/dependencies`。末页缺口、中间页、已过期但尚无撤回帧的旧值都不能写成正常观测。

| 情况 | 处置 |
| --- | --- |
| `POINT_BINDING_MISMATCH`、`POINT_SOURCE_MISMATCH`、`POINT_CAUSE_UNKNOWN` | 复核冻结目标、修订、实际资产、节点和影响边 |
| `POINT_EVENT_CONFLICT`、`POINT_HISTORY_MISMATCH` | 停止该分区，核对原始事件和已提交槽，禁止换身份重试 |
| `PARTITION_REPLAY_GAP`、`POINT_BOUNDARY_MISMATCH`、`POINT_CURSOR_INVALID` | 恢复原日志和完整切点，不能跳到 Redis 最新值 |
| `POINT_WINDOW_GAP`、`POINT_EXPIRY_PENDING`、`POINT_TIME_MISMATCH` | 停止更新该观测，检查时钟和确认末页，等待连续提交证据 |

## F4 联验

2026-12-24 北京时间，主线基线 `dc559fc`，受测提交 `0cb4cb8`。Windows 11、Temurin 17.0.19、Maven 3.9.10、Kafka 4.1.2、Redis 5.0.14.1、MySQL 8.0.46 / InnoDB、Python 3.11.9、Node 24.14.1、Chrome 159.0.8154.113。

[事件序列](point-sequence.json)来自真实 Kafka 事务和第二代回读逐条比较。[投影记录](point-repair.txt)来自独占回环实例。[资产视图](point-views.json)由资产测试消费这份序列生成，浏览器使用模拟目录和请求。样本以 Unix 纪元为零点，数值取自[均温样本](../pump-samples/README.md)，追加独立停更、恢复和显式失效段。为隔离单点到期与成员到期，单点自最后采样 10 秒起计 15 秒，恢复延至第 100 秒，与原均温时间线分开核对。

| 操作 | 实测与预期 |
| --- | --- |
| 0、5、9、10 秒写入 25、30、35、35，重投第一批 | 位置 1 至 4。Redis 在 4 时，按第一批边界初始化仍为位置 2、值 30，恢复补读位置 3 和 4 |
| 真实 Redis 回退、删键和恢复 | 两轮均回读完整哈希与原头一致。另用原投影联验覆盖断连限额、重连与双目标无重发 |
| 25 秒前 1 ns、恰好到期、持续停更至 99 秒 | 边界前无动作，时钟自动提交第 5 条。原时间 10 秒，来源下一位置仍为 24。持续停更无重复通知 |
| 100 秒提交 37，101、102 秒明确撤回两次，103 秒同值恢复 | 第 6 条时常驻、首次、恢复有效计数 5 / 1 / 5，补读 2。第 7 条原时间 100 秒，原因 SENSOR_OFFLINE，来自 P101/de。第 8 条恢复 37 |
| 从批 1 检查点接管，另建故障副本删除批 2 | 第二代实读批 6、位置 8，完整序列一致。故障副本报告缺口 [2,2]，原 Redis 未改动 |
| 资产事务独立压力样本 | 新建临时库执行 9 个迁移，22 张 InnoDB 表。P064.dp 恢复 0.85 后显式撤回，保持原时间和 P061.inlet 来源。相同窗口重投不变，已撤销发布写入被拒 |

## 复跑与范围

在 `platform` 使用 PowerShell。按[分区联验说明](../partition-journal/worker/README.md)准备独占 Kafka 4.1.2 依赖目录，本次测试还加入 slf4j-jdk14 1.7.36。设置测试专用环境变量 `GEWU_JOURNAL_KAFKA_LIBS` 和 `GEWU_TEST_REDIS_SERVER` 指向该目录和已授权的 Redis 可执行文件。测试启动独立回环进程，不连接已有实例。运行全量构建后生成输出包，再显式运行进程联验。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp verify
python -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -o -B -ntp -pl worker-service,asset-service -am test '-Dsurefire.failIfNoSpecifiedTests=false' '-Dtest=PointStreamTest,PointStreamIT,OutputBranchesIT,PointActivityTest,PartitionJournalTest,PartitionSchedulerTest,PartitionProjectionTest,PartitionProjectionIT,SharedIngressTest,SharedIngressIT'
Get-Content worker-service/target/point-repair.txt
Get-FileHash worker-service/target/point-sequence.json,docs/point-stream/point-sequence.json
Get-FileHash asset-service/target/point-views.json,docs/point-stream/point-views.json
```

- 对照文件与本轮输出分别逐字节核对。先核对 Worker 事件，再核对资产视图。两份样本按固定时钟生成。投影记录的主题和端口每轮改变。
- MySQL 按[独立新库步骤](../../asset-service/maintenance/verification.md#复跑)运行 `rehearse.py --fresh`。本轮以本次编译的资产类和资源打包，连同契约、SDK、Jackson、MyBatis 和 Connector/J 9.7.0 共九个 JAR 放入临时目录，依赖版本来自本次 Maven 树。使用便携 MySQL 和随机目录，不执行生产迁移。
- 在 `workbench-ui` 运行以下命令。首项新用例直接加载资产组件，另四项复核桌面和窄屏、缺口与超保留、运行图和原请求。页面无正式写入权限。

```powershell
npm.cmd ci --no-audit --no-fund
node node_modules/@playwright/test/cli.js test assets.spec.mjs pump-journey.spec.mjs run-monitor.spec.mjs --grep 'Worker 已提交|实际点失效|缺口与超保留|pressure 读图'
```

### 结果与限制

- 代码 `0cb4cb8` 全量 Maven verify 通过 23 个模块、939 项测试，含工程检查。5 项 Chrome 用例通过。输出包 ZIP 实际加载，校验原字段时间、明确上游、失效和 HTTP 分支隔离。共享入口按两次原文重读核对，定时动作排队时若旧样本被替换，不消费额外来源位置。
- 新增共享入口测试最初直接调用包内构造方法，编译时报访问限制，改由测试包内夹具提供样本。第一次跨集群测试在新建目标主题后的元数据查询出现 `UnknownTopicOrPartitionException`，该轮失败。测试夹具 `468465d` 补充等待同一主题 ID、单分区、主副本和同步副本就绪，生产校验未变。更换全新实例重跑专项通过 46 项，无失败、错误或跳过，含与全量构建重合的用例。跨集群共享入口实际丢确认注入后查证原提交，5 个不同位置、共享含重读 6 次、独立授权 5 次、11 个唯一效果。见[专项与全量摘录](verification.txt)。
- 影响限定在选择启用点流的计算分区、点发布策略、资产观测入口和测试。现有旧分区、直报接口、HTTP 派发协议和 DDL 保持兼容。启用前需冻结绑定、状态版本和零号边界，快照解码须区分 `point-latest-v1` 与算子槽。旧的非结构化点批缺少这些证据，不能直接当作已启用点流的历史接管。
- 本轮按组件和真实存储分别联验。正式授权、时钟和消费者确认区间由测试提供。未验证生产集群、跨机故障、长历史清理、部署代理或在线服务全链。单点索引依赖本次运行可回放的完整前缀，检查点不替代点事件历史。跨运行订阅消费、持久确认和跨版本接续交给后续宿主，不能用本次计数推定线上投递。
