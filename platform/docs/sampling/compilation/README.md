# 多节点采样计划与拒绝样例

[M2 C66 · #72](https://github.com/dengmawei/multimodal-rule-engine/issues/72) · F2 编排与 F3 发布准备 · 2026-12-23

基线 `4223f1316d449638d634023a4885535facd2d487`，实现 `f5bd4337c213b73b1b1c0243b4db13fb79532829`。本机 Windows 11、Temurin 17.0.19、Maven 3.9.10。样本来自 [SamplingCompilationTest](../../../workbench-service/src/test/java/io/gewu/platform/workbench/graph/application/SamplingCompilationTest.java)。测试直接调用输入、同泵关联、四则、分组、集合统计和结果输出的 Java 实现。包摘要由算子类型构造，目录代次、验证尝试、用户、资产和目标均为离线替身。这些摘要不能用于部署。

## 接口与样本

工作台沿用 `POST /api/workbench/spaces/{space}/graphs/{graph}/plan-preview`。请求含 `saveId`、`expectedRevision`、`title`、`graphJson` 和 `editorStateJson`。把[八节点业务图](draft.json)序列化为 `graphJson` 字符串，布局另放 `editorStateJson`。真实调用须使用本人获准的图、修订、包和目标。[准入配置](../../../config-examples/README.md)中的精确包和规范配置必须匹配。更改配置后需重新核对准入。

- [公开计划](plan.json)对应 `analysis.plan`。旧阶段、交换和终结摘要不变。采样图增加 `sampling.nodes[]` 和 `sampling.routes[]`。节点用 `nodeId` 标识实例，`stageId` 连接阶段，状态按节点和业务键计量。读写项列明资源 ID、摘要、权限，写入另含目标修订。禁止用包摘要或类型合并节点。
- 路由按 `edgeId` 定位，字段身份为 `fromNode + fromPort + fieldId`。在 `toNode + toPort` 读取，输出映射另给 `targetField`。字段有类型、可空性、单位和语义。组路由附 `relationId`，执行端须使用目标节点的冻结关系查成员并换键。卡片坐标只影响编辑请求的 `inputFingerprint`。
- [撤权诊断](preview-errors.json)来自 Java 预览接口的 `analysis.diagnostics`，对应 `status=INVALID`、`plan=null`。优先显示包含具体端口和字段的业务原因。读取不可用为 `FAILED`，不能当作用户配置问题或授权通过。[拒绝样本](rejections.json)另保留准备层和阶段规划器返回值。
- [完整规范存储字节](frozen.json)仅供离线复核，包含合成快照。内部格式为 `execution-plan-storage-sampling-v1`，55,667 字节，SHA-256 为 `d0c9e8379dcc843d0aff39f4da30270532353755b4f63283822507289de820c5`。公开响应不返回内部载荷。读取时重建端口和阶段、复核资源、字段及状态，再比较规范字节。

## 预期与实测

| 路径 | 独立预期 | 本地实测 |
| --- | --- | --- |
| F2 压差图 | 5 节点，点取 dp，HTTP 取 mid，均为 MPa | 两个同包目标分别冻结为 point.write 和 result.publish。修复前两份快照均丢失 |
| F2 布局及字段 | 移动卡片并倒排节点和边后冻结字节相同。交换同类型同单位的 dp、mid 后阶段不变，三个语义指纹均变化 | [差异](differences.json)中移动前后计划相同，交换后两项映射同时改变。直接把入口线接到出口则在 join.inlet 报 INPUT_FIELD_MISSING |
| F2 分组 | 按机组换键，保留全部分支。输入、分组、统计共用一次授权读取 | 8 节点、8 阶段、8 条边、3 个独立输出、6 份包身份。group.member 从 asset 换至 group，修复前为 PARTITION_KEY_UNAVAILABLE。join 和 group 每键各限 16 KiB，条数分别为 2 和 1 |
| F3 输出与授权 | 任一目标失权即拒绝整图。不能借用兄弟节点的目标证明 | 撤回 http 后定位到 http / result / target。替换上下文报 SAMPLING_CONTEXT_MISMATCH。跨空间不读取资产，模拟断连报 NODE_RESOLUTION_UNAVAILABLE |
| F3 冻结复核 | 状态超限、分组依据与来源不符均拒绝。单链消费者不得覆盖重复输出 | 分别为 SAMPLING_STATE_LIMIT、SAMPLING_MEMBERSHIP_MISMATCH 和 PLAN_MISMATCH。控制接口测试使用模拟授权及资产库，验证 v2 编码读回及跨空间拒绝 |

## 复测

在 `platform` 下运行。以下离线缓存路径取自本机。完整验证包含工程检查，专项选项仅允许无选中测试的依赖模块空选。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$tmp = New-Item -ItemType Directory -Force -Path target/compile-tmp
$env:TEMP = $tmp.FullName
$env:TMP = $tmp.FullName
$options = @('-o','-B','-ntp','-gs','build-support/maven-central.settings.xml','-s','build-support/maven-central.settings.xml','-Dmaven.repo.local=D:/repo')
mvn @options verify
mvn @options -pl workbench-service,control-service -am test '-Dtest=SamplingCompilationTest,PointAdmissionTest,AssetSnapshotReadTest' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-FileHash workbench-service/target/sampling-frozen.json
```

全量 Maven verify 在 23 个模块构建成功。Maven 汇总与 178 份 Surefire、Failsafe XML 一致，共 866 项，失败、错误和跳过均为 0。全量中包含下列 12 项专项，其中通用编译 8 项，测点范围 3 项，控制接口 1 项。用 `workbench-service/target/sampling-*.json` 对照本目录同名去前缀文件。冻结载荷按字节比对，其余文件仅增加缩进，按 JSON 内容比对。

## 边界和交接

- 旧均温模板、试算及运行观察仅实现单链，遇到多实例显式拒绝。编译、冻结或导出准备材料都不签发启动授权。采样回调的周期触发需要定时交接能力，当前拒绝该能力。输出目标的周期发布另由输出策略和执行宿主处理。
- 每个采样源使用一份获准 v2 快照。当前工作台按该快照的完整组投影关系，未取得独立贡献证明时不授予 SUM。C46 继续核对多组范围、跨组展开和目录贡献证明。C47、C48、C67、C71 需复核正式运行的资源持有、分区、调度、故障恢复与能力准入。C69 接续多分支试算。
- FE07、FE09、FE11 可分别消费阶段、字段映射与拒绝诊断。未安装真实 ZIP，未运行本图的真实 MySQL、Kafka、外部 HTTP、浏览器、代理或双模式联验。F2/F3 的线上数据、界面和实际执行仍需联合验收。
