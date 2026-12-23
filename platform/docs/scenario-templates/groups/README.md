# F2 场景模板修订与两组独立草稿

对应 [#68](https://github.com/dengmawei/multimodal-rule-engine/issues/68)，基线 [4223f13](https://github.com/dengmawei/multimodal-rule-engine/commit/4223f1316d449638d634023a4885535facd2d487)。沿用 [#57 的工作台接口与授权](../real/README.md)。本次范围为两泵驱动端温度等权均值。

## 接口与角色

相对路径为 `/api/workbench/spaces/{space}`。目录、审阅、套用请求和回执沿用原字段。新增 `GET /scenario-templates/{templateId}/revisions/{revision}`，以当前空间图读权限核对已发布修订。响应包含 `spaceId`、`templateId`、`templateRevision`、`nodes` 和 `definition`。模板停用后仍能读取。需要判断能否新套用时读取目录状态，最终由套用事务在模板行锁下裁决。

| 声明 ID | 模板图位置 | 生成后须明确选择的内容 |
| --- | --- | --- |
| driveTemperature | input.reading 的 temperature | 资产快照、来源实例、流与解析修订、模板点和字段路径 |
| pumpGroup | associate.members 的 members | 同一快照的机组和完整成员。输入与关联引用不同快照时诊断 SNAPSHOT_MISMATCH |
| validForMillis | associate 配置中的同名字段 | INT64 毫秒。当前精确包的默认值、最小值和最大值均为 15000 |
| meanC | mean.average 连接 output.result，事件字段为 mean | 重新填写规则版本、目标及绑定修订，保存时复核当前空间授权 |

`definition.roles` 声明节点、端口、事件字段及待填配置键，`definition.parameters[].range` 指定参数节点和边界。连线见 `definition.edges`。节点身份、包摘要、算子类型和目录代次见 `nodes`。客户端只提交模板引用和允许的覆盖项，服务端重建图。新图从 PARTIAL R0 开始，首次保存重新解析包并保护引用。来源由服务端保存，布局中的同名字段不参与判定。

使用目录返回的模板 ID 和修订向 `POST /scenario-drafts` 提交以下示例。这里的 ID 为占位，重复请求保留原请求 ID 和原内容。

```json
{
  "requestId": "apply-pump-b",
  "title": "第二组独立均温",
  "templateId": "published-template-id",
  "templateRevision": "2",
  "overrides": [{"id":"validForMillis","value":"15000"}]
}
```

另存时将 `overrides` 换成 `"copyFrom":{"graphId":"saved-graph-id","revision":"2"}`。服务端核对原图当前修订、来源和参数节点的精确包。只重建开放参数，目标、资源绑定、布局、执行计划与身份一律不继承。超时先查 `GET /scenario-draft-requests/{requestId}`。停用后原成功请求仍可查证和重放。

| HTTP | 失败条件与处理 |
| --- | --- |
| 400 INVALID_GRAPH_REQUEST | 夹带授权字段、同时提交两种套用方式或参数结构错误，按请求契约修正 |
| 403 GRAPH_WRITE_FORBIDDEN | 当前调用者无图写权。跨租户访问也会被拒绝 |
| 404 TEMPLATE_REVISION_NOT_FOUND | 未发布、修订不存在或模板不可见，禁止回落到最新版 |
| 409 GRAPH_REVISION_CONFLICT / TEMPLATE_REVISION_CONFLICT | 原图已更新、模板来源不符或停用基准过期，重新读取对应对象 |
| 409 TEMPLATE_REQUEST_CONFLICT / TEMPLATE_DISABLED | 同请求不同内容，或模板已停用而发起新套用 |
| 422 TEMPLATE_PARAMETER_INVALID / TEMPLATE_REBUILD_UNSUPPORTED | 参数、参数节点、精确包或冻结定义不符，不能猜测映射 |

## 持久化和升级

沿用工作台 [V007](../../../workbench-service/src/main/resources/db/migration/V007__scenario_templates.sql) 的版本数组和原事务，不新增表或配置。历史仅含 `packages` 的条目按原固定定义解释。新草稿写入显式定义，追加修订时旧条目也会按原定义展开，原包代次和修订号保持不变。停用只改状态。旧版服务严格拒绝未知字段，部署时应先停止旧实例写入并备份模板表，切换全部工作台实例后再开放写入。出现新格式数据后不能直接切回旧二进制。

## 复验

在 `platform` 下运行，外部工具路径和隔离要求见[本机环境](../real/README.md)。`PackageArchivesTest` 生成联验依赖的四个精确包，跳过测试的 package 无法单独准备这些材料。

```powershell
mvn.cmd -o -B -ntp verify
Push-Location workbench-ui
npm.cmd ci --prefer-offline --no-audit --no-fund
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- tests/browser/scenarios.spec.mjs --workers=1
Pop-Location
python build-support/local-integration/scenario_templates.py --mysql $mysqld --kafka $kafkaLibs --nacos $nacosJar --minio $minio --nginx $nginx --output $evidence
```

Maven 3.9.10 的全量 verify 在第 23 个模块因主机重启中断。恢复后执行 `mvn.cmd -o -B -ntp -pl build-verification -am verify` 成功，包含 58 项末模块单测和 7 项制品联验。按各模块最终 Surefire 和 Failsafe XML 去重统计共 860 项，失败、错误、跳过均为 0。工作台共 155 项，其中[场景服务单测](../../../workbench-service/src/test/java/io/gewu/platform/workbench/graph/application/ScenarioServiceTest.java) 7 项。

前端生产构建和 166 个 Node 单测通过。[固定 HTTP 样本](../../../workbench-ui/tests/browser/scenarios.spec.mjs)的 9 个 Chrome 用例通过，覆盖历史版、拒绝、撤权和回执丢失。真实联验采用[临时服务和资产准备脚本](../../../build-support/local-integration/scenario_templates.py)及[浏览器和 API 断言](../../../workbench-ui/tests/acceptance/scenario-templates.mjs)，单独记录。

## 真实联验结果

2026-12-23 北京时间，Windows 11、Temurin 17.0.19、Maven 3.9.10、Python 3.11、Node 24.14.1、Chrome 159.0.8154.113。验证代码见[实现提交 63e18d3](https://github.com/dengmawei/multimodal-rule-engine/commit/63e18d3f97d2a24ad1a67eb05c8713c33013eea6)。以 `platform` 为当前目录，`git diff --binary --full-index 4223f13 63e18d3 -- build-support/local-integration workbench-service workbench-ui/tests/acceptance` 的原始输出 SHA-256 为 `287d1bd226edeca0800c2b9f1ca75e22b6823cfddaa6112c724d584d59388012`。

本轮运行使用独占 MySQL 8.0.46、Kafka、MinIO、Nacos、包服务、控制服务、Worker 和工作台。资产通过控制服务接口准备，浏览器加载 Nginx 提供的生产构建，模板和草稿请求均经过该代理。试算输入使用仓库前四条读数，实测均值依次为空、25、30、35 ℃。单节点或只有首条读数的报告不满足整图要求，旧审阅被拒绝。

1. 从已保存的 G1 原图显式发布两个修订。[修订详情](revision.json)为真实 R1 响应。追加 R2 后 R1 逐字段未变。两个版本的包、参数和角色声明相同，差异为修订引用。单测另用两个不同目录代次检查历史包隔离。
2. 分别套用 R1、R2。新图均为四节点三连线，布局为空，无原组、来源实例、目标、规则版本或计划。在画布分别选择机组快照 R1，重新填写 V3、目标 A 和绑定修订 7。两个图均保存为 VALID。下表指纹和摘要显示前八位，完整值见[编辑前后及重启回读](scenario-restart.json)。

| 独立草稿 | 来源 | 机组成员 | 快照摘要 | 计划指纹 | 规则 R1 → R2 |
| --- | --- | --- | --- | --- | --- |
| [G1 业务图](G1.json) · [画布](rebound.png) | 模板 R1 | P101、P102 | 13f28f24 | 2bcce777 | 泵组均温 · 独立规则 → G1 停用后修订 |
| [G2 业务图](G2.json) · [画布](second-group.png) | 模板 R2 | P102、P103 | af2146c5 | 425e8d3b | 第二组独立均温 → G2 独立修订 |

3. 编辑 G2 时在布局中写入合成令牌、密钥、授权、Worker 和运行标识，先回读确认哨兵存在，再另存。副本和回执均未出现哨兵，副本恢复为空布局的未绑定 R0。错模板修订、过期原图修订分别返回两个 409 冲突码。G1 逐字段未变。
4. 只读账号不能套用，跨租户不能读取详情，夹带授权字段返回 400，覆盖 90000 ms 返回 422。同请求并发套用得到同一图。停用与另一笔套用同时发起，本轮套用先成功，查证可读完整图。停用回执之后，两个版本的新请求和另存均返回 409 TEMPLATE_DISABLED，已成功的请求仍可重放。
5. 停用后编辑 G1，G2 和原图逐字段未变。两组各自改名后计划指纹保持不变。重启工作台，重新读取并对照两组来源、成员、快照、目标和计划指纹，核对未绑定副本、原回执和 R1 定义。[停用历史](disabled.png)可查，生成按钮隐藏。

## 边界与交接

前几轮分别在缺少算子 ZIP、Nacos 监听超时和主机重启时中断，不计入业务通过。最终一轮从空库完成全部代理断言及服务重启。场景模板继续由工作台持有，资产侧只提供已授权快照。未更改资产库、控制面发布流程、SDK 或正式页面。FE06 可按来源引用查询修订详情，C46 可按稳定角色取待绑定位置，均须重新校验实例的资源与权限。

本轮没有对生产环境写入或向真实目标发送结果。未覆盖任意拓扑、自动升级、旧服务二进制回退、生产集群和全站浏览器回归。旧格式读取由单测覆盖。并发联验只观察到套用先成功的顺序，停用先完成的拒绝路径通过后续独立请求验证。
