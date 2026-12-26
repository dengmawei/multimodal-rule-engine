# 两泵压差发布联验

[#113](https://github.com/dengmawei/multimodal-rule-engine/issues/113) · F2、F3 · 2026-12-26 北京时间 · [受测代码 a0c1cab](https://github.com/dengmawei/multimodal-rule-engine/commit/a0c1cab2587a7449f1de2a1fe36c673309010301)

同一次本机运行中，P101 和 P102 交错输入。两个点各提交 3 次，逐次目标收到 6 次，变化目标收到 4 次。发布后改动草稿，运行仍按原版输出压差。停止后原许可失效，已发布的点来源仍为 BOUND。

## 如何核对

[压差模板](../../../operator-examples/field-calculation/package/examples.json)选用 asset-input、same-asset 和 field-arithmetic。设备 D101、D102 各有入口和出口，G1 的冻结快照包含四条绑定。原始数值使用 MPa，时间轴为合成毫秒。下面每行先报 P101，再报 P102。

| 时间 | P101 入口 / 出口 | P101 压差 | P102 入口 / 出口 | P102 压差 | 变化目标新增 |
| --- | --- | --- | --- | --- | --- |
| 1000 | 0.5 / 1.25 | 0.75 | 2 / 5 | 3 | 两泵 |
| 2000 | 0.75 / 1.5 | 0.75 | 2 / 6 | 4 | P102 |
| 3000 | 0.5 / 1.5 | 1 | 3 / 7 | 4 | P101 |

1. 用[授权目录样本](targets.json)挂载 Vue [输出表单](form.png)，分别选点、逐次归档和变化通知，确认随发布建两点。[表单原文](form.json)进入工作台编译和 MySQL 保存。[R1 收据及计划](form-plan.json)的 graphId 为 `473ae331-d48f-4317-b9b4-6101b3621874`。保存后重编译并从原图导出实际快照与建点意图。
2. 检查[发布、启动和停止收据](release.json)。发布 R1 后实例 IDLE，启动后运行 `run-4672c775-0150-4e75-b5fd-72c407dd8808`。Worker 通过包材料接口获取四个 ZIP，打开六个阶段，安装本次许可。每个写点只有本泵两个上游。运行时将归档映射从 dp 改成 mid，保存[另一份表单](edit.json)为 [R2](edit-plan.json)。[改动截图](edit.png)记录表单编辑态，保存顺序由数据库收据确定。R2 指纹以 f7d2830b 开头，运行回读和停止后发布版均为 R1 的 bda0f97a。
3. 首轮两泵提交后，从 Chrome 提交[对比请求](request.json)。[浏览器报告](trial.png)和[原始结果](trial.json)每版各捕获 42 条，R1 六项全部符合。故意用 R1 压差预期检查 R2，仅归档的两项不符。试算期间[六个分区的前后边界](isolation.json)逐字段相同，点流读回不变，两接收端请求数均为零。之后继续原运行。
4. [点更新](points.json)按点回读，位置独立从 1 到 3，同值新采样保留。最近值分别为 1 和 4。试图给 P102 恢复 P101 的同泵配对状态，被 SAMPLING_SNAPSHOT_MISMATCH 拒绝。重复提交相同批不重复生效。
5. [逐次回执](archive.json)和[变化回执](notify.json)含接收原文、效果、尝试、正文摘要及收据号。变化端首次生效后丢响应，归档端仍能排空。[请求记录](lookup.json)中下一次 PUT 属于另一台泵，随后 GET 使用丢响应那笔的原效果和尝试 ID。两端最后均无积压。10 个效果身份各异，按对象和时刻与点值交叉核对。停止后再请求原控制许可和 Worker 激活均被拒绝。

## 覆盖范围和依赖

- [编排 #83](https://github.com/dengmawei/multimodal-rule-engine/issues/83)、[点流 #102](https://github.com/dengmawei/multimodal-rule-engine/issues/102)、[试算 #87](https://github.com/dengmawei/multimodal-rule-engine/issues/87)、[准入 #104](https://github.com/dengmawei/multimodal-rule-engine/issues/104) 已关闭。本次通过[编排与正式控制](../../../build-support/local-integration/PressureRelease.java)、[浏览器试算](../../../build-support/local-integration/ReleaseTrial.java)及[分区通道](../../../build-support/local-integration/ReleasePartitions.java)联跑。控制、工作台、资产库使用独立临时 MySQL 账号。Worker 使用实际加载器、分区日志、点流和 HTTP 客户端，读取已提交交接后才运行下一阶段。
- [表单 #64](https://github.com/dengmawei/multimodal-rule-engine/issues/64)、[输出 #65](https://github.com/dengmawei/multimodal-rule-engine/issues/65)、[启停 #75](https://github.com/dengmawei/multimodal-rule-engine/issues/75) 和[百泵 #89](https://github.com/dengmawei/multimodal-rule-engine/issues/89) 已关闭。另跑 17 项固定接口 Chrome 回归，覆盖两种百泵样本、保存与试算失效、输出及准入。单独重跑其中一项截取[已发布](browser/published.png)、[容量不足](browser/capacity.png)、[待查证](browser/unconfirmed.png)和[等待输入](browser/waiting.png)，这些页面为固定应答，不能当作本轮控制库收据。
- 表单候选、上游字段、登录及包授权由夹具提供。浏览器先生成两份表单，第二份在启动后才保存。试算页面的图和结果来自本轮，目录及读权使用夹具。包材料、HTTP 接收端和 Kafka 均为独占回环资源。控制服务和 Worker 在联验进程中直接调用，使用联验驱动按序送入合成报文。未验证独立部署下的持续采集与调度、跨进程断链、真实厂商目标、Nginx 双模式代理、多 Worker 接管或跨规则恢复。后续 C54、C55 可用本轮输入、两版指纹及收据比对，未找到对应独立议题。
- [目标配置](../../../config-examples/README.md#正式画布的结果输出目标)新增可选 memberIds。单对象沿用原语义。联验路径限同对象逐报、单节点阶段，每端口每轮最多一个结果，支持逐次和变化输出。周期输出需要单独的时钟驱动。目标目录无效返回 OUTPUT_DIRECTORY_INVALID，越出成员范围由 OUTPUT_OBJECT_DENIED 拒绝，未取得对应点写权由 POINT_WRITE_DENIED 拒绝。未决交付只查原尝试。

## 复跑

Windows、Java 17、Maven 3.9.10、Python 3.11、Node 24、Chrome、MySQL 8.0.46、Kafka 4.1.2。按[本机联调说明](../../local-integration/README.md)准备 Python 依赖。下面在 platform 下执行，输出目录必须尚不存在。脚本只接收本机可执行文件及 Kafka 库目录，测试结束后关闭临时服务。随机身份、包摘要和时间会随构建或运行变化。

~~~powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
mvn.cmd -o -B -ntp -T 2 verify
python -X utf8 operator-examples/result-output/package-operator.py
Push-Location workbench-ui
npm.cmd ci
npm.cmd run build
node --test --test-concurrency=2 tests/unit/*.test.mjs
$env:ADMISSION_EVIDENCE = '../target/browser-admission'
node node_modules/@playwright/test/cli.js test graph-pressure.spec.mjs pump-journey.spec.mjs rule-trial.spec.mjs
Pop-Location
python -B -X utf8 build-support/local-integration/pressure_release.py --mysql $env:MYSQLD --kafka $env:GEWU_JOURNAL_KAFKA_LIBS --output target/release-result
~~~

全量 verify 23 模块通过，前端生产构建、203 项单测和 17 项浏览器回归通过。补充成员目录校验及真实草稿读写后，重跑工作台 SamplingCompilationTest 和 SamplingTrialsTest 共 14 项通过，重新建库联验通过。测试集有重叠。开发中曾遇到构建顺序、探针测试类可见性、跨服务 Mapper 扫描、浏览器组件加载和丢回执后的轮转顺序问题，失败轮次均未计作通过。
