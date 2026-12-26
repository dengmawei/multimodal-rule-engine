# 运行观测、限时取样与隔离试算

2026-12-26，北京时间。对应 [#114](https://github.com/dengmawei/multimodal-rule-engine/issues/114)，主线基线 `c9de632`，原帧及时间线迁入 `0b67e4c`，接口和页面 `5b197ff`。随后合并 `ef63abc`，联合验证候选 `48be346`。再合并双泵正式运行 `4c6f2b0`，服务代码为 `020a640`，双泵联调探针为 `8e8afc9`。最终合入版本交接 `3bda2b6` 后复验 `ea14aa8`。Windows 11、Java 17、Maven 3.9.10、Node 24、Chrome、本机回环 Kafka 4.1.2 和临时 MySQL 8.0.46。只使用测试身份、临时卷和本机构建的算子包。

## 读取与授权

- `GET /api/control/spaces/{space}/runs` 需要 READ 和 RUN_VIEW。首页与运行页沿用运行范围、图、版本、组、节点、事件和持有代次。概况不下发试算输入。均温宿主在提交后维护最近 8 个观测点，换主清空历史。冻结只停浏览器轮询，不能暂停计算。原帧查证需要同一代次的完整帧引用，查回原目标需要绑定、效果、摘要和尝试号。均温目标使用原端点查询，通用采样读取 Worker 最近登记的交付进度，不驱动外写。
- 通用采样按已安装的固定 Worker 会话寻址。宿主在确认后用 `PreparationLedger.observe` 交入本组最近的帧、分区日志和可选输入解码器。登记核对原批、节点、阶段与许可。宿主负责在成员变化、周期判定和交付推进时更新报告。时间使用 Unix 毫秒。概况取 `POST /internal/worker/run-diagnostics`，复核激活摘要和控制库决定。无帧时保留等待，许可失效、对端不可用和帧过期均不能显示正常。未观测节点不推断成功。
- 限时取样默认关闭。部署时在 [Nacos 模板](../../../config-examples/nacos/control-service.yaml) 开启 `gewu.run-start.diagnostic-capture-enabled`。用户另需 SAMPLE_RESULT_READ，外置 [sample.result-fields](../../../config-examples/control-run-start.properties.example) 需允许 entityKey、eventTime 和全部输入角色，如 payload.inlet、payload.outlet。装配开关修改后重启 Control。关闭时仍可读取非敏感概况。未增加数据库迁移或凭据。
- 对授权节点调用 `POST /api/control/spaces/{space}/runs/{operationId}/captures`，正文使用下方格式。首次传空窗口，后续携带返回的 windowId 和原 target。提前停止传 stop 为 true。窗口只在原控制实例有效，路由需保持一致。原事件、版本或归属变化应重新定位。返回示例见 [Control 响应](observation-http.json)。

~~~json
{
  "target": {
    "operationId": "run-example",
    "graphId": "pressure",
    "runScope": "run-example",
    "version": "V7",
    "ownerEpoch": "1",
    "groupId": "G1",
    "nodeId": "source",
    "eventId": "event"
  },
  "windowId": null,
  "stop": false
}
~~~

同一用户及定位只开放一个窗口，实例最多 128 个。15 秒或 8 个不同提交位置即结束，重复位置不计数。只在内存保留窗口身份、时间和进度，结束即移除，断联残留在下一次开窗回收。服务不留存输入正文。概况和样本均禁止缓存。取样只覆盖轮询命中的位置，不能证明输入无缺口。转试算由用户触发，按当前正式修订及指纹调用工作台的 [隔离接口](../../sampling/trial/README.md)，不携带生产许可。试算另行检查调试权限，不自动生成通过结论。若试算原修订已不可读，工作台应拒绝运行。

| 结果 | 消费方处理 |
| --- | --- |
| ACTIVE | 可继续读，重复位置的 sample 为空 |
| LIMIT / EXPIRED / STOPPED | 已达上限、到期或手动结束。只允许使用已取到的短样本 |
| REVOKED / CHANGED / UNAVAILABLE | 权限不足、原定位失效或读取不确定。清除本页样本，不能据此报告正常 |
| HTTP 400 / 413 | 请求身份不匹配、格式或大小错误 |
| HTTP 401 / 403 / 404 | 无身份、无观测权、定位或窗口归属不匹配，或功能未开启 |
| HTTP 429 / 503 | 重复开窗、并发额度耗尽或观测不可用。不得转成运行命令 |

## 分层联调与证据

| 范围 | 本轮结果 |
| --- | --- |
| [#102](https://github.com/dengmawei/multimodal-rule-engine/issues/102) 与 [#104](https://github.com/dengmawei/multimodal-rule-engine/issues/104) | 点流测试核对初始化、失效、边界。独立 MySQL 迁移控制与资产库，16 条命令结算完成。MockMvc 经 Control 控制器读取正式许可，工作台、包和 Worker 应答受控。[响应](observation-http.json)展示授权前提下的首条输入与撤权后的空正文。换代后原请求被拒，连接池和临时进程关闭。 |
| [#87](https://github.com/dengmawei/multimodal-rule-engine/issues/87) | 真实包和独占 Kafka，固定 Worker 先验完整激活，再读取已提交批。概况解码输入 0 次，取样 1 次。隔离压差为 0.70，日志位置不变，关闭日志和命令后禁止继续读取。另一路回环 Feign 试算在正常、截断和加载失败后核对[原批和外写计数](trial-isolation.json)。 |
| F5 与 [#76](https://github.com/dengmawei/multimodal-rule-engine/issues/76) | 页面固定样本复核[提前停止](capture-stop.png)、[转隔离试算](capture-trial.png)、[撤权清零](capture-revoked.png)及冻结不发运行命令。Java 另测第八条终止、截止时刻、慢读后撤权、停止后迟到响应、跨代拒绝、隐藏字段和不重复计数。 |
| F5、F6 与 [#89](https://github.com/dengmawei/multimodal-rule-engine/issues/89) | [本地](local.json)和[混合来源](hybrid.json)均用实际算子包、Kafka 及两路 HTTP 接收端。GB20 在 12 秒 40/40，15 秒[到期](hybrid-expired.png)为 39/40，[明确撤回](hybrid-invalidated.png)，16 秒[恢复](hybrid-recovered.png)为 40/40、0.79 MPa。18 秒[等待周期](hybrid-period.png)，20 秒 B [回执未知](hybrid-unknown.png)，原尝试查询两次后[确认](hybrid-confirmed.png)。A、B 各一次 PUT，B 两次 GET。两轮对比均记录 RELEASED。订阅主线合并后重跑，V 入口 298 批、100 条交接，H 入口 6 批、4 条交接。原会话关闭后取样和订阅均拒绝继续读取。 |
| F6 与 [#45](https://github.com/dengmawei/multimodal-rule-engine/issues/45) | [首页](home-evidence.png)到运行、筛选、节点及原目标，检查[跨页返回](mobile-return.png)、原事件失效、浏览器前进后退与权限撤销。 |

**双泵正式发布联验**　[#113](https://github.com/dengmawei/multimodal-rule-engine/issues/113) 的[分区探针](../../../build-support/local-integration/ReleasePartitions.java)使用临时 MySQL、实际 ZIP、独占 Kafka 和回环接收端。两台泵交替上报，逐次提交后从原批读取事件，核对回环原文摘要与角色值。概况无样本，六次单次取样均未推进来源位置，输入与浏览器隔离试算的六条测试行一致。浏览器试算前后六个分区位置一致。正式交付的逐次目标有六个效果，变化目标四个，丢回执后 GET 核对原尝试，两端积压归零。[样本、分区、回执及查询记录](pressure-confirmed.json)来自本轮。该探针直接调用 Worker 账本，窗口及授权由上面的 Control 联验覆盖。

主线已含历史节点定位和请求校验。先比较本地 `preserve/point-follow-2bb8538` 工作树的诊断改动、Java 和 Python 探针，保留原件。只迁入服务端观测、查证和测试。旧探针使用手动登记的独立均温运行及特定源偏移，本轮未把它或旧截图当作新证据。

## 复跑与限制

在 platform 下执行。先按[本机环境](../../local-integration/README.md)准备专用工具和 Python 依赖，按[百泵探针](../../pump-journey/linked/README.md)构建包、跑 FieldPipelineIT、MemberPipelineIT、HttpDeliveryTest 并编译探针。避免在同一工作树并行重编 SDK。

~~~powershell
$env:MAVEN_OPTS='-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
mvn.cmd -o -B -ntp verify
python -X utf8 operator-examples/result-output/package-operator.py
$env:GEWU_JOURNAL_KAFKA_LIBS=$kafkaLibs
mvn.cmd -o -B -ntp -pl control-service,workbench-service,build-verification -am test '-Dsampling.trial.joint' '-Dtest=PointSubscriptionIT,PointSubscriptionTest,EngineeringGuardsTest,DiagnosticCaptureTest,SamplingObservationTest,PointRunObservationsTest,PartitionCoordinatorTest,PointStreamTest,PointActivityTest,SamplingGateTest,SamplingTrialsTest,SamplingCompilationTest,SamplingTrialJointIT' '-Dsurefire.failIfNoSpecifiedTests=false'
& $python -B -X utf8 control-service/src/test/scenarios/sampling-admission/verify.py --mysql $mysql
& $python -B -X utf8 build-support/local-integration/pressure_release.py --mysql $mysql --kafka $kafkaLibs --output target/release-confirmed
mvn.cmd -o -B -ntp -pl control-service -am test '-Dtest=TransferProjectionTest,PointRuleTest,DiagnosticCaptureTest,PointRunObservationsTest,PartitionCoordinatorTest,PointActivityTest,SamplingGateTest,SamplingObservationTest' '-Dsurefire.failIfNoSpecifiedTests=false'
Push-Location workbench-ui
npm.cmd run build
node --test --test-concurrency=2 tests/unit/*.test.mjs
$env:RUN_EVIDENCE="$PWD/../target/run-proof"
node node_modules/@playwright/test/cli.js test run-monitor.spec.mjs --workers=1
$env:PUMP_JOURNEY_LINKED='1'
$env:PUMP_JOURNEY_EVIDENCE="$PWD/../target/pump-linked"
node node_modules/@playwright/test/cli.js test pump-journey.spec.mjs --workers=1
Pop-Location
~~~

[按轮次汇总](checks.txt)。同步订阅主线后 Java 定向 71 项含工程检查，MySQL 联验另 1 项，工作台单测 203 项，运行浏览器 23 项和百泵 4 项通过。转试算按钮增加点击校验后单独复测。早期包未构建、SDK 摘要不一致、未提供 Kafka 库目录、误把连线端口名当成输入泄露的轮次均未计通过。补齐制品和环境，按 JSON 字段核对敏感正文后重跑。

在 `48be346` 上并行构建时，制品检查先于包服务打包完成而失败。保持原检查，串行全量 Maven verify 通过 23 个模块。合入 [#117](https://github.com/dengmawei/multimodal-rule-engine/pull/117) 后，定向重跑 72 项通过，含新增双泵编译用例。双泵联验第一轮与 Control 重编译重叠，下一轮误用了旧的单对象输出包。等待编译完成并从当前 JAR 重建 ZIP 后换新库重跑通过。同步 [#105](https://github.com/dengmawei/multimodal-rule-engine/issues/105) 后控制服务 48 项、工作台生产构建、210 项单测和 24 项运行页 Chrome 回归通过，含双分区交接与撤权。各轮有重叠。

本轮按接口分段验证。百泵运行投影和页面时钟仍来自[联验适配器](../../../workbench-ui/tests/acceptance/pump-journey/bridge.mjs)，未将浏览器样本当作新服务端在线百泵结果。Worker 取样由测试宿主按提交边界登记。未部署生产，未测跨机故障接管或双模式 Nginx 全链路。后续 C55、C56、C57 和 [#46](https://github.com/dengmawei/multimodal-rule-engine/issues/46) 需在同一正式宿主串联持续登记、跨机交接、代理授权和真实用户验收。[#115](https://github.com/dengmawei/multimodal-rule-engine/issues/115) 的详细订阅与恢复语义见[订阅记录](../../point-subscriptions/README.md)。
