# 按关系分组和集合统计

默认使用原版 2.0.0 全量组合。要求 Java 17、SDK 1 的 PORT_DISCOVERY_V1 和 SAMPLING_GROUP_V1。分组还需 KEYED_STATE_V1、BOUNDED_MAP_STATE_V1。两个入口独立装载，复用 [采样组端口](../../operator-sdk/src/main/java/io/gewu/platform/sdk/SamplingPort.java) 和上游 [稳定字段](../field-calculation/README.md)。[配置](package/examples.json)与[成员样本](package/member-cases.json)可用于画布及计划联调，实测另见[原包验证记录](verification.md)和[增量对照](verification/README.md)。

| 包及类型 | 唯一入端口 | 出端口与职责 |
| --- | --- | --- |
| [relation-group](package/relation-group.json) · relation.group | member，INPUT 单值或 ROW 字段行，asset 文本实体 | members，COLLECTION，分组节点持有成员状态 |
| [set-statistics](package/set-statistics.json) · collection.statistics | members，COLLECTION，group 文本实体 | row，ROW，每次最多一行组级指标，无成员状态 |

## 规划及换键

1. 宿主确认空间授权、快照签名与摘要后，按所选关系、方向和成员范围展开边。每个结果组独立使用一个 v2 快照和一对节点。调用 [FrozenRelation.project](src/main/java/io/gewu/examples/members/FrozenRelation.java) 传入资源 ID、ReadScope、MultiRoleSnapshot、成员到组的边、可加模板到各成员独立贡献 ID 的映射。不允许图配置提供授权。重复路径按组内稳定成员 ID 去重并记录命中数。边必须完整覆盖快照，外组、缺边或未授权均失败。多目标归属的选择和跨组路由由上层编译器负责。
2. 可加定义来自可信目录。未声明时传空映射。每个声明必须包含所有成员的独立贡献，重复或漏项拒绝。v2 内容另校验采集点、业务点与绑定唯一性。投影保存绑定摘要，关系摘要覆盖 v2 摘要及排序后的可加定义与贡献映射。两个节点以 relation 引用同一份 RELATION 资源并固定摘要，工厂重新检查。宿主负责换版核对状态、路由和授权，禁止直接沿用旧成员贡献。
3. 两节点配置的 node、port 均指真实上游。分组 fields 按字段 ID 和单位选择 FLOAT64 列，单值限一列，行最多 32 列。只接受 EVENT_TIME、APPEND。INPUT 的 pointId 必须是当前成员该角色的冻结业务点。ROW 从 fieldTimes 取各列原时间，空值表示该列失效。图不能嵌套集合，不能统计组 ID 或元数据。
4. 宿主按原位置去重，换键后 SamplingEvent 的 subjectId 为组 ID，保留源报文位置、sampleGroup、成员 entityKey 与事件时刻。每次回调交接一条完整记录。组内按判定时刻非递减交接，迟到的整组或全部较旧的字段不触发，分别诊断 LATE_GROUP、LATE_MEMBER。同刻新报替换原贡献。宿主整轮提交状态与输出，失败丢弃候选，结果未知按原身份查证。
5. MAP 按组键隔离，每个成员一条，最多 256 条且合计不超过 16 KiB。规划按标识长度、列数与值编码预留空间，放不下时拒绝 MEMBER_STATE_BUDGET。只保存最近值、原毫秒和判定毫秒。时效按事件回调判定，满足 `0 <= 目标时刻 - 原时间 < ageMs` 才有效，首次缺报 MISSING、到期 EXPIRED、上游空值 UNAVAILABLE。失效不删成员、不过滤应到清单。无新报期间主动撤销仍需宿主定时与失效交接。

## 集合和组级结果

- 集合的每个业务字段 ID 对应一列有单位的成员行数组。每行含 member、value、at、status，按稳定成员 ID 排序，未报也保留占位。公共字段为 expectedCount、ageMs、snapshot（关系摘要）、sampleGroup。实体和时间在 SDK 信封。统计节点核对组、摘要、人数、成员身份、状态和原时间，篡改分母、缺行、串组或重复行按交接错误处理。
- 统计节点用 field 与 unit 选择一个成员字段。metrics 指定独立稳定结果 ID 及方法，支持 MEAN、MIN、MAX、COUNT、SUM，同方法最多一次。仅直接 INPUT 已授权的可加字段允许 SUM，ROW 不继承可加性。按十进制求和，均值以 DECIMAL128 除后转有限 FLOAT64。COUNT 为 INT32，其他方法继承输入单位。
- 默认 policy 为 ALL。MIN_COUNT 需提供正整数 minimum，不能超过应到数。COVERAGE 需提供 (0,100] 内的 percent，按 `参与数 × 100 >= 应到数 × percent` 精确比较。禁止混传，空集不给结果。未达标返回零行，WAITING_MEMBERS 携带原始比值与成员原因。达标行只含指标、expectedCount、participantCount 和 sampleGroup，实体为组，时间为本次判定时刻。
- 发现错误返回 MEMBER_CONFIG，规划错误返回 MEMBER_BINDING。诊断细分 FIELD_ORIGIN、FIELD_CONTRACT/字段、COLLECTION_ORIGIN、SUM_FORBIDDEN/字段、IMPOSSIBLE_MINIMUM、RELATION_DENIED 等。宿主也可在进入算子前按公共契约拒绝连线。运行时 UNKNOWN_MEMBER、MEMBER_POINT、RELATION_CHANGED、EXPECTED_COUNT_CHANGED、INVALID_MEMBER 等阻断本轮。

## 编译期可选的单列增量组合

3.0.0 保留两个包 ID、算子类型和用户字段配置。内部 members 契约和状态发生不兼容变化，必须成对冻结，不能按最新版本自动替换。两个包都要求上述四项能力。只支持一个 INPUT 或 ROW 字段，以及 MEAN、COUNT 的非空子集。可用 [relation-group 与 mean-count](package/examples.json) 同时规划两个版本。需要成员明细、多列、极值或求和的图继续使用全量。

1. 编译端在授权和隔离规划后调用 [MemberImplementation.select](src/main/java/io/gewu/examples/members/MemberImplementation.java)，传入原集合端口全部出边目标、可选的配套规划结果和每组状态预算。没有候选或拓扑不符时保留全量。精确摘要、节点身份、配置指纹、冻结依赖及输出契约必须匹配，预算不足拒绝。选中后把整对解析结果和中间边交给计划准入并冻结。此模块提供选择函数，未修改服务端编译器或默认目录。
2. [关联](src/main/java/io/gewu/examples/members/IncrementalRelation.java)持有最近值和判定边界。齐员且最早截止未到，仅取当前成员的旧贡献。缺员或到界则按冻结名单复核当前值，撤销过期贡献一次。失效保留原时间。无新样本时没有主动定时回调。内部集合只传本轮变化、冻结摘要、应到与参与人数、缺员原因和前序采样身份。只有受信的配套节点可产生该边。
3. [统计](src/main/java/io/gewu/examples/members/IncrementalStatistics.java)只存精确十进制和、人数和上轮采样身份。先减旧再加新，保留原 DECIMAL128 输出精度。覆盖率按应到数乘百分比后向上取整，人数不足仍推进状态。交接断链、重复变化、篡改人数等使候选失败。宿主按原位置查重，两个节点与输入位置须原子提交和恢复。旧版状态、其他关系版本均不能直接续用，换版需在新运行中按原位置重建。
