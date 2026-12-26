# 正式采样多分区换版与逆向接续

2026-12-26 北京时间。[任务 #120](https://github.com/dengmawei/multimodal-rule-engine/issues/120) 的[位置和责任清单](baseline.md)先于实现提交，基线为 `7ddc8f3`，清单为 `f1abd02`，受测代码为 [0a11b6d](https://github.com/dengmawei/multimodal-rule-engine/commit/0a11b6d427048692287f2239586c3b9064869c12)。关联 [#113 压差发布](../release/README.md)、[#115 点订阅](../../point-subscriptions/README.md)、[#105 交接报告](../../transfer-report/README.md)。

## 接入条件和决定

- 按[配置说明](../../../config-examples/README.md)设置正式 Worker 的分区数。每个阶段沿用一份被动算子装配，多个逻辑分区独立持有提交许可。单分区保留原 Unit ID。多分区按资产 ID 的 Java 字符串哈希取非负余数，所有阶段使用相同桶数。宿主须按 `SamplingActivation.routes` 分派来源，对每个许可调用 `PreparationLedger.attach` 登记原分区日志。日志由数据通道保管、关闭，装配关闭只移除登记。
- 发布和运行分别持有包和快照。运行中重新发布相同的写点依赖沿用原生产者，原发布的建点意图不重复执行。切换以稳定节点 ID 比较两份计划及实际读写依赖，仅支持同拓扑、相同状态和绑定，输出配置可以变更与图修订对应的版本。变更计算、策略、端口、包、目标、绑定或分区布局时没有自动迁移。新候选必须重新取得运行引用。逆向目的地取上次正向交接保留的版本。
- `POST /api/control/spaces/{space}/runs/{operation}/commands` 接受 ACTIVATE 和 ROLLBACK，沿用原运行、控制修订、版本、代次及请求 ID。先完成被动准备，再用固定会话的 `POST /internal/worker/sampling-boundaries` 封住每个日志的计算和交付追加。只读观测不传候选。控制事务锁定规则行，复核修订和有效期，一次写入封存段、完整新许可、切点证明摘要及命令决定。准备失败关闭候选并解除本轮冻结，STOP 先提交后迟到的准备不可激活。
- 原请求 GET 只核对或补装仍有效的原决定。Worker 按整组摘要逐日志登记新代次，全部完成才允许新追加。日志追加未知时封存该会话，不能从本地旧头推断失败或重发，须按原日志和控制决定恢复。重新接管要从原始版本首切点回放。状态键、点序号、订阅游标及交付效果不重建。输出状态沿用首次受核准版本的摘要，实际投递校验当前版本。
- 回执 `partitions` 按阶段和逻辑分区给出十进制接续位置与原帧摘要。工作台仅在服务声明 `partitionReceipt` 时开放多分区命令，拒绝缺失、倒退或重复分区的回执。旧单切点接口保持兼容。提交序号在日志内连续，页面展示段内相对序号。提交和接管相互独立，本轮未提供接管上界。
- 原 HTTP 目标保留原效果、载荷摘要和尝试。换权后旧交付器失权，宿主以新许可重新连接原目标，绑定不符时拒绝。控制观测只列未结项与每个目标各代次最近一次确认。查询不触发外发。回退前仍有未知尝试时拒绝，按原尝试查证后重新评估。

## 同一运行的接口与页面

| 路径 | 本轮记录 |
| --- | --- |
| F3 发布和写权 | 在 [V3](v3-plan.json) 运行中发布 [V4](v4-plan.json)。[切换前](activate.json)和[页面](activate.png)核对同一运行。Chrome 仅发一次 [POST](activate-submit.json)，拦截已返回的响应后按[原请求 GET](activate-query.json)查到相同决定，[确认 12 个分区](activate-confirmed.png)。[12 个旧许可](fenced.json)均被拒绝 |
| F4 测点与订阅 | P101 独立下游 [首次确认 1，跨版接续 2、3](subscription.json)。[模拟改绑](incompatible-fixture.json)将原图的来源引用替换为另一摘要，双向比较拒绝。运行时故障注入只修改夹具导出，重新核权得到 GRAPH_PLAN_CHANGED，V4 头不变。未改动实际资产绑定 |
| F5 未知与回退 | [未知回执](unknown.json)时[页面阻断](unknown.png)，控制端也拒绝回退。查到原尝试后核对[封存段](rollback.json)与[预计位置](rollback.png)，[回退回执](rollback-submit.json)和[确认页](rollback-confirmed.png)均为 V3 第三代。核对[逆向起点](reversed.json)与[回退后页面](reversed.png) |
| 后续与停止 | V3 实际续算两分区首条后核对[结算投影](settled.json)、[归档请求](archive-requests.json)、[通知请求](notify-requests.json)。[发布、启动、拒绝及并发停止记录](commands.json)中停止先提交，迟到激活被拒绝，代次仍为 3 |

## 复跑

Windows，Java 17、Maven 3.9.10、Node 24、Chrome、Python 3.11。按[本机联调说明](../../local-integration/README.md)准备依赖，在 platform 目录运行。输出目录须不存在。使用全新回环 MySQL 8.0.46、独占 Kafka 4.1.2 和两个回环 HTTP 接收端。真实凭据不入库。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
mvn.cmd -o -B -ntp verify
python -X utf8 operator-examples/result-output/package-operator.py
Push-Location workbench-ui
npm.cmd ci --no-audit --no-fund
npm.cmd run build
node --test --test-concurrency=2 tests/unit/*.test.mjs
node node_modules/@playwright/test/cli.js test --workers=1 run-monitor.spec.mjs transfer-archive.spec.mjs graph-temperature.spec.mjs --grep '交接|归档|激活权限'
Pop-Location
python -B -X utf8 build-support/local-integration/pressure_release.py --transfer --mysql $mysqld --kafka $kafkaLibs --output target/transfer-result
```

[联调驱动](../../../build-support/local-integration/PressureRelease.java)在同一进程使用真实控制服务、Worker 准备账本和算子包。[数据通道](../../../build-support/local-integration/TransferChannels.java)使用合成报文，独立日志从业务位置 52、37 开始，未生成之前的历史。[Chrome](../../../workbench-ui/tests/acceptance/sampling-transfer.mjs)挂载实际 RunControls 和 TransferReport，观测由控制服务导出，命令经回环桥访问 Spring MockMvc 控制器。身份、工作台导出、包授权与 Worker 传输为测试适配，准备证明和交接报告按正式契约核对。与历史固定响应或整套代理实测分开记录。

## 复核结论及交接

[构建和测试摘要](checks.txt)记录全量 23 模块、961 项测试通过，工作台生产构建通过，保留 Vite 分块体积告警。前端单测 212 项、Chrome 交接专项 7 项通过。另从空库运行 MySQL 采样准入专项，16 条历史命令与许可核对通过。定向回归与全量有重合。另用 `python -B -X utf8 docs/sampling/transfer/check.py` 可离线核对本目录，传入新输出目录可复核复跑结果。

- 每阶段 p0 和 p1 在 V3 处理 52、37 后分别从 53、38 接续。V4 的 P101 压差仍为 0.75 MPa，notify 的 p0 第 53 条只提交状态，其他阶段照常计算、写点和归档。p1 没有新版输入。全部六个阶段的回退起点为 54、38，各自的原帧摘要均与封存段和命令一致。
- 归档 5 次 PUT，通知 4 次 PUT、1 次 GET，9 个独立效果均确认。未知通知的 GET 与原 PUT 尝试标识相同。原始样例采用模拟的 A、B 和 P061，本轮采用已发布两泵图的 archive、notify 和 P101、P102，未变更目标集合。旧绑定和状态依赖变化保守拒绝。
- 开发中默认 Python 缺少依赖，首次建库探针提前读空规则头，首版样本误带 V1 输出，增量联调也曾优先加载旧契约 JAR。分别改用隔离环境、读取初始控制修订、按实际修订重编译输出并保持原状态摘要、优先使用本次编译的契约。失败轮次均未计通过。
- 后续 C56、C57 可复用双分区位置和回执核对。未覆盖跨机接管、切换中单个 Kafka 授权追加失联后的人工恢复、生产凭据、真实厂商目标、持续负载、全服务与双模式代理。未做生产发布，也未变更表结构。
