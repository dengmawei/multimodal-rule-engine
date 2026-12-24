# 同一草稿的计划解释与影响定位

[F2 · #83](https://github.com/dengmawei/multimodal-rule-engine/issues/83) · 2026-12-24 · 基线 `4f7aff9` · [服务与测试 3cc533d](https://github.com/dengmawei/multimodal-rule-engine/commit/3cc533dd0431f57d64e0c49bb539c76a50efc445)

## 表单与画布接口

`POST /api/workbench/spaces/{space}/graphs/{graph}/plan-explanation` 沿用 [plan-preview 的五字段请求](../sampling/compilation/README.md)。需要当前空间的图写权限和 Bearer 身份。前端在同一编辑序列上提交一次就能得到预览和解释。已有的预览、保存和打开接口维持原格式。服务端不保存本次解释，不创建引用，不授予运行或输出权限。

```json
{
  "saveId": "preview-empty",
  "expectedRevision": "0",
  "title": "循环泵压差",
  "graphJson": "{\"nodes\":[],\"edges\":[],\"terminals\":[]}",
  "editorStateJson": "{}"
}
```

| 返回字段 | 使用方法 |
| --- | --- |
| `preview` | 与原预览同形。本次按规范化原文编译，不信任布局中的计划或修订。两入口共用 `graphId`、`revision`、`saveId` 与本地编辑序号。丢弃迟到响应。布局和名称进入 `inputFingerprint`，不改变已验证的执行语义 |
| `baselinePlanFingerprint` | 本修订冻结计划指纹。无冻结材料时为空，此时不能把空影响列表解释为历史无影响 |
| `links[]` | 按 `edgeId` 和两端 `nodeId + portId` 恢复连线。展示角色用 `sourceRole / targetRole`，下游要求见 `requiredFields`。按源节点和输出端口取 `preview.analysis.nodes[].ports[].fields`，保留分支 kind、路径、类型、含义、单位与精确输出规格。继承端口见 guidance.inheritedInputPort |
| `firstBlocker` | 无错误时为空。错误保留 code、nodeId、edgeId、portId、fieldPath。服务不可用优先，同类沿编译顺序，级联阻断最后。完整诊断仍在 `preview.analysis.diagnostics` |
| `impacts[]` | 对照冻结的原线与消费端要求。按原 `edge` 和 `fields` 定位，`affectedNodes` 含原直接消费者与其可达下游。属于可能影响范围，实际阻断以本轮诊断为准 |
| `inputs[]` | 本次有效计划中测点源的节点、机组、对象分母和业务点绑定。相同点出现在多个源时按节点分开。失权或编译失败时不回填历史绑定 |
| `pressureScope` | 仅在编辑器带有[百泵方案](../pressure-batch/README.md)时读取授权目录。groups 给出消费组修订、完整分母与生产数。producers 逐泵给出两个业务点、周期秒数与来源。excluded 保留明确排除的对象。周期与选取来自编辑方案，目录核对成员、角色、实例和绑定修订，已建生产组另核对成员和修订 |

`CONNECTED` 仅表示两端身份、方向和上游输出已恢复，仍要核对契约和诊断。`INVALID_ENDPOINT` 表示拓扑身份缺失或不唯一，`PORT_MISSING` 表示端口消失或方向不符。发现或输出证据不足时为 `UNRESOLVED`，不能自动删线。原边消失或身份不唯一记为 `EDGE_LOST`，同 ID 改接为 `EDGE_CHANGED`。只有已解析的输出缺少原输入要求的公共字段才记为 `FIELD_REMOVED`。编辑器中的显示名、字段标签和数组位置不能用于重接。

- HTTP 200 返回编译状态。空图 `PARTIAL / GRAPH_EMPTY`，语义失败 `INVALID`，上游调用不可用 `FAILED`。后三者均无可执行计划。仅有范围的空图也能核对生产与消费对象。
- 403 `ASSET_SCOPE_DENIED` 拒绝读取范围。409 `GRAPH_REVISION_CONFLICT` 要求重读原图，编译期间发生并发提交也会拒绝。409 `PRESSURE_SCOPE_CHANGED` 要求重新预检。422 `PRESSURE_SCOPE_INVALID` 表示分组、排除、点对或参数不一致。502 `ASSET_DIRECTORY_INVALID`、503 `ASSET_SERVICE_UNAVAILABLE` 不得当作空目录。
- 沿用原有控制服务发现和请求超时，目录读取限 1 MiB，单次请求最多读取一份当前空间目录。范围与已编译源独立显示，目录读取与图保存没有跨服务事务。没有调整数据库、规划许可、布局存储、运行时或生产页面。跨组重复泵拒绝，不推断独立贡献或 SUM 权限。

## 离线样本

[八节点原图](../sampling/compilation/draft.json)使用本地算子，包、资产、目录、身份与修订由 [SamplingCompilationTest](../../workbench-service/src/test/java/io/gewu/platform/workbench/graph/application/SamplingCompilationTest.java) 构造。样本不能作为安装或授权材料。

| 操作 | 独立预期 | 返回对照 |
| --- | --- | --- |
| 反转节点、边顺序，改规则名称，给两节点相同显示标签 | 指纹一致，八条线保留，源为一台泵两个角色 | [改名响应](samples/renamed.json)与原预览逐字段一致，无影响项 |
| 从 calc 的 formulas 删除 dp | point 与 group 消费 dp，http 只用 mid | [删除响应](samples/removed.json)首因是 group.member 的 INPUT_FIELD_MISSING，直接影响 group、point，间接影响 stats、summary。恢复原图后响应一致 |
| 将 outlet 端口改为不存在的 ID，模拟分析期间并发保存 | 不按名称或位置补线，不能复用旧响应 | 分别得到 EDGE_SOURCE_PORT_NOT_FOUND、GRAPH_REVISION_CONFLICT |

## 复跑

在 Windows 11 的 `platform` 目录运行。使用 JDK 17.0.19、Maven 3.9.10、Node 24.14.1、Python 3.11.9。按[本机隔离联调说明](../local-integration/README.md)安装 Python 依赖，将下列变量设置为独立工具的路径。脚本只接受本轮临时目录和本地程序，不接受已有数据库连接。完整验证会生成接下来需要的四个均温包。

~~~powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:TEMP = (New-Item -ItemType Directory -Force target/graph-tmp).FullName
$env:TMP = $env:TEMP
mvn.cmd -o -B -ntp verify
Set-Location workbench-ui
npm.cmd ci --prefer-offline --no-audit --no-fund
npm.cmd run build
npm.cmd test
python -B -X utf8 tests/acceptance/pressure_batch.py --explain --mysql $mysqld --kafka $kafkaLibs --nacos $nacosJar --nginx $nginx --minio $minio --output $newEvidenceDirectory
~~~

在 `workbench-service/target` 中按 JSON 内容核对 `graph-renamed.json`、`graph-removed.json`。[联验入口](../../workbench-ui/tests/acceptance/pressure_batch.py)用临时 Nacos 将整图累计预算设为 60 秒，保持单次调用超时和产品默认值。Chrome 加载 Nginx 上的生产构建，[浏览器断言](../../workbench-ui/tests/acceptance/plan-explanation.mjs)使用同一代理查解释接口，不拦截响应。

首轮均温图改名后计划匹配，解释未返回成员，分母断言失败。均温计划仅冻结依赖摘要。[修正 75b82dd](https://github.com/dengmawei/multimodal-rule-engine/commit/75b82dde42cc74be6fb2f171b9b0edbdfbe51602)按本轮实际交给节点解析的授权资源读取成员，增加 G1 两台泵的回归断言。第一次联验未计入通过。

## 本机真实代理与持久化

最终联验用[同步主干后的 fa55188](https://github.com/dengmawei/multimodal-rule-engine/commit/fa55188fdd9f09ca64e828110bf0c5f2c0c7e63f)。隔离 MySQL 8.0.46、Kafka、MinIO、Nacos、包服务、Worker、控制服务、工作台与 Nginx 均由本轮创建。Chrome 159.0.8154.113 的[浏览器录屏](proxy/canvas.webm)记录生产页面上的操作。接口断言由 Playwright 使用本轮身份单独发送，页面尚未接入解释接口。

1. [草稿回读](proxy/draft.json)从 R1 的 98 台开始。补绑 P061 后核对 R1 不变，显式排除 P062 后选按组拆分，创建两组再保存到 R2。[核对窗口](proxy/split.png)显示 99 台、198 项。另建统一组，未用它覆盖 R2。
2. [R2 解释](proxy/pressure.json)与[资产独立回读](proxy/groups.json)一致。G1 生产 60 台、消费分母 60，G2 生产 39 台、消费分母 40。D062.delta 仍为直报。逐项核对 198 个点，60 台取默认 15 秒、38 台继承 20 秒、P061 覆盖 30 秒。R2 仅含范围，因此为 PARTIAL，首因 GRAPH_EMPTY。
3. 在另一张草稿上按 reading → sample、members → collection、average → result 连线。保存均温 R1，编辑名称并将页面发往原预览接口的同一请求提交给新接口。[均温解释](proxy/temperature.json)中的 preview 与原响应逐字段相等，计划指纹与冻结基线均以 `28b2423d` 开头，3 条线和 P101、P102 两个输入对象保留，影响项为空。
4. [拒绝记录](proxy/rejections.json)中，过期修订和修改点绑定修订各返回 409，草稿回读不变。仅在预览请求里把 reading 替换为 missing，计划失效，首因定位到原线的源节点、端口及边。改动没有保存。

最终离线 Maven verify 通过 23 个模块，188 份 Surefire 和 Failsafe 报告共 919 项，失败、错误、跳过均为 0。前端生产构建和 189 项 Node 单测通过。初次使用 central-direct 时本机离线缓存缺少对应来源的 POI 和 CSV 依赖，完整验证使用本机 Maven 默认镜像缓存。

## 联合验收边界

归档录屏保留原始 1440 × 1040 画幅，转为 8 帧每秒，约 100 秒。联验后主干 #95 增加虚拟点换版预检和依赖查询，未改动本接口使用的资产目录读取或工作台代码。以上数据来自 fa55188，没有在 #95 上重复隔离联验。

FE05、FE07 可按原编辑序号和五字段请求接入新接口，核对两个入口切换、过期响应丢弃、受影响节点聚焦及消费分母展示。画布源码未修改。删除 dp 仅在实际算子加离线授权替身下验证，未在浏览器部署八节点采样包。百泵验收覆盖范围复核，未执行百泵批量发布、周期调度、正式写入、外发、生产集群或全站浏览器回归。未对比默认 30 秒预算在同负载下的稳定性。
