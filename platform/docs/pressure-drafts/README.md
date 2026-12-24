# 批量范围、独立草稿和模板升级

[#103](https://github.com/dengmawei/multimodal-rule-engine/issues/103) · F1、F2 · 基线 `dc559fc` · [服务及联调用例 ef96d90](https://github.com/dengmawei/multimodal-rule-engine/commit/ef96d90)

## 从授权目录建立批次

接口均以 `/api/workbench/spaces/{space}` 为前缀，沿用工作台 Bearer 和图读写授权。机组与测点归资产服务，图修订、审计和回执归工作台。范围参数只表达草稿意图。实际运行还需要算子、计划、正式写权和发布准入。

1. 按授权目录的组 ID 和修订调用 `POST /pressure-preflight`。以下为补绑之前的请求样本。机组的 `seconds:null` 表示跟随方案默认 15 秒。每个显式机组周期和单泵周期只接受 15、20、30 秒。
2. 检查 `total`、`ready` 和逐泵 `issues`。直报、缺绑、角色缺失、设备或流不一致、类型或单位不符、重复点都不能用于生产。存在未排除的问题或选中生产成员为零时返回 `scope:null`。即使排除，问题仍在报告中。
3. 由用户明确排除或完成补绑后重新预检。补绑 P061 后重读资产目录，把 pressure-G2 的修订更新为 2，再把 `excluded` 设为 `["P062"]`，`overrides` 设为 `[{"id":"P061","seconds":30}]`。删除这条覆盖后 P061 跟随机组为 20 秒，保留此条但将秒数设为 null 表示显式恢复 15 秒。同值覆盖与继承的来源仍然不同。
4. 把返回的 `scope` 作为 `editorStateJson.pressureScope`，按原保存协议提交 `POST /graphs/{graph}/saves`。沿用当前标题、图、其他编辑字段、预期修订和保存 ID。也支持[现有页面](../../workbench-ui/src/graph/batch/PressureBatch.vue)自行构造相同范围。保存时服务端重查目录，逐一核对分组、实例和点修订、周期、来源、显式排除与可选生产组。不能通过移除整组或删字段静默丢掉既有生产成员。回执未知时先查原 `graph-save-requests/{saveId}`。
5. `GET /graphs/{graph}/revisions/{revision}/pressure-changes/from/{before}` 对照两份已保存快照，返回 `added/removed/changed` 三组资产 ID。成员比较包含组、点与绑定修订、实例修订、周期和来源。比较不读取今天的资产覆盖历史。

```json
{
  "sources": [
    {"id":"pressure-G1","revision":"1","seconds":null},
    {"id":"pressure-G2","revision":"1","seconds":20}
  ],
  "split":true,
  "excluded":[],
  "overrides":[]
}
```

## 部分成功和查证

每个已保存图修订就是一份不可变批次清单。以 `pressureScope.plans` 的原始顺序从 0 起编号。统一方案只有第 0 项，拆分方案按实际生成的每份计划建图。每个地址都支持空体 POST 创建和 GET 查证，例如 `/graphs/{graph}/revisions/2/pressure-drafts/0`。

- 幂等范围为租户、组织、空间、服务身份、操作者、来源图、修订及项号。成功返回 `requestId/sourceGraphId/sourceRevision/index/graphId/resultRevision`。命令预占、原图修订锁、子图 R0、图审计和回执使用同一工作台事务。每项独立提交，重放先读原回执。
- 成功项不能因其他项失败而删除或重建。连接中断或 503 时先 GET 同地址，404 仅表示尚无该身份可见的已提交回执，可能仍在提交。必要时仅用同一身份重试原地址。新建时重新核对完整范围，目录变化或来源图已更新时须回到原清单核实差异，不能把剩余成员当成一个新批次。
- 子图只携带对应组的范围，保留本组排除项和已确认的生产组。初始状态为 `PARTIAL`，无算子、目标、授权、执行计划或调试依据。原图不被推进。授权目录与工作台之间没有跨库锁，运行前仍须按实际冻结资源重新准入。
- 新接口可供批次客户端独立调用。现有页面仍按原路径保存整份范围，创建资产组和创建独立子图是分开的动作。调用示例见[代理验收脚本](../../workbench-ui/tests/acceptance/pressure-batch.mjs)。

## 模板修订

[三方比较](../../workbench-ui/src/graph/batch/template-upgrade.js)读取原始来源、上次采用的参数修订、本地值及当前发布版。保存新选择时服务端核对来源、版本前进方向、活动状态、原包与参数节点。选择 `local` 保留合法本地值，`latest` 采用新版默认。现有均温包只接受 15000 ms，两项合法结果相同。压差周期 15/20/30 秒不能用来扩大均温包范围。升级不改写原始模板修订。已采用的选择可原样延续。

另存沿用整图试算、审阅、另存草稿和显式发布。整图有效、试算通过、图修订、计划指纹、报告与审阅身份必须一致。只从白名单重建公开声明和精确包，实例需重新绑定资产与目标。当前支持另存的是可重建的均温链，空的压差范围草稿没有另存资格。

| 响应 | 处理 |
| --- | --- |
| 400 INVALID_GRAPH_REQUEST | 核对字段类型、结构和命令体 |
| 401 / 403 | 重新鉴权和确认读写范围，禁止拿其他人的回执当作自己的结果 |
| 404 PRESSURE_ITEM_NOT_FOUND / PRESSURE_RECEIPT_NOT_FOUND | 前者核对项号，后者按原项查证 |
| 409 PRESSURE_SCOPE_CHANGED / GRAPH_REVISION_CONFLICT | 重新读取目录或原图，重新核对差异 |
| 409 PRESSURE_REMOVAL_UNCONFIRMED | 检查旧成员，不可省略原组来缩小范围 |
| 409 TEMPLATE_DISABLED / TEMPLATE_REVISION_CONFLICT / TEMPLATE_REVIEW_STALE | 重新读取模板或试算依据，保留本地草稿 |
| 422 PRESSURE_SCOPE_INVALID / TEMPLATE_PARAMETER_INVALID / TEMPLATE_TRIAL_REQUIRED | 修复范围、参数或补齐通过的整图试算 |
| 503 ASSET_SERVICE_UNAVAILABLE / GRAPH_RESULT_UNKNOWN | 保留输入及原请求身份，查证写入结果 |

## 实测与差异

2026-12-24，Windows、Java 17.0.19、Maven 3.9.10、Node 24.14.1、Chrome 159.0.8154.113、Python 3.11。代理轮使用 `ef96d90` 的服务与前端生产构建，百泵用例更新到 [78685db](https://github.com/dengmawei/multimodal-rule-engine/commit/78685db)。MySQL 8.0.46、Kafka 4.1.2、MinIO、Nacos 和 Nginx 均为独占回环实例，浏览器没有拦截代理请求。只在临时 Nacos 指定整图预算 60000 ms，未证明默认 30000 ms 在同样负载下稳定通过。

- **本地构建**　离线 Maven verify 的 23 个模块及 937 项测试通过，失败、错误和跳过均为 0。前端类型检查、生产构建和 203 项单测通过。Vite 提示部分包超过 500 kB。
- **固定响应**　`rule-trial.spec.mjs` 的 7 项 Chrome 回归通过，含部分组创建冲突、回执丢失、失权、修订漂移、三方选择与撤销。这里的可变模板范围只用于测试。
- **F1 真实目录**　[首次预检、修订变化与逐项回执](batch.json)记录 100 台中 98 台可用，P061 缺出口、P062 直报，服务未产生缩水方案。明确排除两台后保存 R1，补绑 D061.outlet 后原图逐字段未改。首轮脚本仍提交 G2 修订 1，预检返回 409。复跑保留旧修订拒绝断言，使用回读的 G2 修订 2 后通过。
- **F2 真实草稿**　[修订与周期](draft.json)显示 R2 新增 P061、移除 0 台，另有 38 台改为机组继承。15、20、30 秒分别为 60、38、1 台。页面清除 P061 覆盖回到 20 秒，显式恢复默认回到 15 秒。[资产回读](groups.json)核实 198 项绑定、统一 99 台、拆分 60 和 39 台，消费分母仍为 60 和 40 台。旧图修订、点修订失配和缺端口见[计划解释拒绝](rejections.json)。
- **部分成功**　创建第 0 项后用只读身份提交第 1 项得到 403。原操作者能回查第 0 项，其他编辑者查不到。第 1 项尚无成功回执，父图未变。原操作者并发重试第 1 项取得相同子图，重放第 0 项也命中原子图。两份 R0 回读[按项还原](scope.json)与 R2 的范围逐字段一致。本轮未在真实事务提交瞬间断网。
- **真实模板**　[重启回读](scenario-restart.json)与[验收步骤](../../workbench-ui/tests/acceptance/scenario-templates.mjs)核对单节点、首样本等待均无另存资格，整图输出 25、30、35 ℃，重跑后旧审阅失效。R1、R2 分别发布，伪造来源、原版、目标修订或选择均被拒绝。三方升级拒绝保留本地 20 秒，采用新版默认 15 秒后保存有效。重启仍保留 R1 来源与 R2 参数选择。两组计划、快照独立，停用拒绝新套用，另存不复制目标、调试授权或私有字段。

### 与 [#89](https://github.com/dengmawei/multimodal-rule-engine/issues/89) 和 [#87](https://github.com/dengmawei/multimodal-rule-engine/issues/87) 联验

同步 main 的 [#110](https://github.com/dengmawei/multimodal-rule-engine/pull/110) 和 [#111](https://github.com/dengmawei/multimodal-rule-engine/pull/111) 后，全量离线 `mvn.cmd -o -B -ntp -T 2 verify` 再次通过，23 个模块、944 项，失败、错误、跳过均为 0。此轮 JVM 选项为 `-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m`。在 [d2969c4](https://github.com/dengmawei/multimodal-rule-engine/commit/d2969c4) 上使用两份真实 R0 子草稿还原的范围。两轮分别按[独立来源](local.json)和[混合来源](hybrid.json)核对页面提交的生产成员、198 项点绑定、排除项和生产组成员，再把还原范围传给 Java 探针。两轮加固定缺口窗口共 3 项 Chrome 回归通过。

- 生产 99 台，P062 保留直报，统计分母 60 和 40。GB20 在 14.999、15、16 秒分别有效 40、39、40 台，恢复后均值为 0.79 MPa。目标 A、B 各生效一次。B 一次 PUT 后原尝试两次 GET 查证，未重发写入。
- 机器上并行运行服务与管道测试时，首次 FieldPipelineIT 返回 PLANNING_TIMED_OUT。单独复跑原时限通过。同步 #110 后探针首轮缺少 Awaitility，未完成 Kafka 就绪检查。[修复](../../workbench-ui/tests/acceptance/pump-journey/compile.py)从 Worker 的 HttpDeliveryTest 实际类路径补入 Awaitility 和 Hamcrest，保留主题分区、副本和原断言。同步后 68 项定向 Java 测试通过。另以 `-Dsampling.trial.joint` 运行 SamplingTrialsTest 和 SamplingTrialJointIT 共 6 项通过，含 Worker 激活许可、隔离回调和正式提交保护。各轮有重合，不累计。
- #89 用真实算子、回环 Kafka 日志和 HTTP 接收端。来源流、目录与运行接口、时间推进及订阅转换由测试提供。代理样本缺出口，双模式页面样本缺入口，来源组名也不同。仅跨样本传递并核对生产成员与点的身份、绑定修订，未证明真实外部采集、15/20/30 秒正式调度或生产系统自动恢复。
- 两套隔离代理均取自合入 #110、#111 前的构建，未在同步后重新部署。后续完整双模式代理、实际批量发布、分区接管及外部目标验收仍需在授权环境完成。本轮未访问共享数据库、生产集群或外部接收端。

## 复跑

按[隔离环境说明](../local-integration/README.md)准备工具。以下在 `platform` 运行，`$py` 指向本机已装依赖的 Python，`$services` 使用[百泵代理参数](../pressure-batch/README.md#复跑)，`$batch`、`$scenario`、`$linked` 分别为仓库外尚不存在的绝对路径。临时库、主题、桶前缀和 Nacos 实例由脚本创建并回收。每条成功后再继续，建议串行运行。

~~~powershell
$env:MAVEN_OPTS='-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp verify
Push-Location workbench-ui
npm.cmd ci --offline --no-audit --no-fund
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- rule-trial.spec.mjs
Pop-Location
& $py -B -X utf8 workbench-ui/tests/acceptance/pressure_batch.py @services --explain --output $batch
& $py -B -X utf8 build-support/local-integration/scenario_templates.py @services --planning-budget-millis 60000 --output $scenario
~~~

使用[百泵联合验证步骤](../pump-journey/linked/README.md#复跑)准备 Kafka 4.1.2 的 `GEWU_JOURNAL_KAFKA_LIBS`、算子包、两项管道测试、Worker 的 HttpDeliveryTest 及 `compile.py`。在 `workbench-ui` 中使用本轮两个子草稿的并集。若使用其他样本，须另外记录来源。

~~~powershell
$env:PUMP_BATCH_SCOPE=Join-Path $batch 'scope.json'
$env:PUMP_JOURNEY_EVIDENCE=$linked
$env:PUMP_JOURNEY_LINKED='1'
node node_modules/@playwright/test/cli.js test pump-journey.spec.mjs
~~~
