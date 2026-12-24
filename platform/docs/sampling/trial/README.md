# 采样图隔离试算与调试报告

规则编排入口见[同修订试算联验](../../rule-trial/joint/README.md)，运行只读对比见[诊断联验](../../node-diagnosis/joint/README.md)。

[F2 · #87](https://github.com/dengmawei/multimodal-rule-engine/issues/87) · 2026-12-24 北京时间。本机 Windows 11、Java 17.0.19、Maven 3.9.10、Kafka 4.1.2、Node 24.14.1。基线 `9576e4c`，实现及样本 [f7fda37](https://github.com/dengmawei/multimodal-rule-engine/commit/f7fda376358654e54763db520d1a22c168e8b024)。合入上游 #97 后两条路径共用包加载器的资源释放方法。

## 使用与范围

工作台通过 `GraphApi.samplingTrial(graph,input,signal)` 调用 `POST /api/workbench/spaces/{space}/graphs/{graph}/sampling-trial`。开关、包目录和凭据见[配置说明](../../../config-examples/README.md)。旧均温图保留原有 point-trial 接口。通用接口使用采样组计划，要求来源为 asset.input，计算节点实现采样组回调，汇点声明回执输出。周期时间推进适用于输出策略。未开放采样算子内定时、异步调用或持久调试会话。

[固定请求](request.json)对应本次测试的图 pressure。使用时换成本人已保存且获准的图、修订、指纹、节点和角色。下列文件中的目录代次、验证尝试、资产、目标及授权均为测试材料，不能用于部署。

- `base` 和可空的 `candidate` 各自核对同一图的修订、计划指纹、原包用途和本次重编译的资产及目标许可。两版修订须不同，所用来源节点的冻结投影须相同。只取一次样本，按相同顺序分别构造新实例，隔离运行身份、时钟、键状态、变化比较和周期缓冲。
- `selectedNodeId=null` 执行整图，填实际节点 ID 则只执行该节点与全部上游。不同分支按节点和端口标识。通过成员关系换组键时保留原事件实体。节点报告不能代替整图，也不会进入模板或发布记录。
- 手工输入用 `rows`。每条指定来源、资产、毫秒时间及角色数值，同一行的角色必须来自同一设备和同一流。按数组位置逐条结算，同值新位置也参与。时间非递减，起点及以前只预热计算。观察窗口左开右闭，同刻先处理全部输入，再结算到期输出。单版含预热最多 60 秒、128 条，双版最多 15 秒、32 条。
- `simulatedPoints` 声明可复用的模拟值名称。如样本中的 `$test`，无需在资产目录登记同名点。它只能为已授权资产的已有角色提供值，不能补绑缺失角色、改变点身份、增加成员或扩大分母。普通手工输入传空数组。
- 授权取样时 `rows`、`simulatedPoints` 均为空数组，将 `preview` 从 null 换成下方对象。工作台用授权快照中该角色的流声明和用户身份调用控制服务只读预览，最多 32 条。只投影指定资产在本图选中的角色，按返回位置连续核对，原文与凭据不进入报告。位置缺口拒绝，少于请求条数保留有限观察，不能通过。真实取样请按报文时间设置观察窗口。
- `expectations` 按节点、对象、端口、字段和出现次数核对，可用 `expectedValues` 逐次比较数值，仅核对次数时传 null。汇点使用映射后的字段。未设断言为 NOT_EVALUATED。仅在样本齐全、来源逐角色有证据、执行范围内各节点均在窗口内有观察、指定对象存在、明细完整时可判 PASSED。确定超出预期的下界可以判 FAILED。其余缺口为 INCONCLUSIVE。
- 每版捕获上限 `captureLimit` 为 1～512 条，另限 300 KiB 明细。超过后继续计数并标明截断。最终响应超过 1 MiB 拒绝。计数和断言不能用于授予写权。Worker 同实例同时接纳一次试算，未获得执行槽或包不可用时不提供部分成功报告。

```json
{"sourceNodeId":"source","assetId":"P101","role":"inlet","topic":"pumps","partition":0,"position":"7","limit":1}
```

[完整报告](result.json)与[截断报告](short.json)来自工作台控制器、真实 Feign 回环及 Worker 控制器。后者使用同一请求，将 captureLimit 改为 12。每版保留运行身份、修订、样本摘要、截止节点、处理条数、捕获总数、逐对象观察起止、明细和原始期望。明细 position 为固定输入的零基位置，-1 表示时钟推进。fields 是规范 JSON 字符串。EMITTED 表示计算输出，PUBLISHED 表示模拟发布候选，均无正式交付回执。双版结论 SAME、DIFFERENT 只说明固定窗口内的观察序列是否相同。

| 条件 | 接口行为 |
| --- | --- |
| 身份过期、越权资产或角色、拒绝取样 | 401 或 403，清除旧结论 |
| 时间、行数、断言、节点或来源无效 | 400，检查 TRIAL_WINDOW_INVALID、TRIAL_COMPARISON_LIMIT、TRIAL_FIELD_UNKNOWN、TRIAL_NODE_UNKNOWN 等 |
| 计划或原保存证明漂移 | 409，重新核对修订和计划 |
| 请求或报告超限 | 413，缩短输入或减少捕获 |
| 取样位置有缺口、无样本、执行拒绝 | 422，无通过结论 |
| 证据身份不匹配或服务不可用 | 502 或 503，不能推断结果。重新试算使用新运行身份 |

## 独立预期与实测

用 P101 的出口减入口，单位 MPa。零秒 1.20 − 0.50 预热为 0.70。以下表格按手工计算列出，[专项用例](../../../workbench-service/src/test/java/io/gewu/platform/workbench/graph/application/SamplingTrialJointIT.java)逐值断言。每次发布、变化发布、周期发布共用同一源结果，点更新独立核对。

| 时间（秒） | 输入 | 每次与点更新 | 变化 | 周期 |
| --- | --- | --- | --- | --- |
| 1 | 入口 0.55 | 0.65 | 0.65 | |
| 3 | 出口 1.35 | 0.80 | 0.80 | |
| 4 | 入口 0.60 | 0.75 | 0.75 | |
| 5 | 推进 | | | 0.75 |
| 6 | 入口 0.60 | 0.75 | | |
| 8 | 入口 0.65、出口 1.50 | 0.85 | 0.85 | |
| 10 | 推进 | | | 0.85 |

1. 六个实际 ZIP、十个节点、59 条明细。每次 5、变化 4、周期 2、点更新 5，逐笔差异为零。分组与统计按 G1 路由。仅选 calc 返回 source、join、calc，压差 5 次。再次整图试算逐条相同。
2. 候选把 http 的 dp 换为 mid，次数仍是 5，逐值断言 FAILED，整体 DIFFERENT。截断只保留 12/59，两版及比较均为 INCONCLUSIVE。负例另含缺角色证据、错运行、错资产、未知角色、时间倒退、过长窗口和取样不足。
3. [隔离前后记录](isolation.json)来自独占回环 Kafka 的正式分区日志实现。预置一批状态 0.70 和一笔点更新，交付责任为空。正常执行、重复、截断、指定节点、双版、授权取样替身及破坏临时输出 ZIP 后，原写权仍可核实。换代前后提交序号和下一位置均为 1，帧摘要、原批、状态、点更新及空交付列表相同。破坏包后返回 503。回环接收端除试算和取样外收到 0 次请求。此计数仅覆盖该接收端。
4. 表单与诊断共用的前端适配按实测 JSON 回放。不同指纹、复用运行身份、被修改的固定样本、缺明细、缺覆盖、改写次数和伪造相同结论均拒绝。没有把调试结果接入正式重发或运行许可。

## 复测和交接

全量 Maven verify 23 个模块成功，928 项测试，失败、错误和跳过均为 0，包含工程约束和制品检查。初次只识别 central-direct 的离线验证在控制服务缺少 CSV 和 POI 的同来源缓存。改用临时 Maven settings 同时识别本机 D:/repo 的 central-direct 和 aliyunmaven 缓存，离线执行 `mvn -o -B -ntp -T 2 verify` 成功。专项 5 项通过，其中 3 项单测与全量重合，另 2 项使用真实 ZIP，含 1 项 Kafka 联验。前端类型检查和 Vite 构建成功，同步上游 #98 的百泵用例后前端全量单测 195 项通过。

在 platform 下执行。Maven 使用本机已缓存的依赖，按环境指定 settings 和本地仓库。Kafka 使用本机 4.1.2 发行包的 libs 或[独占测试依赖准备步骤](../../worker-execution/README.md)，不得指向共享集群。专项使用 test 阶段的 Worker 普通类，先执行 verify 生成算子 ZIP 和普通 JAR。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn -B -ntp verify
python -X utf8 operator-examples/result-output/package-operator.py
$env:GEWU_JOURNAL_KAFKA_LIBS = "$PWD/worker-service/target/execution-lab/libs"
mvn -B -ntp -pl workbench-service -am test '-Dsampling.trial.joint' '-Dtest=SamplingTrialsTest,SamplingTrialJointIT' '-Dsurefire.failIfNoSpecifiedTests=false'
Set-Location workbench-ui
npm.cmd ci
npm.cmd test
npm.cmd run build
```

对照 workbench-service/target/trial-*.json。归档仅调整缩进。每次试算的运行 ID 会变化，重新打包也可能改变 ZIP 摘要与计划指纹。工作台图保存、用户权限、快照与目标授权使用替身，控制服务预览由回环固定响应提供。未验证真实目录撤权、生产来源取样、MySQL、Nacos 路由、浏览器、代理或双部署。仅使用受控环境，不接入生产写权。前端 [#64](https://github.com/dengmawei/multimodal-rule-engine/issues/64) 和 [#76](https://github.com/dengmawei/multimodal-rule-engine/issues/76) 仍需核对页面、已发布版本与实时授权证据。后续交接保留按节点 ID 的字段、样本摘要和观察范围。
