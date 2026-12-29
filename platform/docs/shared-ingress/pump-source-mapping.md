# 双泵四点原报的五条来源映射 · #179

基线 `53b11f94`，实现和回归 `65bac2b6`。2026-12-29 在独立工作区验证来源选点、单角色边界和事件身份。没有启动五图、接管真实 Kafka 位置或签发运行授权。

## 复现差异与改动

基线可用下列命令在仓库根目录复核。工作台 SamplingAssets.project 对来源按已选 roles 投影，SamplingAdmission 复核机组摘要和成员。Worker 的 SamplingPump.subscription 遍历同一份四点快照的全部绑定，SamplingTopology.source 又要求每个已选点有解析输出端口。双泵单设备同报时，压差只解析 inlet、outlet，实时只解析 temp。若订阅点集仍含四点，两者都会遇到 GRAPH_READING_MISMATCH。

```powershell
$hostPath = 'platform/worker-service/src/main/java/io/gewu/platform/worker/host'
git show "53b11f94:$hostPath/SamplingPump.java" | Select-String 'content.bindings' -Context 0,9
git show "53b11f94:$hostPath/SamplingTopology.java" | Select-String 'frame.points|GRAPH_READING_MISMATCH' -Context 1,1
```

- SamplingSelection 只接受唯一来源节点的解析输出。先核对固定依赖摘要、readPoints、所有成员和必需角色的设备、业务点、字段、类型、单位、流及解析修订。多角色快照构造时已拒绝重复采集点、业务点和缺失角色。全部通过后，才按每个设备承担的角色生成入口依赖。采样原报仍含四点。
- SamplingTopology.source 在还原时复核该设备承担的完整点集。缺点、沿用旧四点全选或夹带未选项一律拒绝。SourceReport 对照原字节摘要、声明流、设备、采样时间、接管顺序和完整点码。TemperatureInput 只接收单角色 AssetBindingSnapshot，按已冻结的模板点和物理字段定位温度。窗口实体为泵，告警实体为机组。
- 与暂停的 C104 交叠仅需关注 SamplingPump 构造和 subscription，以及 SamplingTopology.source 的来源还原。后续整合须保留 SamplingSelection 在生成分支前的核验、还原时的精确点集和 SourceReport 原件检查。不能把合并读取许可、运行进度或订阅摘要从一个分支直接移给另一个。未合并其他分支，未改执行协议、工作台、控制、算子或限额。

## 两种入口的原件

读取[原样本](../../build-support/local-integration/pump-samples/v2/two-minutes.json)、[原资产](../../build-support/local-integration/pump-samples/v2/assets.json)及[独立预期](../pump-samples/v2/two-minutes.csv)。工作区文件 SHA-256 依次为 `9a459862fd42c745bdba059f1f5f9ffc4db98e8393857e77f75b6221d233fd7f`、`e27accc3a6beaa73983ac896c6212a12ed97933174409daad5ab6af4c30447f6`、`5d9ec99f539fc04d15f82cba1f394eed5b6921ec89bc313d416a305fdeb8d06a`。换行转换会改变工作区摘要。

| 目录 | 设备与成员 | 物理分区和位置 | 报文字段 |
| --- | --- | --- | --- |
| registry/pump-lab | D1 → P101，D2 → P102 | 0，1 至 50 | inlet、outlet、temp、power |
| readonly/factory-a | iot-801 → P101，iot-802 → P102 | 2，801 至 850 | p_in、p_out、de、kw |

日期、时区、起点、采样秒、到达秒、设备、位置及四项值取自原件。采用既有 PowerGraphFixture 的字段映射，设备直接取清单。目录名含平台标识禁止的斜线，以 origin- 加原名 UTF-8 十六进制无损表示。每个模式的每个样本只生成一份设备属性原文。SamplingEventJsonCodec.report 解析为同一条 Report，各来源视图只改业务主体和所选点。s1 至 s50 保留为业务对照键。按物理来源、分区和位置派生的 50 个采样组在五个视图中逐条相等，两个来源之间没有共用的采样组。

每种模式各有 48 条落在 [0,120) 秒，P101 和 P102 各 24 条。s49、s50 在 120 秒，作为下一周期的独立原报保留。对照动作顺序为 24 报后 progress、coverage、timer，42 报后 timer，48 报后 progress、coverage，50 报后 expire。未把这些样本动作转换成设备证明、调度截止或外发许可。

## 逐图结果和缺项

| 路径 | 本轮实际核验 | 尚待功能验证 |
| --- | --- | --- |
| 压差 | 真实 asset.input 规划包解析输出，Worker 按一条采样组还原同泵两点，保留入口和出口值及 ORIGINAL_VALID | 正式关联、48 笔 0.70 MPa、独立效果及边界后两报的下一周期归属 |
| 实时均温 | 每报只交给 temp 端口，核对原设备、原值、时间、位置和多角色原摘要 | 正式换键、统计包的全量判断流及发布效果 |
| 窗口均温 | 按独立单点快照生成 windowReading，核对温度、原组身份和原采样加 15 秒的有效截止 | 两次合法截止、正式两窗 90 和 81.75 ℃，同窗等权结果 |
| 机组告警 | 按单点快照映射并依原顺序调用 GroupTemperatureSnapshot.capture，对照 CSV 的 48 个实时均温预期。首报 UNKNOWN，齐员后 90 ℃，75 秒 s31 为 84.50 ℃，s32 为 79.00 ℃ | 逐设备受信进度、正式告警的 60 秒触发与 105 秒恢复、告警回执 |
| 分钟功率 | PowerSource.capture 对同一原报取 60 kW 和原采样组，另核逐报非实测与 BAD | 本轮没有签发进度或计算积分。独立 Kafka 与 HTTP 交付见[前项证据](../../operator-examples/power-integral/verify/minute-power-http.md)，不能计入本轮同源结果 |

原正例无逐报质量字段。只按既有原始有效数值来源和功率 MEASURED_GOOD 的输入条件检查映射，未验证现场是否有权作该承诺。对四点 v1 原报，采样、窗口和告警遇到未声明的质量或额外字段时拒绝整报，不能把功率的 measured 或 quality 借给温度。功率 PER_REPORT 单独保留实测标志、质量和原采样组。原报缺温度或空值拒绝，缺员或旧值恰好到期的机组快照为 UNKNOWN，均温为空。反例还包括同位置重发与异文、偷换设备或来源、缺少第二台泵的投影、角色错配、撤销读点权限、错误空间范围以及把多角色正文交给单角色读取器。

单角色正文与多角色正文按同一清单分别冻结，仅验证生产解析和映射函数。没有从多角色降格生成单点许可。正式运行仍要求资产方独立冻结，工作台以当前授权回读并核对目录和精确引用。未启动任何目录或签发服务。

旧 SamplingChannel.Storage 限 32 条，窗口和告警的 Start 又限定来源范围不超过原额度。窗口 EventChannel.Start 同一成员只接受一个截止，完整两分钟不能在本次授权中用两次截止代替。告警 AlarmSource 只排出时间严格小于可信进度的读数。ManagedTimeHost.confirmed 在每个输入前排到期动作，EventPackages.binding 使用 CLOSE_INTERVAL，相同到期时刻先于更新。以上为代码核对，未伪造逐设备 VERIFIED_MARKER，未实跑 60 或 105 秒的跨阶段顺序。恢复、同源跨运行读取、真实提交和五图交付均待验证。

## 复跑

Java 17，进入 platform 目录，在独立 PowerShell 中使用预热的离线仓库。第一步生成本轮来源包供第二步只读规划，未启动包服务。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$settings = (Resolve-Path build-support/maven-central.settings.xml -ErrorAction Stop).Path
$repo = (Resolve-Path -LiteralPath $env:REPO -ErrorAction Stop).Path
$common = @('-B','-ntp','-o','-gs',$settings,'-s',$settings,"-Dmaven.repo.local=$repo",
    '-Dsurefire.failIfNoSpecifiedTests=false','-am','test')
mvn @common -pl operator-examples/field-calculation '-Dtest=io.gewu.examples.fields.ArchiveTest,FieldSemanticsTest'
if ($LASTEXITCODE -ne 0) { throw 'Source archive unavailable' }
mvn @common -pl worker-service '-Dtest=SharedPumpSourceTest,BranchTimelineTest,ManagedTimerTest,GroupTemperatureSnapshotTest'
```

归档和字段语义 1 + 6、机组温度快照 2、Worker 原报映射 3、时间线 8、定时器 2，共 22 项通过。失败、错误、跳过均为 0。重点用例见 [SharedPumpSourceTest](../../worker-service/src/test/java/io/gewu/platform/worker/host/SharedPumpSourceTest.java)。Git 提交时提示共享 packed-refs.lock 已存在，未清锁，逐次核对提交及父提交。未启动 Kafka、服务栈、浏览器、代理、虚机、C104、性能或全量测试。本记录不作五图验收。
