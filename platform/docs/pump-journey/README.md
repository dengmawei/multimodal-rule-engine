# 百泵生产、统计与看板交付联验

[#89](https://github.com/dengmawei/multimodal-rule-engine/issues/89) · 2026-12-24 北京时间 · main 基线 `9576e4c` · [用例 aff9092](https://github.com/dengmawei/multimodal-rule-engine/commit/aff90928c469b704f032762112d38f252c9908c1)

**第 7 批百泵联验通过。** 独立与混合两轮都从 Chrome 保存的范围出发，在隔离环境将 U、V、H 串到同一批点更新和原回执。[联合记录及复跑步骤](linked/README.md)区分了实际执行的算子、Kafka、HTTP 与测试代管的控制入口、订阅和时钟。没有改生产代码、配置、权限或存储。完整双模式代理验收留给第 9 批。

以下保留 [#98](https://github.com/dengmawei/multimodal-rule-engine/pull/98) 的固定响应和分项实测。初轮三条规则各用一组输入，当时未签收。下文各项结果及限制均以初轮为准。

同步 [#97](https://github.com/dengmawei/multimodal-rule-engine/pull/97) 后在 `29831ef` 重跑 193 项前端单测及 3 项新增 Chrome 用例，均通过。该合并涉及均温 Worker 和旧控制入口，百泵脚本未指定旧生命周期选项。下文 Maven、服务联验、截图和 12 项浏览器回归均取自同步前，未在新基线上重跑服务。

## 两套固定响应的 Chrome 记录

[浏览器用例](../../workbench-ui/tests/browser/pump-journey.spec.mjs)在回环 Vite 上操作 Vue，拦截 API。[目录和时间脚本](../../workbench-ui/tests/acceptance/pump-journey/sample.mjs)从同一百泵名册构造设计场景，[运行投影](../../workbench-ui/tests/acceptance/pump-journey/observations.mjs)分开生成三个运行、四行观测。U 的范围读自页面实际提交的草稿，V 保留原机组分母，H 取 GB20 恢复值。发布和启动由独立用例覆盖，保存草稿不会实际创建三个运行。

| 路径及操作 | 预期和结果 | 独立来源 | 混合来源 |
| --- | --- | --- | --- |
| F1、F2 按 GA20、GB20 预检 | P061 缺入口、P062 直报，98 台符合。补 D061.inlet 后仍须手动排除 P062。草稿 R1 → R2，逐台核对 198 个业务点及其绑定 R1 | [初检](browser/local-missing.png) → [确认](browser/local-scope.png) | 两张图与左侧分别逐字节相同，仅保存一份 |
| U 生产，F2、F5 | 补绑和草稿保存各一次。U20 运行版 V2 为 99/99，来源实例不同 | [本地 R1](browser/local-producer.png) | [外部 R2](browser/hybrid-producer.png) |
| V 统计，F4、F5 | V3 的 GA20 始终 60/60。GB20 含 P062 直报，14.999 秒 40/40，0.7975 MPa。15 秒 P061 到期，39/40 无均值。16 秒恢复，(39 × 0.80 + 0.40) / 40 = 0.79 MPa | [到期](browser/local-expired.png) → [恢复](browser/local-recovered.png) | [到期](browser/hybrid-expired.png) → [恢复](browser/hybrid-recovered.png) |
| H 看板，F5 | V5 在 15 秒收到失效，当期无发送。18 秒持有 16 秒结果，等待 20 秒周期，无交付责任、无查证按钮 | [正常等待](browser/local-period.png) | [正常等待](browser/hybrid-period.png) |
| H 回执，F5、F6 | 从首页进入三个运行，按 B 筛选。20 秒 A 已确认，B 未知。首次只查仍未决，二次查同一尝试取得回执。待刷新权威投影后才显示零待结，返回保留筛选与焦点 | [未知](browser/local-unknown.png) → [确认](browser/local-confirmed.png) · [请求](browser/local.json) | [未知](browser/hybrid-unknown.png) → [确认](browser/hybrid-confirmed.png) · [请求](browser/hybrid.json) |

- F1 使用[本地](../../contract-json/src/test/resources/source-catalog/v1/local/stream.json)与[混合](../../contract-json/src/test/resources/source-catalog/v1/hybrid/stream.json)的 pump-pressure 流 R1。解析 R1 为 inlet/outlet，R2 为 p_in/p_out。上述两套从目录响应开始，未执行文件导入或外部同步。[单测](../../workbench-ui/tests/unit/pump-journey.test.mjs)拒绝同码异源补绑、遗漏或误纳直报、替换原尝试，复核原时间的正文摘要。
- F3 单独复跑[压差准入](../../workbench-ui/tests/browser/graph-pressure.spec.mjs)，pressure 草稿 R7、P001、目标 dp R2。未绑定、争用及修订变化阻断。[已发布未启动](browser/published.png) → [等待容量](browser/capacity.png) → [启动应答丢失](browser/unconfirmed.png) → 原请求经 202、403 再到确认，[等待上游](browser/waiting.png)。没有重复启动。未把这条单泵记录当作 U 发布。
- 接口沿用当前基线。控制侧 `GET assets`、`GET acquisition/catalog`、`POST assets/bindings`，工作台 `POST graphs/U/saves`。控制侧 `GET runs` 和 `GET runs/{operationId}/deliveries` 依照[查证契约](../../workbench-ui/src/run/diagnostics.js)核对空间、原运行、版本、代次 7、组、输出、目标、绑定、效果、尝试和摘要。运行图的分母、读数、失效原因和下一周期仍按[可选字段样例](../node-diagnosis/README.md)提供。

## 独立实测及差异

### 百泵资产与草稿

第一轮 Worker 在 95 秒内未绑定回环端口，未进入浏览器，未计通过。

第二轮在计算专项完成后使用新目录、原超时和原断言复跑[百泵脚本](../../workbench-ui/tests/acceptance/pressure_batch.py)。Chrome 159.0.8154.113 经 Nginx 加载生产构建，未拦截 API。隔离 MySQL 8.0.46 上通过服务登记资产并回读。这里使用 v1 的 G1、G2，P061 缺**出口**，与上表的缺入口分别记录。

1. [初检](proxy/initial.png)识别 98 台可用，排除两台后保存 98 台方案为 R1。补 D061.outlet，原草稿逐字段不变。
2. 仅排除 P062 后确认新增 P061。[分组](proxy/split.png)为 60、39 台，[统一组](proxy/unified.png)为 99 台。[独立回读](proxy/groups.json)逐台核对 198 项绑定，D062.delta 保留直报，原消费两组仍为 60、40 台。
3. [草稿回读](proxy/draft.json)确认 R2 的两组均为 R1，15、20、30 秒分别 60、38、1 台。此处只写范围和参数，空图分析为 PARTIAL，未取得正式发布或执行证据。

### 同泵计算、订阅与分组

- [Worker 调度回读](joint-evidence.txt)使用 P101、P102 交错输入。单条 13 批、合批 9 批，换代后 13 步原文相同，逐笔符合[压差预期](../../operator-examples/result-output/verify/joint/joint-clock.csv)。位置 5 重投去重，4 秒与 6 秒同值 0.75 各保留一条。前 10 秒点更新 5 次，每次、变化、周期目标分别 5、4、2 次。
- F4 用[探针](../../workbench-ui/tests/acceptance/pump-journey/PressureSubscriptions.java)从上述回读中只取五次点更新，按原结果 ID 和秒数构造单点位置 1～5。调用资产服务 [PointActivity](../../asset-service/src/main/java/io/gewu/platform/asset/PointActivity.java) 生成[三个窗口](../../workbench-ui/tests/acceptance/pump-journey/subscriptions.json)，与页面输入逐字段相等。点 P101.dp 绑定 R3、代次 2、订阅确认和故障窗口由测试指定。页面 `GET assets/instances/P101/points/P101.dp/dependencies` 为固定响应，无写入。
- [位置 2 缺失](browser/gap.png)时，常驻和恢复均只核对至 1。[仅保留 4、5](browser/retention.png)时两者超保留，不能声称追平。首次从 4 之后开始，两轮均只计 1。[补齐并重查](browser/subscribed.png)后为 5/1/5，恢复补 2～4 共 3 条，末值 0.85 MPa。首版手写响应误把常驻列为已追平，复核 Java 窗口后已替换，未保留该错误轮截图。这里验证连续窗口和显示，不证明运行自动找回丢失数据。
- [MemberPipelineIT](../../operator-examples/member-aggregation/src/test/java/io/gewu/platform/worker/host/MemberPipelineIT.java) 实际加载分组和统计算子，在 GB20 复现 40 → 39 → 40 及 0.79 MPa。输入为单独注入的行，临界时刻由保留原时间的 P062 回调推进。尚未核实无输入时自动撤回和真实跨规则传递。
- [v1 离线复算](../pump-samples/README.md)三表 13、22、216 条均相同，12 项测试通过。其 G2 在位置 201/202 从 39 恢复到 40，均温恢复补 2 条。这些记录与 GB20 的秒数、P101 压差补 3 条分开。

### 回环 HTTP 和原尝试

[本轮交付记录](delivery.json)由[双轮独立核对脚本](../../operator-examples/result-output/verify/joint/http/verify.py)汇总。并行和满载各启动独立 Kafka、Redis 和 4 个 HTTP 接收进程。控制侧回放前述 13 步，逐条比对请求、落地正文、原时间、摘要、尝试和回执。两轮各 14 次 PUT，含第 15 秒重复周期 1 次和另一个只发新值的对照目标 2 次。每轮 Redis 回读 5 个点值。

变化目标第 2 次生效后丢回执。对同一效果查 3 次，前两次受阻，重开日志后仍未决，最后取得原证明。全程尝试号 1，其他目标先清空，恢复后全部无积压。两轮 common 与[归档](../../operator-examples/result-output/verify/joint/http/observations.json)相等。本项使用 P101 的已提交输出，与页面 GB20 的两次查询分开。

另跑 Worker [HttpDeliveryIT](../../worker-service/src/test/java/io/gewu/platform/worker/commit/HttpDeliveryIT.java) 及[独立校验](../http-delivery/worker/verify_receipts.py)。A 为 4 请求、4 笔确认，B 为 8 请求、3 笔确认。两个接收端文件与归档一致，积压文件仅经过毫秒数不同，轮次文件仅集群和主题标识不同。该双目标故障专项没有百泵输入。

## 初轮差异和正式环境交接

[批量应用 #73](https://github.com/dengmawei/multimodal-rule-engine/issues/73)、[测点 #74](https://github.com/dengmawei/multimodal-rule-engine/issues/74) 已关闭。[发布 #75](https://github.com/dengmawei/multimodal-rule-engine/issues/75)、[运行 #45](https://github.com/dengmawei/multimodal-rule-engine/issues/45)、[诊断 #76](https://github.com/dengmawei/multimodal-rule-engine/issues/76) 尚开放。C50、C52、C53、C68 是实施计划代号。核对本地任务草案和主线，尚未取得这四项串联同一批运行的正式样本。

1. C68、C50 需提供两种接入的真实目录修订、部分成功后逐项查证、同一冻结模板及 U 正式发布写权，核对 99 组配对、直报占用、双目标、试算无外写及改稿不影响原版。
2. C53 核对 U、V、H 原运行的点、绑定、分区、代次、提交位置和独立订阅进度。补测上游未启动时直报独占 1/40、停更不联停、重启接管、缺口与保留边界。
3. C52 核对同一 GB20 事件的失效、接管、定时不发送顺序和恢复原时间。将 H 的真实效果 ID、请求、原尝试、查询和接收端逐笔对账。补测多 Worker、限时采样撤权、跨空间重新授权和原事件过期。
4. 将以上同候选原件交 [#46](https://github.com/dengmawei/multimodal-rule-engine/issues/46) 与 C56，按[双模式矩阵](../../workbench-ui/tests/acceptance/proxy-review/README.md)另做第 9 批完整代理联验。本目录不增加矩阵签收数。

## 复跑

Windows 11 x64、Java 17.0.19、Maven 3.9.10、Python 3.11.9、Node 24.14.1、Vue 3.5.46、Playwright 1.65.1、Chrome 159。Chrome 页面样本视口 1440 × 1000。全量 Maven verify 23 模块、923 项测试，前端生产构建、193 项单测和 12 项定向 Chrome 回归通过。六个 Java 专项类共 32 项通过，与全量结果有重叠。未跑其余浏览器全套。按[本机联调准备](../local-integration/README.md)准备缓存和回环工具。每条命令成功后再继续，在 platform 下执行。

~~~powershell
$env:MAVEN_OPTS='-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -ntp -o verify
python -B -X utf8 build-support/local-integration/pump_reference.py
python -B -X utf8 -m unittest discover -s build-support/local-integration -p test_pump_reference.py
Push-Location workbench-ui
npm.cmd ci --no-audit --no-fund
npm.cmd run build
node --test --test-concurrency=2 tests/unit/*.test.mjs
$env:PUMP_JOURNEY_EVIDENCE='../target/pump-screens'
$env:ADMISSION_EVIDENCE=$env:PUMP_JOURNEY_EVIDENCE
New-Item -ItemType Directory -Path $env:PUMP_JOURNEY_EVIDENCE -Force | Out-Null
node node_modules/@playwright/test/cli.js test pump-journey.spec.mjs graph-pressure.spec.mjs run-monitor.spec.mjs rule-trial.spec.mjs outputs.spec.mjs -g '百泵|压差独立时序|压差发布|随发布建点|causes|sampling|摘要直达|pressure |逐目标|转发|阻断|虚拟点'
Pop-Location
~~~

以下需将 `GEWU_JOURNAL_KAFKA_LIBS` 指向 Kafka 4.1.2 的 libs，`$redis` 指向隔离 Redis 5.0.14.1 可执行文件。Python 环境已安装 `build-support/local-integration/requirements.txt`。此次另用 `confirm.py --sample` 对照外置压差联验样本，仓库内可直接按冻结 CSV 复核。

~~~powershell
python -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -B -ntp -o -pl operator-examples/field-calculation,operator-examples/member-aggregation,control-service -am '-Pfield-pipeline,member-pipeline' test '-Dtest=FieldPipelineIT,JointOutputIT,MemberPipelineIT,PartitionCoordinatorTest,HttpDeliveryTest,HttpDeliveryIT' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 operator-examples/result-output/verify/joint/confirm.py
python -B -X utf8 build-support/local-integration/pressure_delivery.py --kafka $env:GEWU_JOURNAL_KAFKA_LIBS --redis $redis
Copy-Item docs/http-delivery/worker/verify_receipts.py worker-service/target/http-isolation/
python -B -X utf8 worker-service/target/http-isolation/verify_receipts.py
~~~

在同一构建上取资产模块测试类路径。重算窗口写入 target 后与浏览器夹具比对，不覆盖夹具。

~~~powershell
$report=[xml](Get-Content -Raw -Encoding utf8 asset-service/target/surefire-reports/TEST-io.gewu.platform.asset.PointActivityTest.xml)
$cp=($report.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
$dir='workbench-ui/tests/acceptance/pump-journey'
javac -encoding UTF-8 -cp $cp -d target/journey-classes "$dir/PressureSubscriptions.java"
if ($LASTEXITCODE -ne 0) {throw '订阅复核中断'}
java -cp "target/journey-classes;$cp" io.gewu.platform.asset.PressureSubscriptions operator-examples/field-calculation/target/joint-clock.csv target/subscriptions.json
if ($LASTEXITCODE -ne 0) {throw '订阅复核中断'}
node --input-type=module -e "import assert from 'node:assert/strict';import {readFileSync} from 'node:fs'; const read=p=>JSON.parse(readFileSync(p)); assert.deepEqual(read('target/subscriptions.json'),read('$dir/subscriptions.json'));console.log('PASS asset windows GAP, RETENTION, CURRENT')"
~~~

百泵专项按[代理步骤](../pressure-batch/README.md#复跑)设置 `$services`，使用 MySQL 8.0.46、Kafka 4.1.2、Nacos、MinIO、Nginx。输出目录必须不存在，联验自建临时进程、数据和凭据。

~~~powershell
python -B -X utf8 workbench-ui/tests/acceptance/pressure_batch.py @services --output (Join-Path $env:TEMP ([guid]::NewGuid().ToString()))
~~~
