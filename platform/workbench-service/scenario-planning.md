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

新表单只推导输入要求，未持有受信来源包时，窗口是两个算子，告警计数是四个算子。此类 PARTIAL 稿进入隔离计划接口会得到 409 GRAPH_PLAN_NOT_VALID。接线时需由来源方提供按实际输入绑定的获准来源包及描述符，按原图逐边保存精确包和 DISCARD_AUDITED 终端，核实目录安装回执、图用途持有者、换键资产快照和分区。以同一主体及保存修订另行预置试算材料，再重跑试算、报告查证及修订失效。计数、压差、实时均温、功率和班报须分别确认可执行宿主范围。不能把源头缺失改标成旧宿主路由差异，也不能用测试来源代替正式接入。
