# 百泵三规则联验记录

2026-12-24 北京时间，main 基线 [7d9ad24](https://github.com/dengmawei/multimodal-rule-engine/commit/7d9ad24a6858a1bb78ed29b5e46e4186275eddc8)，[测试和本轮原件 3dce628](https://github.com/dengmawei/multimodal-rule-engine/commit/3dce628c01f82c60ef77585aae3808fa67913287)。按 [#89](https://github.com/dengmawei/multimodal-rule-engine/issues/89) 第 7 批核对两套来源、异常恢复、订阅和查证。独立和混合分别启动回环 Kafka 与 A、B 两个 HTTP 接收端。每轮从同一份页面草稿开始，运行范围、效果、尝试和正文摘要按轮核对。

| 来源 | U 生产 | V 到期与恢复 | H 周期与查证 | 逐笔记录 |
| --- | --- | --- | --- | --- |
| 本地 R1，inlet / outlet | [99 台](local-producer.png) | [39 台](../browser/local-expired.png) → [40 台](../browser/local-recovered.png) | [等待](../browser/local-period.png) → [未决](local-unknown.png) → [确认](local-confirmed.png) | [local.json](local.json) |
| 混合 R2，p_in / p_out | [99 台](hybrid-producer.png) | [39 台](../browser/hybrid-expired.png) → [40 台](../browser/hybrid-recovered.png) | [等待](../browser/hybrid-period.png) → [未决](hybrid-unknown.png) → [确认](hybrid-confirmed.png) | [hybrid.json](hybrid.json) |

到期、恢复和等待截图与首轮分别逐字节相同，复用原图。页面将相对时间放到 2026-12-22 02:00:00 UTC 起的样本轴上。输出正文以零秒为原点。两轮实际 HTTP 绑定均为 R1，回执为 saved-A-1 和 saved-B-1。首轮纯页面用例的绑定 R7 和 receipt-B 不参与本轮对账。

## 数据和责任边界

1. **F1、F2**　[浏览器](../../../workbench-ui/tests/browser/pump-journey.spec.mjs)按来源目录 R1 和解析 R1/R2 执行补绑、排除直报和保存。目录、绑定写入、草稿保存由页面测试响应。Java 接收页面提交的 99 个成员和 198 对点名及修订，构造授权快照。原始进出口和 D062.delta 报文由测试产生，按各自流契约解析。前轮[真实代理资产及草稿](../README.md#百泵资产与草稿)另计。
2. **F3**　复跑单泵发布、启动、未绑、争用、未就绪和原启动查证。百泵运行在测试中固定 U/V/H 的版本 V2/V3/V5，独立分区日志以代次 6 写入、代次 7 重开。没有在正式控制面发布三个版本。新合入的[隔离试算](../../sampling/trial/README.md)和[双 Worker 接管](../../point-dependencies/joint.md)各有专门样本，不计入本轮执行。
3. **U → V，F4、F5**　[算子探针](../../../workbench-ui/tests/acceptance/pump-journey/PumpOperators.java)加载六个本机构建的包，摘要随记录保存。U 使用同泵关联、四则运算和逐次点输出。P061 为 0.70 → 0.40 MPa，其余 98 台各一次，100 条点更新逐条与 V 已提交输入比对。P062 单独直报 0.80。V 另有两次保留 P062 原时间的判定回调，合计 103 个输入位置。GA20 于 12 秒产生 60/60、0.80，后续沿用。GB20 于 12 秒和 14.999 秒均为 40/40、0.7975。15 秒 P061 到期，39/40，统计包没有输出，测试宿主调用发布策略撤回已有均值。16 秒 40/40、0.79。
4. **V → H，F4、F5**　[日志探针](../../../workbench-ui/tests/acceptance/pump-journey/PumpJourney.java)重开 V 后只取 GB20 的 4 条更新，值事件还须核对同批原行的身份、时间和数值。[资产窗口](../../../workbench-ui/tests/acceptance/pump-journey/PressureSubscriptions.java)按上游原文与下游提交次序核对，V 的 P061.dp 连续 2 条有效，H 的 GB20.mean 连续 3 条有效和 1 条撤回。H 共 6 批，4 条输入和两批定时动作。15 秒先提交撤回，两目标均 NO_VALUE。18 秒检查已恢复的缓冲，尚无责任。20 秒登记两笔，正文保留 16 秒原时间和 0.79 MPa。
5. **H → 接收端，F5、F6**　[页面适配](../../../workbench-ui/tests/acceptance/pump-journey/bridge.mjs)把运行投影与提交结果对照，将真实交付身份填入页面。A 一次 PUT 确认。B 一次 PUT 生效后断开，第一次点击查询原回执触发 GET 返回 503，保持 UNKNOWN。第二次点击以同样的键 GET 取回证明，刷新后待结为零。各端生效一次，回退保留筛选和焦点。正文 outputId 标识 H 缓冲的原结果，查证 outputId 标识各目标的周期输出。两者通过原正文摘要和效果身份对账。

### 未测和交接

目录和运行接口仍由 Playwright 拦截。运行图、控制授权、点转行、分组测试资源和回调时机由测试提供。Kafka 实际持久化计算批、点、发布状态和交付记录。订阅位置由两侧回读推导。未验证生产订阅服务自动发现、无输入自主过期、恢复全部算子状态或生产鉴权。早期管道调试只送范围，未送查证键，进程在等候浏览器时退出，未计为通过。正式两轮均校验进程成功退出。

[#73](https://github.com/dengmawei/multimodal-rule-engine/issues/73)、[#74](https://github.com/dengmawei/multimodal-rule-engine/issues/74) 已关闭。[#75](https://github.com/dengmawei/multimodal-rule-engine/issues/75)、[#45](https://github.com/dengmawei/multimodal-rule-engine/issues/45)、[#76](https://github.com/dengmawei/multimodal-rule-engine/issues/76) 仍开放，分别复用了发布阻断、首页返回、诊断与原请求查证。C50、C52、C53、C68 仍需提供正式发布、接管、订阅游标和真实来源接入的同候选材料。按[交接清单](../README.md#初轮差异和正式环境交接)交 [#46](https://github.com/dengmawei/multimodal-rule-engine/issues/46) 和 C56 做第 9 批完整双模式代理验收，不增加代理矩阵的签收数。

## 复跑

Windows 11 x64，Java 17、Maven 3.9.10、Python 3.11、Node 24、Chrome 159。按[准备说明](../README.md#复跑)装好前端依赖并设置 GEWU_JOURNAL_KAFKA_LIBS。仅用本机可信构建和隔离回环资源。在 platform 执行，每条命令成功后继续。测试类路径和临时产物留在 target。

~~~powershell
$env:MAVEN_OPTS='-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
python -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -B -ntp -o '-Pfield-pipeline,member-pipeline' -pl operator-examples/field-calculation,operator-examples/member-aggregation,control-service,workbench-service -am test '-Dtest=FieldPipelineIT,MemberPipelineIT,PointExecutionOwnerTest,PointActivityTest,HttpDeliveryTest,PartitionCoordinatorTest,SamplingTrialsTest,SamplingCompilationTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -X utf8 workbench-ui/tests/acceptance/pump-journey/compile.py
Push-Location workbench-ui
node --test --test-concurrency=2 tests/unit/*.test.mjs
node node_modules/@playwright/test/cli.js test pump-journey.spec.mjs graph-pressure.spec.mjs run-monitor.spec.mjs rule-trial.spec.mjs outputs.spec.mjs -g '百泵|压差独立时序|压差发布|随发布建点|causes|sampling|摘要直达|pressure |逐目标|转发|阻断|虚拟点'
$env:PUMP_JOURNEY_EVIDENCE='../target/pump-linked'
$env:PUMP_JOURNEY_LINKED='1'
node node_modules/@playwright/test/cli.js test pump-journey.spec.mjs
Remove-Item Env:PUMP_JOURNEY_LINKED,Env:PUMP_JOURNEY_EVIDENCE
Pop-Location
~~~

通过 47 项 Java 定向测试、197 项前端单测和 12 项 Chrome 定向回归。开启联调后复跑 3 项 Chrome，其中两项分别调用独立和混合探针，第三项复核 P101 的固定缺口窗口。[离线单测](../../../workbench-ui/tests/unit/pump-journey.test.mjs)核对两份归档的提交位置、订阅末事件、接收端原文摘要和查询身份，故意替换到期成员时须拒绝。本轮未重跑全量 Maven verify 或全套浏览器测试。
