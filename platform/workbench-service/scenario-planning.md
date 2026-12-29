# 场景表单、草稿和预检

## 编辑入口

路径以 `W=/api/workbench/spaces/{space}`、`G=W/graphs/{graph}` 为基准，沿用单个 Bearer 请求头、禁止查询串和不缓存响应。图保存、包规划、图工作台及资产读取需要按既有配置启用，图保存仍限定 t02-isolated-test。资产目录使用控制服务。所有 JSON 以 UTF-8 编码。

| 操作 | 调用 | 结果 |
| --- | --- | --- |
| 新建空白 | POST W/graphs，传 requestId 和 title | 既有空图。按 graphId、resultRevision 继续 |
| 查看可搭建节点 | GET W/scenario-forms | 图读。按场景返回逻辑角色及单位、节点、原始配置和输入连线约束。节点 ID 和端口 ID 是稳定业务标识 |
| 建图或换组 | POST G/scenario-forms | 图写。仅返回 edit 和 diagnostics，不持久化。edit 可直接交给预览、解释或保存。缺日历时表计表单不生成 edit |
| 修改业务配置和画布 | POST G/plan-preview 或 G/plan-explanation | 图写。共用同一份五字段输入，返回本次权限下的 scenario、包发现端口和上游输出字段。解释另有 firstBlocker、links |
| 保存或查证 | POST G/saves，GET W/graph-save-requests/{saveId} | 按原保存协议固定节点包引用、规范图、布局和诊断。202 或结果未知只查原号，异文拒绝。409 修订冲突后须重新读图 |
| 打开原件 | GET G 或 GET G/revisions/{revision} | 图读。按当前或指定修订回读 DraftView，重新预览才有本次资产和时间证明 |

[样本目录](src/test/scenarios/scenario-planning/) 中每个 JSON 的 request 是建图请求，edit 是生成的五字段入参。包摘要来自该次测试制品，目录代次、来源、参与成员及绑定为受控数据。实际使用须自行从已授权包目录选取精确包及代次。客户端不能提供规划回执、成员清单、时间能力和读写权。

- request 中 template 为 null 时使用内置参数。传入同空间的 `{"graphId":"...","revision":"..."}` 时，将该修订作为参数模板，按场景重建标准边，沿用原节点参数并重选精确包。不会复制布局、目标、组、默认日历或执行证据。保存该实例后可再次作为参数模板使用。原有模板目录的发布、停用和历史来源不变。
- selection.kind 支持 PRESSURE、REALTIME、WINDOW、ALARM、METER、POWER。电量的表计和功率为两条互斥主路径。groupId 是新机组，roles 将逻辑角色映射到该组业务点码。压差和实时均温的 snapshotDigest 必须选取授权目录中的多角色快照，预检逐一比对成员、点位、采集流和绑定修订。表计需要 scopeId 和 scopeVersion，按机组继承日历，校验覆盖对象、方向、单位和倍率责任。对不适用的引用传 null。
- 参数唯一来源是 graphJson.nodes[].configJson。业务表单修改此串，画布修改同一个 graphJson 的 edges。空白搭建可从 edit 逐个加入目录节点、按 inputs 连接，缺节点和断线会定位到相应节点和端口。完整图的端口、字段、单位和下游兼容性以包服务两阶段回复为准。不可把数值串经浮点往返。如切换窗口方法、边界或时钟，同步更新两个窗口节点。
- editorStateJson.scenarioPlan 保存 selection、groupRevision、bindingDigest、calendar、editSequence 和 targets。每次编辑递增本地序号，用 graphId、revision、inputFingerprint 及序号拒绝过时响应。targets 为选填意图列表，元素含 id 和 bindingRevision，按当前空间的已授权组目标复核。输出字段映射、发布方式、写权及防环仍须正式发布链复核。只切换视图无需新修订。
- `gewu.graph-workbench.scenario-time-grants` 为 Nacos 管理的 JSON 数组字符串，默认空。每项由宿主审批提供 spaceId、bindingDigest、progress、reliableCutoff 及 capabilities 字符串数组。progress 允许 NONE、VERIFIED_MARKER、BOUNDED_DISORDER，后两种均须有覆盖所有输入的真实证明。capabilities 至少覆盖所选受管节点的实际组合及依赖。不得根据预览要求自动授权。资产或绑定变化须重取摘要并重新核定。实时授权不写入草稿。

## 状态和接线边界

- scenario.status 为 PRECHECKED 时，表示当前操作人和绑定下的编辑链完成配置、字段与能力预检。scenario.fingerprint 绑定配置、连线、包、验证尝试、资产上下文和时间证明。analysis.status 为 PARTIAL，analysis.plan 为空。未提供可执行的来源、目标、分区及恢复额度证明时，禁止生成冻结执行计划。
- BLOCKED 时先看 diagnostics 的 code、nodeId、edgeId、portId 与 fieldPath。包服务不可用时 analysis.status 为 FAILED，不能保存。已有全部节点配置发现证明的断线稿保存为 INVALID。权限或配置发现不足时不能新增包引用。资产不可达和失权分别拒绝，没有本地数据兜底。
- 窗口入口要求每泵独立样本，保持法还要原有效截止。告警入口要求带成员完整性、版本和截止的完整机组快照，具名判断接持续告警，再显式映射后计数。统计对象是机组，不推算泵级次数。表计差值直接分两路接班次和自然日，功率积分不接班次。入口适配器必须提供的契约见 [ScenarioInputs](src/main/java/io/gewu/platform/workbench/graph/application/ScenarioInputs.java)。
- 旧图没有 scenarioPlan，继续原分析、执行计划保存和读取。历史图标题、原始图串、未知编辑字段和高精度值在 GET 时原样返回。历史单段算子名等不符合现行 GraphPackageBinding 的旧数据只验证回读，不承诺重新保存。无新增表或迁移。需要回退时保留原件，旧客户端应只读带 scenarioPlan 的修订。

## 隔离试算

[隔离计划接口](isolated-trials.md)独立校验原图。已保存且获准的三节点窗口或告警图，经 GET G/revisions/{revision} 可回读原图，按同一修订调用 GET G/revisions/{revision}/isolated-trial-plan 才能取得试算信封。场景预检摘要不能填入试算请求。

默认未装配来源服务。缺少受信来源的两节点窗口、四节点告警计数、三节点表计草稿进入隔离计划接口会得到 409 GRAPH_PLAN_NOT_VALID。压差、实时均温及功率须分别确认可执行宿主范围。

### 表底差值到班报和日报

表计原图保留 source → delta、delta → shift 和 delta → day，shift.out 和 day.out 均为审计终端。含受信来源且预检通过时仍保存为 PARTIAL，内部试算证明 meterTrialFingerprint 与发布证明分开。旧修订缺少试算证明时须重新预检保存。同修订申请时重新核对当前权限、范围、绑定、已发布日历、逐点可信进度和可靠截止许可，使用 MeterAdmission 独立编译[四节点隔离材料](isolated-trials.md#四节点表底差值)。

### 机组告警至计数

已获独立告警来源许可的场景保留 source → condition → sustained-alarm → mapping → count 全链。保存后仍为 PARTIAL，内部保存绑定图修订的 alarmTrialFingerprint。仅有历史发布证明的修订不能试算，需要重新预检并保存。工作台在每次签发计划、首次试算和差异审查时重新核对原修订及当前权限，独立编译[五节点隔离材料](isolated-trials.md#五节点机组告警)。审计终端固定为 count.out，预检和试算都不授予正式运行权限。

### 受信窗口来源接入

1. C103 在工作台服务内提供一个 [ScenarioWindowSource](src/main/java/io/gewu/platform/workbench/graph/application/ScenarioWindowSource.java) Bean。resolve 按当前 Bearer、空间、机组、机组修订及全量点位 bindingDigest 核准，返回已安装来源的精确 GraphPackageBinding、规范公开配置、受信 Connector 和单角色资产 SnapshotRef。无适配器返回 Optional.empty()，拒绝授权抛 403，服务故障抛 503。禁止从前端、配置示例、旧试算夹具或预检推断回执。来源的 out 必须真实输出当前窗口配置要求的 windowReading，来源无输入，不得携带凭据。
2. 按现有 POST G/scenario-forms 建图或从旧稿换组，不增加客户端字段。工作台以当前授权回读对应快照，逐个核对流修订、解析修订、成员、类型、单位和绑定。若存在获准来源，表单自动加入 source.out → window.in，并为 equal.out 设置 DISCARD_AUDITED。前端应保留全部节点和终端。预览和保存仍需重新选源、核权、按原边实际解析，不再向 window 注入假定输入。同名旧修订不会自动升级，须显式保存新修订。
3. 保存仍是 PARTIAL。仅对含受信来源且通过预检的窗口图，在服务端分析文档中附加 scenarioTrialFingerprint，读取投影隐藏它。该值绑定来源批准、连接器描述符、资产和时间证明，只能用于检查漂移。保存请求不能提交它。旧宿主回退时保留原件，按只读 PARTIAL 处理。
4. C103 按[隔离目录协议](isolated-trials.md)为实际主体、图和已提交修订预置 Bundle。用三节点规范配置和原边生成包服务双阶段原文，context.revision 为机组修订，source、window 的 resources 为空，equal 使用 unit-members RELATION。正文包含 group 和各成员值为 Int32(1) 的 members，动作 readMembers，摘要为所授权 SnapshotRef 的 contentDigest。bindingJson 是该版本完整正文。使用来源批准的 Connector，按 source、window、equal 顺序提供分区预算、原边、换键和脚本。目录只放批准的精确 ZIP，使用实际安装操作和验证尝试。
5. GET 隔离计划、首次 POST 试算及差异审查均通过当前调试身份和图读身份复核同一修订。工作台重新检查输入及原预检指纹，逐节点比对当前解析、资源上下文、验证尝试和连接器，随后沿用 GraphRunPreparation.verifyTrial、持有者查证和 OperatorPlanAdmission.compile。任一步失败均不能签发试算信封。原号重放仍按原协议查证，正式运行入口继续拒绝 PARTIAL。

| 诊断 | 定位和处理 |
| --- | --- |
| SCENARIO_TRIAL_SOURCE_REQUIRED | window.in，/nodes/source。编辑预检可完成，另需来源宿主 |
| SCENARIO_TRIAL_SOURCE_MISMATCH | source，/nodes/source。来源已撤下或包、代次、配置不符 |
| SCENARIO_TRIAL_BINDING_CHANGED | 来源快照和当前组绑定或隔离目录正文不符，409，重新核准绑定 |
| SCENARIO_TERMINAL_INVALID | outputs，/terminals。恢复唯一的 equal.out 审计终端 |
| SCENARIO_TRIAL_PARTITIONS_REQUIRED | equal.in，/trial/partitions。预检提示后续独立分区准入，不代表已读取隔离目录 |
| SCENARIO_TRIAL_CHAIN_UNSUPPORTED | mapping，/nodes/mapping。保留四节点告警计数链 |
| SCENARIO_TRIAL_PLAN_CHANGED | 409，本次复核与保存指纹或目录原件不一致 |
| TRIAL_MATERIAL_MISSING、TRIAL_LAYOUT_MISMATCH | 409，检查主体和修订对应的目录文件、原图与逻辑分区 |

新表单的同修订联验工具及尚缺的环境见[复跑记录](src/test/scenarios/scenario-planning/README.md)。
