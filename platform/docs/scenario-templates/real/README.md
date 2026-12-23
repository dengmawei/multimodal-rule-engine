# F2 真实场景模板联验

2026-12-23，工作台实现 [bdb7264](https://github.com/dengmawei/multimodal-rule-engine/commit/bdb7264396f49e6ae51e6de80121b20bf7f59916)，基线 `22f31ed`。对应 [#57](https://github.com/dengmawei/multimodal-rule-engine/issues/57)。[固定样本记录](../README.md)单独保留。

## 运行环境与复验

Windows、Java 17.0.19、Node 24.14.1、Chrome 159.0.8154.113。Chrome 加载 Nginx 提供的生产构建，浏览器及发布命令均走该代理。工作台、包服务、控制服务、Worker、Nacos、MySQL 8.0.46、Kafka 与 MinIO 在本机独占端口运行。每轮新建临时库、桶、隔离测试身份和资产快照。没有拦截业务响应，没有连接共享集群。

在 `platform` 目录准备 Java 17、Maven、Node、Chrome 和安装了 [Python 依赖](../../../build-support/local-integration/requirements.txt)的环境。以下变量指向仓库外的可执行文件、Kafka libs 目录、带相邻 conf 的 Nacos 服务端 jar 及尚不存在的证据目录。

```powershell
mvn.cmd -B -ntp verify
Push-Location workbench-ui
npm.cmd ci
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- --workers=2
Pop-Location
python build-support/local-integration/scenario_templates.py --mysql $mysqld --kafka $kafkaLibs --nacos $nacosJar --minio $minio --nginx $nginx --output $evidence
```

[联验入口](../../../build-support/local-integration/scenario_templates.py)按版本顺序显式建库，安装四个精确算子包，创建真实测点绑定和原图。[浏览器与接口断言](../../../workbench-ui/tests/acceptance/scenario-templates.mjs)在服务重启前后分别运行。已有环境须先在工作台库执行 [V007](../../../workbench-service/src/main/resources/db/migration/V007__scenario_templates.sql)，否则模板和整图试算结论无法持久化。工作台不自动迁移。

## 工作台接口第一版

路径相对 `/api/workbench/spaces/{space}`。读写使用当前调用者凭据。写入请求的身份由空间、操作者、动作和 `requestId` 确定。发生超时先查同一请求。相同请求体重放返回原回执，改动内容返回 409。

| 操作 | 接口和约束 |
| --- | --- |
| 试算和审阅 | POST `/graphs/{graph}/point-trial` 只为整图记录当前操作者的最新结论。GET `/graphs/{graph}/revisions/{revision}/scenario-template-review` 核对当前修订、冻结计划、试算及可重建性。无有效整图依据返回 422 |
| 另存草稿 | POST `/scenario-template-drafts` 提交名称、图及修订、计划指纹、报告和审阅身份。返回 DRAFT R0。GET `/scenario-template-draft-requests/{requestId}` 查证 |
| 显式发布 | 创建者 POST `/scenario-template-drafts/{draft}/publish`，提交 requestId、templateId、currentRevision。首次以本草稿 ID 和 0 发布。新草稿可按活动模板 ID 和当前修订追加版本。GET `/scenario-publish-requests/{requestId}` 查证 |
| 目录和停用 | GET `/scenario-templates` 返回活动、停用模板及修订。POST `/scenario-templates/{id}/disable` 由有图写权的创建者按当前修订停用全部版本。GET `/scenario-disable-requests/{requestId}` 查证 |
| 独立规则 | POST `/scenario-drafts` 提交 requestId、title、templateId、templateRevision，可选 overrides 或 copyFrom。后者必须命中原规则的当前修订和模板来源。GET `/scenario-draft-requests/{requestId}` 查证。GET `/graphs/{graph}` 返回服务端维护的 templateSource |

另存与发布要求图写入、调试及样本读取权限。套用与停用锁定同一模板记录，创建图、初始快照、图审计及场景回执同事务提交。独立草稿 R0 仅保存精确包绑定及待配置的编辑图，没有执行计划和运行权。第一次正常保存重新走包解析、引用保护和图修订比较。只读账户可查看目录。此版本前端只提供另存草稿，发布通过显式服务命令完成。

## 预期与实测

| 检查 | 独立预期与结果 |
| --- | --- |
| 整图试算 | 按 [输入前四行](../../../build-verification/src/test/resources/group-temperature/v1/readings.jsonl)，首行等待第二台泵，随后分别计算 (10+40)/2、(20+40)/2、(30+40)/2。实测为 null、25、30、35 ℃。单节点报告和仅首行的整图报告均返回 422 TEMPLATE_TRIAL_REQUIRED，再次试算后使用旧审阅返回 409 TEMPLATE_REVIEW_STALE |
| [历史版本](history.png) | 另存后 R0 不出现在目录，显式发布两次后当前为 R2。浏览器选 R1，核对输入角色、有效期和输出声明。90 000 ms 被拒绝，422 TEMPLATE_PARAMETER_INVALID |
| [独立草稿](unbound.png) | R0 为 PARTIAL，四节点三条边，无原组成员、来源实例、快照、规则版本和目标。只读用户套用返回 403 GRAPH_WRITE_FORBIDDEN，跨租户读目录返回 403。其他编辑者查原请求返回 404、停用返回 403 |
| [重新绑定](rebound.png) | 重新选择 G1 绑定快照 R1，填写 V3、目标 A 和绑定修订 7，预览通过并保存为 VALID R1。模板来源保留，原图读取结果逐字段不变。另存独立规则重新得到未绑定的 R0 |
| 请求与权限 | 并发两次以同一请求覆盖 15 000 ms 得到相同回执和图 ID，复用原请求改标题返回 409。有写权的编辑者可套用，但对已绑定规则试算、读取审阅均为 403 |
| 停用 | 使用旧的当前修订号停用返回 409 TEMPLATE_REVISION_CONFLICT。按 R2 停用后，R1、R2 新套用均返回 409 TEMPLATE_DISABLED，重放已成功请求仍返回原图 |

重启工作台后，[浏览器显示停用历史](disabled.png)，可查看 R1、R2，新建按钮消失。[实测回读](scenario-restart.json)保存了本轮临时标识和核对的计划指纹。回读确认原图仍为 VALID，独立图保留来源及保存时的计划指纹，另存副本和并发创建的草稿仍未绑定。原套用请求查证、重放和停用查证均与重启前一致。

首次联调时，存储规范化把 15000 写成 `1.5E+4`，按 JSON 整数词法校验导致合法审阅返回 422。改用精确十进制比较后复验通过。新增单测同时拒绝字符串和 `15000.00000000000001`，防止精度损失放宽参数范围。

## 回归结果

生产构建含 vue-tsc 类型检查通过。Node 单测 150 项、Chrome Playwright 回归 143 项通过。Java 17 在独立源码目录执行 `mvn.cmd -o -B -ntp verify`，23 个模块均成功，Surefire 和 Failsafe 共 796 项，失败、错误和跳过均为 0，含工作台服务 147 项。默认 Maven 验证与上述真实服务联验分别执行。未额外开启其他外部集群验证 profile。

## 验证边界

首个可重建场景为两泵驱动端温度等权均值。当前算子包仅接受 15 000 ms。R1 和 R2 由两个草稿分别发布，采用同一参数声明。历史样本中 30 000 ms 的选择不适用于这批真实包。目录受客户端协议的 200 个模板、每个 100 个版本和响应体上限约束。未覆盖任意图的模板化、跨版本自动升级、生产身份体系和生产集群。完整升级及三方差异交给 FE08。未在本轮向真实生产目标发送结果。
