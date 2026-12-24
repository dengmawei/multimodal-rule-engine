# 运行图、节点证据与隔离对比

后续[百泵双来源、短窗口与代理联验](joint/README.md)补充了本页固定时序的验证范围。

[任务 #76](https://github.com/dengmawei/multimodal-rule-engine/issues/76)，2026-12-24 北京时间。基线 `50ecf4e`，[代码和用例 527241f](https://github.com/dengmawei/multimodal-rule-engine/commit/527241f7b22d7b12443faf2cd99d5d2742754efe)。Windows 11、Java 17.0.19、Maven 3.9.10、Node 24.14.1、Vue 3.5.46、Playwright 1.65.1、Chrome 159.0.8154.113。

## 变更范围与依赖

- 核过基于 `2bb8538` 的未合并工作区，未改动其文件。主线已有历史节点与实时链接隔离，补全了原帧查证前的字段校验与说明。沿用 [#56 只读画布](../../workbench-ui/src/graph/GraphCanvas.vue)、[#64 单条断言](../../workbench-ui/src/graph/trial-report.js)、[#74 失效原因和实际上游点](../point-impact/README.md)、[#45 首页与返回](../run-overview/README.md)和 [#69 原目标责任](../http-delivery/worker/README.md)。不改草稿、发布、权限、数据库或调度。
- 运行图仅从选中时刻的 `nodes/edges` 取节点和端口，选择端口可定位相邻节点。阶段队列、来源、分区和恢复是整条观测的证据，不按名字分派到单个节点。成员数较多时先列异常，可展开全部。没有冻结分母时仅列各状态数量。
- 既有控制服务 [GET /api/control/spaces/{space}/runs](../run-diagnosis/README.md) 提供均温观测。原帧与回执查询沿用既有 GET 参数，校验完整身份。只允许 UNKNOWN 且带原尝试的责任查证。切空间、换代、换事件、冻结或失去新鲜度时清理结果。确认回执后仍等权威投影更新，不提供生产重发。

## 待服务侧确认的可选字段

以下字段是[前端固定样本](../../workbench-ui/tests/pressure-diagnosis.mjs)的约定，未修改正式控制服务。部署时由服务完成授权和脱敏，不得依靠前端隐藏字段保护原始数据。旧响应缺省时禁用取样，不按最新草稿补值。

| 位置 | 读取和拒绝条件 |
| --- | --- |
| 当前行或历史行 | `expectedMembers` 是冻结成员数。自然到期沿用 EXPIRED。明确撤回用 INVALIDATED、`invalidReason` 和可选的 `cause.assetId/businessPointId`，缺原因时不能单独证实缺员首因。事件过期仍按未知处理。 |
| 节点与目标 | 正常节点可带 `reading.value/unit`，十进制字符串按原文显示。WAITING_PERIOD 的 `nextDueAt` 来自服务计划，不能按浏览器时间生成待发责任。逐目标 `waitMillis` 与阶段等待、运行段积压分列。 |
| 节点样本 | 仅实时且 `samplingAllowed===true` 时可点取样。读取当前与随后已有轮询中的 `sample`，用连续十进制位置、输入摘要、标量原文、单位和覆盖标志核对。15 秒或 8 条即止，重复位置不累加，主动停止、冲突、缺失或达到条数上限均不能通过。切换空间、图、操作、运行范围、版本、代次、机组、事件、节点、候选版或撤权时清空。 |
| 隔离结果 | `sample.trial` 由受信服务提供。图、节点、机组、输入摘要、位置、单位和候选版本须匹配。至少两个连续位置来自同一独立操作和范围。要求完整有效成员、正常计算、已提交、双方覆盖完整、隔离执行完成、无截断、无外写、引用已释放、每条一次且断言通过。页面核对数值原文，不执行第二次规则，不宣称验证了未观测时段。 |

## F4、F5、F6 页面样本

[浏览器用例](../../workbench-ui/tests/browser/run-monitor.spec.mjs)用回环 Vite 驱动实际 Vue 页面。[单测](../../workbench-ui/tests/unit/node-samples.test.mjs)覆盖身份错配、无分母、断档、候选版本混用、截断、外写、引用未释放、次数或值不同和残缺查证。四个时点属于 GB20 设计样本，未混用百泵 G2 的位置号。

| 操作 | 独立预期与页面结果 |
| --- | --- |
| 进入 GB20，冻结 [15 秒](missing-pressure.png) | P061 最后有效时间为 0 秒，满 15 秒到期，39/40，等待成员。另测[上游明确失效](invalidated-mobile.png)，同一席位被撤回，来源为 P061 / inlet。 |
| 切至 [16 秒](mean-pressure.png) | 按[分组算子验证](../../operator-examples/member-aggregation/verification.md)的输入，(39 × 0.80 + 0.40) / 40 = 0.79 MPa。画布显示 40/40，可从均值输出定位结果节点。 |
| 切至 [18 秒](period-pressure.png) | 计划在 20 秒，等待周期，尚无交付记录。历史视图不借用实时回执。 |
| 返回 [20 秒实时页](receipt-pressure.png) | A 已确认，B 待确认。只查 B 的原尝试 try-B，原效果 effect-B。见[请求摘要](pressure.json)。 |
| 选集合均值，启动取样并刷新 | [位置 1、2](comparison.png)的 V3 与隔离 V4 逐条相同。[位置 2、4](gap.png)缺 3，整体证据不足。[浏览器断言](../../workbench-ui/tests/browser/run-monitor.spec.mjs)核对提前停止和撤权清除，[请求摘要](sampling.json)记录刷新与写入次数。浏览器时钟推进 15 秒，不阻塞原页面刷新。 |

## 自动化验证和异常

- Maven 离线 verify 23 模块，905 项测试。前端类型检查、生产构建、178 项单测通过。相关 Chrome 回归首次 72 项通过。输出配置用例的 Vite 固定端口 58659 被占用，启动失败 1 项，另 2 项未执行。环境释放后单独重跑原文件 3 项全部通过。合计 75 项，未运行其余页面全套回归。合入 [#90](https://github.com/dengmawei/multimodal-rule-engine/pull/90) 后在 `f41850f` 重跑生产构建、183 项单测和运行监控 19 项浏览器用例，均通过，包含撤权和交接确认。
- [自动化摘录](verification.txt)列出用例与结果。样本服务只证明页面呈现、权限门和请求范围。位置由夹具推进，缺口按不确定处理。

## Worker 专项

- [MemberPipelineIT](../../operator-examples/member-aggregation/src/test/java/io/gewu/platform/worker/host/MemberPipelineIT.java) 3 项通过。实际包服务与 Worker 加载算子，用注入行回调推进 GB20，14.999 秒 40/40 为 0.7975，15 秒 39/40 无结果，16 秒 40/40 为 0.79 MPa。未验证无输入时自动失效。
- [HttpDeliveryIT](../../worker-service/src/test/java/io/gewu/platform/worker/commit/HttpDeliveryIT.java) 与 HttpDeliveryTest 共 8 项通过。Kafka 4.1.2 和回环 HTTP 双对端独立运行。复制[独立核验脚本](../http-delivery/worker/verify_receipts.py)到本轮 `platform/worker-service/target/http-isolation` 后执行。A 的 4 次请求确认 4 笔，B 的 8 次请求确认 3 笔。对比 JSON，[A](../http-delivery/worker/peer-A.json)、[B](../http-delivery/worker/peer-B.json) 和 [rounds 数组](../http-delivery/worker/rounds.json)与归档逐项相等。未将接收端记录拼接为 GB20 或浏览器请求。

## 复跑

在仓库根目录执行以下命令。Maven 与 npm 使用本机缓存，Chrome 由 Playwright 调用。设置 `GEWU_JOURNAL_KAFKA_LIBS` 指向专用 Kafka 4.1.2 依赖目录。代理环境需按[均温联验](../run-diagnosis/README.md)准备回环服务和独立的空目录。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -ntp -o -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci --offline --no-audit
npm.cmd run build
node --test --test-concurrency=2 tests/unit/*.test.mjs
$env:RUN_EVIDENCE="$env:TEMP/fe13-regression"
node node_modules/@playwright/test/cli.js test run-monitor.spec.mjs home.spec.mjs assets.spec.mjs rule-trial.spec.mjs outputs.spec.mjs debug-workspace.spec.mjs graph-temperature.spec.mjs
Pop-Location
mvn.cmd -B -ntp -o -f platform/pom.xml -pl operator-examples/member-aggregation -am -Pmember-pipeline test '-Dtest=MemberPipelineIT' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -B -ntp -o -f platform/pom.xml -pl worker-service -am test '-Dtest=HttpDeliveryTest,HttpDeliveryIT' '-Dsurefire.failIfNoSpecifiedTests=false'
& $python -B -X utf8 platform/build-support/local-integration/run_diagnosis.py --mysql $mysqld --kafka $env:GEWU_JOURNAL_KAFKA_LIBS --nacos $nacosJar --nginx $nginxExe --minio $minioExe --output $evidence
```

## 代理联调

第一轮控制进程在绑定监听端口前退出，脚本清理临时目录后无法判定原因。第二轮 Nacos 发布公共配置后在 20 秒内未收敛。均未执行到业务验收，未计通过。重跑时在原启动调用外打印脱敏的异常类型与原因，保留原超时和校验。

第三轮确认控制服务 MyBatis 扫描到了 Worker 的 `RawKafkaMessageMapper.xml`，ClickHouse 模板无法作为 MyBatis 映射解析。原联调脚本将 Worker 的整个 classes 目录加入控制进程。改为只在独占目录内打包并加载 Worker 的 174 个 class 文件，未修改生产制品、SQL 或校验条件。

第四轮控制服务注册成功。建图核对 0 秒及 90 秒两个拒绝场景后，恢复 15 秒时规划返回 `NODE_RESOLUTION_UNAVAILABLE`，原脚本中止，不计通过。

第五轮在新目录重跑成功。浏览器加载合入 #90 后的生产构建，使用[修复后的诊断宿主](https://github.com/dengmawei/multimodal-rule-engine/commit/c225478c6f0318758b4e13fc05064a086c8f6f48)。Chrome 经 Nginx 访问四个实际服务，独占 MySQL 8.0.46、Kafka 4.1.2、MinIO 和 Nacos 2.5.2。测试宿主在控制进程内登记均温分区并驱动受控时序。V4 发布元数据由宿主提供，V3 实际运行。只归档脱敏运行记录和诊断截图。

| 观测 | 结果 |
| --- | --- |
| [缺员](proxy/MISSING.png)与[返回首页](proxy/home-return.png) | P101 满 15 秒到期，第 2 帧已提交。返回后版本、节点、事件和筛选保留。四次进入详情都核对了选中节点和端口，正式接口未授予取样权限。 |
| [等待发布](proxy/PENDING.png)与[丢回执](proxy/UNKNOWN.png) | 第 3 帧已提交。A 生效后丢回执，先查仍未知，恢复后查原尝试获得确认。对照[浏览器记录](proxy/browser.json)与[重开日志、独立对端](proxy/journal.json)，运行接口 12 次均为 GET。独立接收端一次写、一次生效、三次查同一效果，含协调器查证。 |
| [执行失败](proxy/FAILED.png)与拒绝路径 | 采样时间回退，偏移 3 未提交，此前第 3 帧及已确认回执保留。无凭据、无权限、跨租户、替换尝试、重复参数均被拒绝。 |

## 后续交接

[#64](https://github.com/dengmawei/multimodal-rule-engine/issues/64) 和 [#45](https://github.com/dengmawei/multimodal-rule-engine/issues/45) 仍开放，[#74](https://github.com/dengmawei/multimodal-rule-engine/issues/74) 和 [#69](https://github.com/dengmawei/multimodal-rule-engine/issues/69) 已关闭。C51、C52、C53、C69 是计划代号。尚缺同一正式运行链的失效传播、跨规则事件与订阅、授权限时采样和隔离双版本执行证据。需服务侧确认可选字段与授权边界，补测未授权数据不下发、短窗口实际覆盖和外写计数、跨机接管、多目标并发和两种部署。FE15 需用同批冻结成员、输入、运行与回执贯通四个时点。保留 #76 待联验，未作生产准入或人工签收。
