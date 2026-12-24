# 从首页定位运行、查证与返回

2026-12-24 北京时间。[首页和运行列表 #45](https://github.com/dengmawei/multimodal-rule-engine/issues/45) 覆盖 F5、F6，并补充 [#76 的 F4 至 F6 联验](../node-diagnosis/joint/README.md)。[脚本及本轮原件 ccc7b31](https://github.com/dengmawei/multimodal-rule-engine/commit/ccc7b3121a52334d10a3d281921ae7fdc0b88e28)。服务按 `9842a69` 构建。并入 `6fb3a7e` 时仍用手动测试调度。页面与控制接口沿用该基线，未新增业务字段。

## 通过 Nginx 查证同一条运行

[Chrome 脚本](../../workbench-ui/tests/acceptance/run-diagnosis.mjs)经 `GET /api/control/spaces/{space}/runs` 和同路径下的 `/{operation}/deliveries` 取证。[浏览器原文](browser.json)与[分区和独立接收端](journal.json)按运行、事件、帧、尝试与回执核对。由控制服务的测试探针驱动均温输入和目标断连，V4 变更说明由探针提供。

| 独立预期 | 实测 |
| --- | --- |
| P101 到期时只能归入等待成员 | [15 秒缺员](MISSING.png)，G1 第二帧已提交。首页运行中 1、已核实异常 1、等待成员 1、回执待查 0。[返回首页](home-return.png)仍选中原行。运行列表保留 MISSING 和成员关联节点搜索。 |
| 恢复计算后，等待发送与已发送未确认要分开 | [16 秒第三帧](PENDING.png)已提交。目标 A 生效后丢失响应，[回执待查](UNKNOWN.png)变为 1，等待成员归零。由首页筛到 A，进入原输出节点。[返回列表](receipt-return.png)仍聚焦原行，保留目标和关注范围。两次跳转都核对空间、图、实例、运行范围、V3、G1、节点与事件，没有跳到 V4。 |
| 原效果只能生效一次 | 查证接口两次 URL 一致，先 UNKNOWN 后 ACKNOWLEDGED。浏览器记录的 13 次运行请求均为 GET。接收端记录 1 次 PUT、1 次生效、3 次同键查询（含协调器）。缺身份 401，越权 403，错尝试 404，重复参数 400。 |
| 后续执行失败不得抹去既有回执 | [源时间回退](FAILED.png)时偏移 3 未提交，原提交序号 3 和已确认回执保留。重开日志核对原帧。 |

[离线反例](../../workbench-ui/tests/unit/run-joint.test.mjs)把同一事件标过期，汇总须转未知。替换为最新版本或删除原尝试，不得继续匹配原关注项。[页面回归](../run-overview/2026-12-23/README.md)覆盖切换空间后迟到响应、同名对象、撤权和窄屏。跨空间延迟由浏览器用例控制。

## 隔离报告和运行图

本轮另用 [SamplingTrialJointIT](../sampling/trial/README.md) 生成两版 P101 的完整及截断报告。按 `POST /api/workbench/spaces/{space}/graphs/{graph}/sampling-trial` 的响应校验，逐对象、端口、位置和时间匹配。[本轮摘录](trial.json)记录两侧独立范围和隔离前后正式提交序号 1。受控接收端未收到额外调用。

* 完整报告每版 59 条观察。[点输出](trial-point.png)的五笔读数相同，连续两笔 0.75 均保留。[HTTP 输出](trial-http.png)五笔存在差异，页面判失败。
* 每版只保留 12 条观察后，[截断报告](trial-short.png)只有一对 HTTP 读数，页面判证据不足。取样期间允许刷新，到时自动停止。
* [适配器](../../workbench-ui/tests/acceptance/diagnosis-trial.mjs)提供页面授权、事件、操作名和取样时钟，读取隔离执行结果。均温代理没有开放在线取样。未验证正式运行在线取样与候选自动配对。

[百泵两套来源](../pump-journey/linked/README.md)单独使用真实 Kafka 和两个 HTTP 接收端，运行接口与时钟由测试适配。15 秒 39/40、16 秒 0.79 MPa、18 秒等待、20 秒只查原请求。自然到期和显式失效另由页面回归区分。生产订阅自动推进、无输入自主过期、分布式恢复及完整双模式代理留给 C51、C52、C53 和 [#46](https://github.com/dengmawei/multimodal-rule-engine/issues/46) 对应路径，不计入本次前端验收。

## 复跑

Windows 11、Java 17、Node 24、Chrome 159、Python 3.11。按[诊断环境说明](../node-diagnosis/joint/README.md)准备隔离的 MySQL 8.0.46、Kafka 4.1.2、Nacos 2.5.2、MinIO、Nginx 和本地构建，设置 GEWU_JOURNAL_KAFKA_LIBS。以下从 platform 执行，所有路径变量指向本机测试工具。每步成功后继续。

~~~powershell
mvn.cmd -B -ntp -o -T 2 verify
Push-Location workbench-ui
npm.cmd run build
Pop-Location
python -X utf8 -B build-support/local-integration/run_diagnosis.py --kafka $env:GEWU_JOURNAL_KAFKA_LIBS --mysql $mysql --nacos $nacos --nginx $nginx --minio $minio --output (Join-Path $env:TEMP ([guid]::NewGuid().ToString()))
python -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -o -B -ntp -pl workbench-service -am test '-Dsampling.trial.joint' '-Dtest=SamplingTrialsTest,SamplingTrialJointIT' '-Dsurefire.failIfNoSpecifiedTests=false'
$env:DIAGNOSIS_TRIAL_DIR=(Resolve-Path 'workbench-service/target').Path
Push-Location workbench-ui
node --test --test-concurrency=2 tests/unit/*.test.mjs
node node_modules/@playwright/test/cli.js test --workers=1 run-monitor.spec.mjs home.spec.mjs graph-pressure.spec.mjs graph-temperature.spec.mjs
Pop-Location
Remove-Item Env:DIAGNOSIS_TRIAL_DIR
~~~

本轮基线全量 verify 通过 23 个模块、928 项测试，隔离定向测试 5 项。合入 [#107](https://github.com/dengmawei/multimodal-rule-engine/pull/107) 后，前端生产构建、201 项单测和上述 55 项 Chrome 回归通过。Vite 提示有压缩后超过 500 kB 的分块。未在合入后重跑全量 Maven 和均温代理。

首次直接复用旧探针时缺 FieldPipelineFixture，进程退出，该次作废。按[百泵复跑步骤](../pump-journey/linked/README.md#复跑)重新编译，合入 #107 后再以包含夹具的编译脚本执行，3 项通过。与 [#107 归档](../node-diagnosis/joint/README.md)逐字段比较，独立和混合两轮仅 U 帧摘要、隔离操作 ID 及其运行范围不同。同一轮内仍按原摘要核账，未要求跨轮摘要相同。
