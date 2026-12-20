# 规则画布与草稿验证

[前端 #36](https://github.com/dengmawei/multimodal-rule-engine/issues/36) · [第二批范围 #38](https://github.com/dengmawei/multimodal-rule-engine/issues/38) · 2026-12-20

本批核对 FE07-A、B、C。图编辑用工作台原有空间会话，节点绑定使用包摘要和目录代次，端口与计划由工作台服务返回。[画布接口说明](../../workbench-ui/README.md#四节点样本和本地恢复)供 [#37](https://github.com/dengmawei/multimodal-rule-engine/issues/37) 接入。

## 构建与样本

验收构建 [03c16da](https://github.com/dengmawei/multimodal-rule-engine/commit/03c16da7d0561f6bb317210d478b0b8ec0dcad04)，基线 `2aaba92`。Windows、Java 17.0.19、Maven 3.9.10、Node 24.14.1、npm 11.11.0、Playwright 1.65.1、Chrome 159.0.8154.112。在 `platform/workbench-ui` 执行 `npm ci`、`npm run build`、`npm test`、`npm run test:browser`。构建通过，91 项单元测试、69 项浏览器回归全部通过，零跳过。[测试摘录](checks.txt)

[浏览器用例](../../workbench-ui/tests/browser/graph-temperature.spec.mjs)使用 plant-a 的 editor 和 another 样本身份。Chrome 通过独占回环 Nginx 1.31.10 访问 Vite 和 HTTP 样本上游。配置对照[固定规划输入](../../workbench-service/src/test/resources/group-temperature-plan/v1/plan.json)，目录摘要取自 [#35 的包说明](../../workbench-ui/src/catalog/group-temperature-guide.json)。样本返回的校验结果只用于检查交互。

| 范围 | 预期 | 实测与证据 |
| --- | --- | --- |
| A · 选点选包 | 空图生成四个节点，两个成员共一个读数端口。确认前受限的包不能新建引用 | P101、P102 共用 reading，输入与关联引用同一快照 R1。重新核对原包发现均值受限时，新增节点数为零。[操作录像](canvas.webm) |
| A · 连线与定位 | 拖线、点选和推荐分别连接三组稳定端口，键盘能返回上一节点并撤销 | reading → sample、members → collection、average → result 与固定规划输入一致。左方向键从输出回到均值，撤销后两条边，重做恢复三条。[保存的图定义](graph.json) |
| B · 单值误接 | 未经成员关联的读数不能直接送入集合均值 | 提示缺少 members，图中仍为零条边。后续提交的三条边均不含误连。[错误提示](incompatible.png) |
| B · 引用失效 | 缺绑后定位首个失效对象，保留下游参数，修复后恢复解析 | 样本上游切换为缺绑并逆序返回下游阻断。焦点回到数据输入，提示 reading 和 properties.de。恢复后图定义逐项不变。[失效定位](missing.png) |
| C · 部分草稿 | 四个未连线节点可以暂存、恢复、保存。超时后只查原请求 | 刷新并重新认证后恢复四个节点。保存返回 504，继续编辑，再刷新后按原保存 ID 发起一次 GET。创建与保存各一次，基准从 0 到 1，后续名称保留 |
| C · 断网与冲突 | 断网后保留修改。服务端已更新时禁止覆盖，未授权不展示本地内容 | 浏览器离线时一次写入也未到达上游，重连按原 ID 查询。另一场景返回 409，显示修订差异并禁用保存。切换主体不展示恢复入口，原图拒读不恢复名称。[差异对照](conflict.png) |

五档分别查询机组规则，定位集合均值，进入算子管理并返回。检查选中节点的键盘焦点、输出端口可见比例至少 95% 和整页无水平溢出。

[1920×1080](canvas-1920.png) · [1440×900](canvas-1440.png) · [1366×768](canvas-1366.png) · [1038×617](canvas-1038.png) · [390×844](canvas-390.png)

复跑浏览器用例时设置 `GRAPH_EVIDENCE` 为输出目录，录像需要 Playwright FFmpeg。默认使用独立回环端口。经代理复验时设置 `GRAPH_FIXTURE_PORT` 为本机样本上游端口，`GRAPH_MANAGEMENT_PORT` 为转发至该上游的 localhost 管理端口。初测发现错误栏收起会使拖放目标移动。修复后拖动期间保持工具条和错误栏位置，复测原用例。

## C · 真实草稿服务

[脱敏回执与持久化核对](service.json)来自 [GraphPlanningApplicationsIT](../../build-verification/src/test/java/io/gewu/platform/verification/GraphPlanningApplicationsIT.java) 和 [Chrome 脚本](../../workbench-ui/tests/acceptance/graph-nginx-runner.mjs)。使用独占回环 MySQL 8.0.46、MinIO、包服务、工作台服务和 Nginx 管理与插件双源。角色为该轮有图编辑权限的测试用户，同一账号的第二窗口模拟过期编辑者。真实图使用集成用例自带的角色算子，四个配置会话关闭和最终计划均由测试程序复核。

| 操作 | 预期 | 实测 |
| --- | --- | --- |
| 保存不完整图、修改端口并重新打开 | 可继续编辑，既有连线保留 | 修订 2 为 PARTIAL。修订 3、4 为 INVALID，浏览器重新打开修订 4 后仍有三条边，一条提示端口变化。修复后修订 5 为 VALID，含三个阶段 |
| 延迟响应、刷新与恢复 | 回执只推进保存基准，刷新后需重新认证 | 第一窗口提交修订 3 后继续修改名称，响应到达后仍有未保存修改。第二窗口在修订 4 编辑后刷新，重认证、重读原图，再恢复本地名称 |
| 丢弃修订 5 的保存响应 | 同一保存只提交一次，原请求可查 | 拦截真实提交完成后的响应。浏览器一次 POST，随后 GET 原保存，回执与数据库里唯一的 COMMITTED 意图匹配，脱敏标识 `747d1ec8c9a13d2e` |
| 第二窗口仍以 4 为基准 | 禁止覆盖修订 5 | 意图为 ABORTED / CAS_CONFLICT，保留第二窗口名称，差异表显示服务端修订 5，禁用再次保存。另一次未准入配置得到 HTTP 422，重读仍为修订 5 |

核对保存 ID 后仅保留其 SHA-256 前 16 个十六进制字符。按图 ID 分别从 `rule_graph_snapshot` 和 `rule_graph_save_intent` 读取同一轮记录。最初隔离账号缺建表权限，随后一次并行负载下输出节点解析超出时间预算。仅在本轮新库补齐迁移权限，直接取消中间预览曾导致刚接线就打开表单时缺失字段，最终改为延后合并连续配置期间的预览。通用算子字段选择和四节点画布按原断言复测通过。最终构建在另一套全新空库按原时限通过全部定向测试。未做负载结论。

复建沿用[隔离环境准备说明](../workspace-shell/README.md#复跑)，使用全新空库和专用桶前缀，执行前先构建 UI。在 `platform` 运行以下定向验证，确认实际执行 8 个包制品测试和 7 个集成测试，并核对 `browser-facts.json`、`facts.json` 的完成标志。

```powershell
mvn.cmd -B -ntp verify `
  "-Dverification.compact-fixture-processes=true" `
  "-Dtest=B1PackageArtifactTest" "-Dsurefire.failIfNoSpecifiedTests=false" `
  "-Dit.test=GraphPlanningApplicationsIT,ArtifactsIT,VerifierArtifactIT" `
  "-Dfailsafe.failIfNoSpecifiedTests=false" "-Dwp02.browser=true" `
  "-Dt09.nginx=$env:NGINX_EXE" "-Dt07.node=$env:NODE_EXE" "-Dt02.connections=$env:CONNECTIONS_FILE"
```

## 联调边界

- [#16 C11](https://github.com/dengmawei/multimodal-rule-engine/issues/16) 仍需联合 [#14](https://github.com/dengmawei/multimodal-rule-engine/issues/14)、[#34](https://github.com/dengmawei/multimodal-rule-engine/issues/34)、[#35](https://github.com/dengmawei/multimodal-rule-engine/issues/35) 核验实时资产选点、真实包进入草稿、移除未发布绑定和恢复。固定样本没有修改资产服务或证明真实包可执行。
- FE07-D～G 按 #17、#23、#24、#25 的服务前置继续跟踪。未验证 P103 补绑返回、试算隔离、发布启停、换版交接或外部目标效果。
