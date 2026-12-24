# 百泵生产范围与模板参数升级

[#73](https://github.com/dengmawei/multimodal-rule-engine/issues/73) · F1、F2 · 2026-12-24 · 基线 `50ecf4e` · [实现及用例 9f5aa66](https://github.com/dengmawei/multimodal-rule-engine/commit/9f5aa66)

从规则编排打开草稿，点「批量应用」，选择压差来源组。可先排除未就绪对象保存小范围方案，之后再从同一草稿补绑和扩围。资产写入与草稿保存分开确认。只有选中「确认新增以上未完成的生产组」并点击创建才会写入资产机组。关闭窗口、放弃草稿及撤销都不回滚已写入的绑定和机组。

## F1 和 F2 的独立预期

使用[清单](../../build-support/local-integration/pump-samples/v1/pumps.csv)和[范围](../../build-support/local-integration/pump-samples/v1/scope.json)。机组 G1 有 60 台，G2 有 40 台。隔离环境已有均温 G1，压差来源组增加 `pressure-` 前缀。

| 操作 | 独立预期 | 检查 |
| --- | --- | --- |
| 按来源组预检 | 60 + 38 台符合。P061 只有入口，P062 仅直报。可用配对为 196 项，另有单独入口 1 项 | [初检](proxy/initial.png) |
| 先排除两台，再补 P061 | 只补 D061.outlet 到 P061.outlet。新绑定修订 1，实例从 2 到 3，原方案不自动增加成员 | [草稿回读](proxy/draft.json) |
| 明确排除 P062，确认扩围 | 生产 P001～P061、P063～P100，共 99 台。按泵逐个核对入口与出口，198 项。直报留在 G2 消费分母 | [统一组](proxy/unified.png) · [拆分组](proxy/split.png) · [独立回读](proxy/groups.json) |
| G1 默认，G2 设 20 秒，P061 覆盖 30 秒 | 方案中 60 台默认 15 秒、38 台继承 20 秒、1 台覆盖 30 秒。清除 P061 覆盖后跟随 G2，恢复默认则固定回到 15 秒 | [逐泵来源，固定样本](browser/inheritance.png) |

## 真实代理结果

两轮都通过 Nginx 加载生产构建，未拦截 HTTP。资产与模板分开启动隔离环境，均使用上面的前端提交。接口数据使用本轮测试身份、临时主题、库及桶。真实联调仅指这些本地服务。

- [百泵准备及独立回读](../../workbench-ui/tests/acceptance/pressure_batch.py)与[浏览器操作](../../workbench-ui/tests/acceptance/pressure-batch.mjs)核对上表各项。实测初检 98，先确认 98 台保存为 R1。补绑后再次读取整份草稿与 R1 逐字段一致。显式排除 P062、选择分组且核对新增 P061 后保存为 R2。两组各为 60、39 台，统一组 99 台。逐项校验 198 个采集点，实际周期来源分布与预期一致。消费组原成员未变。
- [真实模板和试算](../../workbench-ui/tests/acceptance/scenario-templates.mjs)联验另存、发布、套用及重新绑定。首样本等待，之后整图均温为 25、30、35 ℃。两个版本均限 15 秒。[三方核对](proxy/parameter-upgrade.png)中本地 20 秒不能保留，采用 R2 默认值后表单恢复 15 秒，保存返回 VALID。两个独立机组的成员、计划指纹及快照互不覆盖。停用后拒绝新套用。[重启结果](proxy/scenario-restart.json)确认原始来源仍为 R1、采用参数为 R2，修订和指纹与停机前一致。
- 全量离线 Maven verify 的 23 个模块成功，Surefire 与 Failsafe 汇总 905 项，无失败、错误或跳过。前端类型检查、生产构建、[180 项单测和 165 项 Chrome 回归](browser/regression.txt)通过。隔离联调脚本另跑 52 项 Python 测试通过。测试集有重叠，各轮独立计数。
- 同步发布准入 #90 后，`a14cf04` 生产构建、185 项单测和 77 项资产、编排、场景模板、试算与监控浏览器测试通过。再同步运行诊断 #91 后，`2231842` 生产构建、189 项单测和 38 项首页、试算与运行监控浏览器测试通过。同步后未重跑两套隔离代理，真实截图和数据库回读取自同步前。

## 接口与一致性

- [范围模型](../../workbench-ui/src/graph/batch/pressure-scope.js)与[工作台窗口](../../workbench-ui/src/graph/batch/PressureBatch.vue)使用当前空间下的控制服务接口。按 `GET assets` 的成员、实例和绑定修订核对。只支持 MPa、FLOAT64 和 inlet/outlet，直报 delta 或 dp 不作配对。跨组重复成员禁止提交。找缺口时按另一端的完整流引用分页读取 `GET acquisition/catalog`。复用 [#55](https://github.com/dengmawei/multimodal-rule-engine/issues/55) 的绑定确认表单，`POST assets/bindings` 带原实例修订并回读目标、来源和两种修订。
- `POST assets/groups` 一次只创建一个新组，预期修订固定为 0。创建前后核对来源，成功回读新组 R1 及全部成员。已占用或 409 的组可以换 ID，成功组不重发。回执未知时停止后续写入，只按原组 ID 查证目录。查证可证明当前成员及修订，不能证明哪一笔命令创建了组。没有跨组事务，读写之间的竞争仍需回读发现。
- `POST graphs/{graphId}/saves` 沿用原图的保存 ID、预期修订与结果查证。新增编辑器字段 `pressureScope` 记录来源组、排除清单、逐泵实例与点修订、周期来源、分组方案和已回读生产组。重新预检需重新确认排除。容量沿用 65 536 字节上限。机组成员是资产数据，周期是方案参数。压差用例的空图为 PARTIAL，未将编辑器字段解释为发布授权或运行快照。
- [模板差异](../../workbench-ui/src/graph/batch/template-upgrade.js)从授权回读的 `templateSource` 出发，按 `GET scenario-templates` 对照上次采用的声明、本地节点和当前发布版。应用前重读。按 [#64](https://github.com/dengmawei/multimodal-rule-engine/issues/64) 的表单变更契约只合并 `validForMillis`，保留其他参数、连线、绑定及来源。升版选择记在 `editorStateJson.parameterUpgrade`。历史来源仍指向原版。新版范围外不允许保留，结构或角色不兼容时需另建。草稿编辑沿用撤销、重做及旧报告失效逻辑。
- 未改服务路由、Java 契约、数据库、部署配置或运行时。没有找到独立的 C68 批量发布接口。[C46 #83](https://github.com/dengmawei/multimodal-rule-engine/issues/83) 接续计划解释，[FE15 #89](https://github.com/dengmawei/multimodal-rule-engine/issues/89) 和服务侧需继续核验批量发布、实际周期调度、运行时切换、订阅及接收端结果。此次未向生产集群或真实外部目标发送数据。

## 异常和恢复

- [固定样本浏览器用例](../../workbench-ui/tests/browser/rule-trial.spec.mjs)从真实工作台页面进入，拦截 HTTP。第二组 409 后[第一组仍已确认](browser/partial.png)，改用新组 ID 只提交第二组。模拟服务已提交但回执丢失，按原组 ID 查证，没有重发。来源成员变化时拒绝应用旧范围。[390 像素预检](browser/mobile.png)另测回读不符和失权清空目录。
- [三方冲突样本](browser/conflict.png)为原版 15 秒、本地 20 秒、新版 30 秒，范围 15～30 秒。未裁决时不能应用，采用新版后表单变为 30 秒，撤销回到 20 秒。二次读取时模板停用则保留原值。该范围仅用于可变参数的测试。
- 默认整图预算下，首次并行联验原图出现 `NODE_RESOLUTION_UNAVAILABLE`。随后单独重跑，原图校验、整图试算、升级与首组保存通过，第二组输出节点解析返回 FAILED，未进入重启检查。另一次百泵补测时临时 Nacos 在启动阶段退出。三次均未计为整轮通过。
- [联调参数 31d1b80](https://github.com/dengmawei/multimodal-rule-engine/commit/31d1b80)依据[整图规划预算说明](../../config-examples/README.md)为模板联验增加可选的临时 Nacos 参数。复跑指定 60 000 ms，保留单次请求时限、全部断言、兼容检查和仓库默认值。未验证默认 30 000 ms 在相同负载下稳定通过。

## 复跑

Windows、Java 17、Node 24.14.1、Chrome 159.0.8154.113、MySQL 8.0.46。按[本机隔离联调](../local-integration/README.md)准备 Python 及依赖、回环 Kafka、Nacos、MinIO 和 Nginx。下方路径是示例。两次联调使用不同的临时库、空间身份和输出目录，不接受现有数据库地址。

~~~powershell
# 在 platform 目录
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp verify
Set-Location workbench-ui
npm.cmd ci
npm.cmd run build
npm.cmd test
$env:RULE_TRIAL_EVIDENCE = '../target/batch-browser'
npm.cmd run test:browser
$lab = 'D:/lab'
$services = @('--mysql', "$lab/mysql/bin/mysqld.exe", '--kafka', "$lab/kafka-libs",
  '--nacos', "$lab/nacos/target/nacos-server.jar", '--nginx', "$lab/nginx/nginx.exe",
  '--minio', "$lab/minio.exe")
python -B -X utf8 tests/acceptance/pressure_batch.py @services --output "$lab/pressure-result"
python -B -X utf8 ../build-support/local-integration/scenario_templates.py @services --planning-budget-millis 60000 --output "$lab/template-result"
~~~
