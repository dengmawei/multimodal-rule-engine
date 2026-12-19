# M0 联合验收与 M1 交接

[验收任务 #12](https://github.com/dengmawei/multimodal-rule-engine/issues/12) · [构建和定向测试摘录](build.txt) · [回放位置](positions.csv) · [实际交付](effects.csv)

**M0 联合验收通过，可以启动 M1 开发。** C01～C07 均达到本阶段复核要求。G1 样本与回放工具可独立核对结果，五份契约明确了各方职责，旧版提供了可复测的对照，单机环境完成两轮复建。下一步按 [M1 交接清单](#m1-交接清单)接入同一次真实运行。

**旧版万设备两档均超时。** 5,000/s 与 10,000/s 是发送计划。两档在 90 秒追赶预算内均未接管水位线。[旧版分段记录](legacy.md)保留了两次失败。M0 验收的是基线的可复现性，真实规则端到端能力、跨主机验证和生产容量另行验收。

## 复核范围

2026-12-20（北京时间），复核人 **Codex**。以下七项均由同一复核者在 Windows 11 x64 单机完成。候选版为 [03b5582](https://github.com/dengmawei/multimodal-rule-engine/commit/03b55826191201fcd2371c6026dc88df3e81eeda)，包含已关闭的 #1～#7。C03 的真实窗口负载单独检出 [443ae87](https://github.com/dengmawei/multimodal-rule-engine/commit/443ae87d20f716213000dde3e6a0ed5b7bf3bffd)，保留 #3 指定的旧业务版本和测量代码。下表链接给出复跑步骤和预期，每行报告本轮结果。

| 项目 | 复跑入口与验收条件 | 本轮实测 |
| --- | --- | --- |
| C01 · [#1](https://github.com/dengmawei/multimodal-rule-engine/issues/1) | [独立复算](../../build-verification/README.md#复跑)须与冻结预期逐步一致，能检出篡改 | **通过**。5 项测试，七分支 35 步一致。错选 `nde` 得到的 41.5 ℃、错均值、重试多发、同值新采样漏发及漏发 B 均被检出 |
| C02 · [#2](https://github.com/dengmawei/multimodal-rule-engine/issues/2) | [原始回放](../../build-verification/README.md#用本机-kafka-复跑七个分支)须区分重读和再次生产，按目标独立查证 | **通过**。16 项工具测试及 1 项显式 Kafka 集成测试。A 生效 24 次、B 生效 1 次，七份报告均无差异、无未决 |
| C03 · [#3](https://github.com/dengmawei/multimodal-rule-engine/issues/3) | [固定版本与拓扑](../../build-verification/legacy-window/README.md#固定环境与复跑)须能逐段解释小样本和万键积压 | **基线复核通过**。8 键首窗全部确认，万键两档均超时，水位线尚未接管。详见[本轮分段测量](legacy.md) |
| C04 · [#4](https://github.com/dengmawei/multimodal-rule-engine/issues/4) | [生产和消费双方复跑](../../build-verification/README.md#测点契约验证)须锁定采样、两级绑定和授权范围 | **通过**。生产 4 项、消费 7 项，验证同值新采样、重读、绑定冲突、历史版本与跨空间拒绝 |
| C05 · [#5](https://github.com/dengmawei/multimodal-rule-engine/issues/5) | [四节点规划](../group-temperature-plan.md#如何核对四个节点)须固定业务语义，错误连接可定位，发布和启动分别判定 | **通过**。计划 13 项、事件 1 项、准入 18 项、图语义 14 项，八种情形与误接诊断均符合预期 |
| C06 · [#6](https://github.com/dengmawei/multimodal-rule-engine/issues/6) | [故障处置表与测试](../../build-verification/partition-recovery.md)须区分计算提交、状态应用与外部确认 | **通过**。提交 6 项、交付 7 项，未知时暂停，拒绝过期许可，按序补状态，生效后只补确认 |
| C07 · [#7](https://github.com/dengmawei/multimodal-rule-engine/issues/7) | [单机复建与权限矩阵](../local-integration/README.md)要求两轮独立创建、真实读写与拒绝、代理访问、回收 | **通过**。[两轮报告](rounds.json)均为 PASS，每轮 18 个进程全部退出，私有目录已删除 |

## 构建与复跑顺序

1. 在候选版根目录按[构建说明](../../../README.md#工程与构建)执行。Temurin 17.0.19、Maven 3.9.10，`MAVEN_OPTS` 设为 `-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US`。使用已预热的仓库和项目 Central 设置，同时传给 `-gs`、`-s`，以 `-o -B -ntp -f platform/pom.xml verify` 完成 18 个模块。Surefire 673 项、Failsafe 7 项，失败、错误、跳过均为 0。C01、C04～C06、C02 工具测试和 C03 归档检查已计入。按模块及测试类摘录的数字有包含关系。
2. 在 `platform/workbench-ui` 使用 Node.js 24.14.1 和 npm 11.11.0，执行 `npm ci --prefer-offline --no-audit --no-fund`、`npm test`、`npm run build`。63 项通过，无跳过，vue-tsc 和 Vite 生产构建成功。Python 3.11.9 按联调说明安装锁定依赖，`python -B platform/build-support/local-integration/test_runner.py -v` 的 3 项异常处理测试通过。
3. 另跑 C02 Kafka 回放、C03 旧版窗口和 C07 两轮联调。旧版独立构建时加 `JAVA_TOOL_OPTIONS=-Dfile.encoding=UTF-8`，Surefire 629 项、Failsafe 7 项均通过。显式实验的结果单独判定，万设备超时在[测量记录](legacy.md)中保留。

## G1 从样本到目标

从[原始报文](../../build-verification/src/test/resources/group-temperature/v1/readings.jsonl)按[场景](../../build-verification/src/test/resources/group-temperature/v1/scenarios.json)逐支清空状态后重算。第一次 D1 到达等待 D2，随后两泵各取最近一次驱动端读数，(10 + 40)、(20 + 40)、(30 + 40) 分别除以 2。将构建生成的 `platform/build-verification/target/group-temperature-v1-actual.csv` 与[独立预期表](../../build-verification/src/test/resources/group-temperature/v1/expected.csv)逐行比较，包括等待和查证步骤。

另启独占 Kafka 4.1.2 单节点，使用 `GroupTemperatureToolIT` 的 `exercise`，分区 1，每秒最多 10 条。每支新建主题及 A、B 两个独立 JVM。下表是[实际生效顺序](effects.csv)，均与预期一致。温度单位为 ℃。

| 分支 | A | B | 判定依据 |
| --- | --- | --- | --- |
| normal | 25、30、35 | 无 | 100 等待，101～103 各生效一次 |
| replay | 25、30、35、35 | 无 | 重读 103 沿用 offset 3，104 在 offset 4 触发新结果 |
| beforeExpiry | 25、30、35、36 | 无 | 105 到达时 D2 年龄 14,999 ms，有效 |
| expiryRefill | 25、30、35、37 | 无 | 106 到达时 D2 年龄 15,000 ms，等待。107 补齐后用 32 和 42 求均值 |
| lostSecond | 25、30、35 | 无 | 102 的 30 已落地，A 第 2 笔查证受阻 |
| lostThird | 25、30、35 | 无 | 103 的 35 已落地，A 第 3 笔查证受阻 |
| addB | 25、30、35 | 35 | 102 后从 V3 切换为 V4，103 才展开 B |

[位置表](positions.csv)保留 33 次业务到达和 3 次同字节对照。独立主题的 103 依次为 SEND 0、REREAD 0、RESEND 1。对照分支只核对位点。按分支及别名取原始发送位置，依[工具约定](../../build-verification/README.md#单独发报运行目标和查证)重算 25 个 effectId，逐一核对实际请求、落地顺序、内容和最终查证。每个身份均为一次 PUT、一次生效。

两次故障均先观察到落地和一次未决，B 能独立查询。重启 A 后原身份仍为 BLOCKED，恢复查询后同一身份变为 CONFIRMED。交付表的 `duringFault` 来自故障期间报告，`confirmation` 来自最终报告。[重启与幂等反例](../../build-verification/src/test/java/io/gewu/platform/verification/GroupTemperatureToolTest.java)另验同身份同内容不重复生效、改内容返回 409、不同身份同内容分别生效。对账由独立计算驱动。测试完成后关停目标与 broker，已回收本轮 Kafka 卷。

## 五份契约如何交接

1. [数据流与测点](../data-stream-contract.md)按来源实例、分区、位置及采样子项区分读数。相同时间的两台泵分开保留，非驱动端可解析但不进入 G1。
2. [资产绑定](../asset-binding-snapshot.md)将 D1、D2 的 `properties.de` 分别经 `cp1de → bp101de → P101`、`cp2de → bp102de → P102` 汇入 G1。修订 2 加入 P103，仍可按修订 1 还原两泵。缺绑、类型或单位不符可定位，越权先返回 SCOPE_DENIED，不披露成员。
3. [计划与准入](../group-temperature-plan.md)按 groupId 做 KEY_BY，再经两条 FORWARD 边传递完整集合和逐泵等权均值。单值误接 `mean.collection` 返回 INPUT_EVENT_INCOMPATIBLE，指出错误边及缺失字段 `members`。本轮生成的固定计划正文 SHA-256 为 `77c5ae2690c5830b3bbce54c956c6dfe00d47f337e94c0ad585a87d343204688`，与锁定值一致。按[八项准入表](../group-temperature-plan.md#两次准入)复核，完整绑定可发布可启动。缺绑定、替换快照、SDK 不兼容、缺能力、撤权均阻断两阶段。资源暂满可发布、启动等待。流量未知时提示估算缺失，仍执行所有硬性检查。
4. [分区提交](../partition-commit.md)由控制服务核对原帧。提交未知只暂停受影响分区，查明确未提交、原请求已终止、许可及前驱有效且原材料齐备才重做。旧持有者迟到提交被拒。Redis 落后按原增量连续补齐，遇缺口停在可证边界。
5. [结果交付](../result-delivery.md)沿用冻结的目标绑定、身份及内容。结果未知时查原尝试，查实已生效只补确认，确证未生效才允许新尝试，内容冲突拒绝覆盖。两次丢响应的契约样例均为 3 次发送、3 次生效、3 次确认。此处验证 Java 契约及内存状态转换，持久化故障注入留给 M1。

## 单机复建的检查方法

使用[复建步骤与权限矩阵](../local-integration/README.md)中的版本和运行参数。MySQL、MinIO、Redis、Kafka、Nacos 和 Nginx 的文件摘要与 [#7 留存记录](../local-integration/rounds.json)一致。服务 JAR 由本轮候选版构建。先清理第一轮，再使用新凭据、新卷、新集群和新目标目录启动第二轮。以[本次报告](rounds.json)的 `rounds`、`cleanup` 和 `tools.sha256` 逐项复核，时间为 UTC。

复跑应使用隔离入站访问的测试机。此次主机未启用 Windows 防火墙，Nacos 内部端口可能监听通配地址。本轮仅给 Nacos 测试 JVM 附加临时 Java agent，将 JDK 17 的网络绑定限制到 IPv4 回环。启动后和服务注销后按进程核对全部 TCP 监听地址，数量另记在 `nacosLoopbackListeners`。未改变主机网络设置、发行包、四个服务或原联调断言。

第一轮 `4614fe3588b2` 完成回收后，第二轮 `c12ac185d387` 在新环境复跑。两个集群及主题实例 ID 不同，逐项结果如下。

| 检查 | 每轮实测 |
| --- | --- |
| MySQL、MinIO、Redis | 106 张 InnoDB 业务表，三个账号本库读写成功，12 次跨库操作返回 1142。包前缀读写删除成功，兄弟前缀读写均拒绝。两个 Redis 实例同名键独立，4 次交叉认证拒绝，余键 0 |
| Kafka | 分区 1 提交、中止、提交。协调器初始化期间客户端重试，随后确认位置和未提交视图均为 0、2、4，已提交视图为 0、4，两视图读至 EOF 6 |
| A、B | 各落地一次，错用对端口令返回 403，同身份异内容返回 409。分别重启后查回原回执，另一端保持可用 |
| Nacos | 两次采样均为 4 个回环监听。匿名读取返回 403，5 份配置回读并删除，4 个服务注册并下线 |
| Nginx | 入口和上游状态逐笔一致。无身份 401、只读上传 403、幂等接纳两次 202、写入和回读各 200，核对 147 字节，跨租户读取 403。包服务确认下线后读取返回 503 |

本轮只验证独占实例和 HTTP 代理，未测试共享集群细粒度授权、浏览器双源或正式运行恢复。

## M1 交接清单

**先统一真实运行的身份。** 以第二笔 30 ℃ 为例，下表几种位置分别服务于独立测试。只按温度或位置数字拼接会把不同运行误认成同一笔交付。

| 对照材料 | 位置和身份 | M1 核对点 |
| --- | --- | --- |
| [业务样本](../../build-verification/src/test/resources/group-temperature/v1/scenarios.json) | 别名 102，原文第 3 行 | 别名留在测试侧，保存每次发送的来源证明 |
| [本次 lostSecond 回放](positions.csv) | 分区 1、offset 2，集群与主题实例见该行 | 工具按 G1、目标及 Kafka 位置计算独立测试身份 |
| [固定计划](../../workbench-service/src/test/resources/group-temperature-plan/v1/plan.json)及[测点快照](../../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json) | plant-a、topic-instance-7、properties.de、mean.average、A 修订 7 | 冻结来源实例和字段路径，保留真实计划的节点与端口 |
| [恢复样例](../../build-verification/src/test/resources/partition-recovery/v1/lost-second.json) | plant、pumps-1、分区 0、offset 702、子项 de、mean.out、A 修订 7。阶段内输入位置 22，提交后下一位置 23 | 在真实运行中从同一计划、采样和目标绑定派生 triggerId、outputId、effectId。分别记录来源位置与阶段进度 |

以下检查留给 M1 实施和验收。

- [ ] **接入与资产**。从真实主题实例、流和解析修订生成采样身份。授权读取冻结快照，验证缺绑和跨空间拒绝、P103 新旧版本并存、引用持有及释放。
- [ ] **包服务与工作台**。安装并审核实际算子包，独立冻结真实包摘要及宿主证据。按[发布计划比较步骤](../group-temperature-plan.md#m1-发布计划复跑)导出规范正文和发布回执，核对字段、路由、状态格式、快照和目标。发布后撤权和容量变化在启动时重查。
- [ ] **Worker 与控制服务**。在持续输入上验证 G1 分组 MAP、全员有效、逐泵等权及同值新采样。注入提交未知、Redis 落后、恢复材料缺失和旧持有者迟到，逐阶段核对权威前缀、状态与交付责任。
- [ ] **输出适配器与验收方**。用真实执行路径驱动 A、B，保存原尝试及回执证明。按七分支独立对账，特别核对两次丢回执只补确认、102 完成后切换 V4 且 B 只收 103。实际交付采用契约身份，工具的简化 ID 需单独映射。
- [ ] **性能与运维**。复用单机隔离步骤，按相同窗口负载、拓扑和截止口径比较接管、结算、确认与回收。实时均温另测。新版页面、正式身份、跨主机恢复、稳态负载与生产容量分别留证。
