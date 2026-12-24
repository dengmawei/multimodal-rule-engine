# 同修订试算与诊断联验

2026-12-24 北京时间，任务 [#64](https://github.com/dengmawei/multimodal-rule-engine/issues/64)。基线 `9842a69`，实现与浏览器用例 [783c9d0](https://github.com/dengmawei/multimodal-rule-engine/commit/783c9d0b5ffdd1ef225628633bbd3e5fef39ebea)。关联 [#76 运行诊断](../../node-diagnosis/joint/README.md)。环境为本机 Windows 11、Java 17、Maven 3.9.10、Node 24、Chrome 159。

## 从规则编排进入

均温图继续使用「隔离试算」。含 asset.input 且有服务端采样计划的规则，校验保存后在执行计划区域选择「采样隔离试算」。可参考[请求格式](../../sampling/trial/request.json)填写角色值、模拟点、窗口与断言。保留页面给出的 base，另一个已保存修订及其指纹填入 candidate，单版填 null。选定节点只执行该节点和上游。编辑请求、离开规则、切换修订或修改图时取消对旧返回的展示。采样报告不授予发布、模板或写入权限。

## 均温图经 Nginx 访问真实服务

本机独占 MySQL 8.0.46、MinIO、Kafka 4.1.2、Redis、Nacos、工作台、包服务、控制服务和 Worker。浏览器加载构建产物，未替换业务响应。隔离环境限制在回环地址，Nacos 额外由本机监听限制工具约束。试算接口为 `POST .../graphs/{graph}/point-trial`，双向编辑走同一图的 `plan-preview`。图 `b46c89d9-660e-4c87-969e-1c1a4def282f` 的图修订、快照均为 1，目标 A 绑定修订 7，完整指纹保存在[响应与两次编辑](whole.json)。

| 步骤与预期 | 观察 |
| --- | --- |
| 整图输入 D1=10、D2=40、D1=20、D1=30。缺员时不求均值，之后分别为 25、30、35 ℃ | [整图](whole.png)逐位置、原文和成员最近位置匹配。把第三条预期改为 31 得到预期不符，清空得到未设预期，恢复到 30 后通过。四次接口结果相同。 |
| 表单改时效，画布同步，再从画布恢复 | 首轮沿用固定样本 12 秒，服务实际返回 INVALID。该环境精确批准 15 秒，复跑用 90 秒验证 VALIDITY_SCOPE_DENIED，随后从画布改回 15 秒。修订 1、本地序号 2，重读服务草稿不变。[原计划恢复后旧报告仍失效](changed.png)，另存按钮禁用。 |
| 新页面只算到成员关联 | [节点响应](associate.json)沿用相同已保存计划和输入，[只显示成员](associate.png)，不出现均值或拟输出，不能作为整图结论。 |

[独立对账](comparison.json)在试算前、整图试算后和节点试算后分别重读 Kafka 分区、Redis 投影和接收端文件。三次记录完全相同，提交序号 3、下一位置 23。接收器始终只有事先写入的 25、30 ℃ 两次生效，试算中的 35 ℃ 没有外发。工作台会按协议记录试算审阅，隔离结论仅针对正式运行和目标写入。

## 通用采样图联调边界

[浏览器探针](../../../workbench-ui/tests/acceptance/sampling-trial.mjs)从本轮 Java 编译器取得图和公开计划。Chrome 通过 GraphApi 发请求，经回环适配器交给 Workbench 控制器、Feign 和 Worker 控制器，执行真实算子 ZIP。图存储、登录、快照用途和授权为测试替身，控制服务的授权预览为固定响应。与上面的真实持久化路径分别取证。

依照模拟点和输入角色独立计算，10 秒内压差序列为 0.65、0.80、0.75、0.75、0.85。每次、变化、周期和虚拟点应分别为 5、4、2、5 次。R2 将 HTTP 输出字段切到中间值，次数不变但值应不同。缺少样本、未释放、跨运行混用、摘要或计数错配不能作为通过证据。授权预览与损坏临时算子包的失败路径由 Java 直接调用，未向共享环境取样。

实测[整图对比](browser-comparison.png)中 R1 四项符合预期，R2 的 HTTP 首值为 0.875，次数同为 5，结论为预期不符。限制为 12 条时两版均证据不足。[执行至 calc](browser-node.png)只覆盖 source、join、calc 三个节点，未执行下游输出。换用错误基准修订时页面不提交请求。5 项定向 Java 测试通过，含本轮浏览器与实际算子联验。[同一测试内控制器返回与隔离对账摘要](sampling.json)保留计划指纹、独立运行标识、样本摘要、计数、截断和正式日志前后值。每次请求使用新运行标识。

固定浏览器回归另覆盖错误目标、计划变化、撤权、截断调试报告和重新查证。模板持久化沿用 [#57 的独立联验](../../scenario-templates/real/README.md)，本轮仅核对另存限制。未验证生产目录撤权、跨机容灾、真实现场源预览及全量业务部署。

## 复跑

按[本机隔离环境说明](../../local-integration/README.md)预备服务制品、工具路径和 Python 依赖。在 platform 执行，每轮使用不存在的新输出目录。先构建前端，按[采样试算说明](../../sampling/trial/README.md)准备 ZIP 和 GEWU_JOURNAL_KAFKA_LIBS。不要将测试用授权和包目录用于部署。

~~~powershell
Push-Location workbench-ui
npm.cmd run build
Pop-Location
mvn.cmd -B -ntp -pl workbench-service -am test '-Dsampling.trial.joint' '-Dsampling.trial.browser=true' '-Dtest=SamplingTrialsTest,SamplingTrialJointIT' '-Dsurefire.failIfNoSpecifiedTests=false'
& $python -B build-support/local-integration/point_workbench.py --case trial --mysql $mysql --minio $minio --redis $redis --kafka $kafka --nacos $nacos --nginx $nginx --output $trialOutput
~~~

[联合回归命令](../../node-diagnosis/joint/README.md)覆盖 199 项前端单测和 26 项固定场景浏览器用例。
