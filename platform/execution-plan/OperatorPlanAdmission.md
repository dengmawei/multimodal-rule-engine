# 算子能力与目标计划

[目标计划编译入口](src/main/java/io/gewu/platform/plan/OperatorPlanAdmission.java)接在图语义分析、阶段切分之后，返回带有原图、冻结逻辑分区、指纹和节点解释的候选。预览、隔离试算和正式运行分别用自己的授权、恢复能力和配额编译。预览结果不授予写权。

## 服务端接线

1. 通过既有包服务规划接口执行 DISCOVER、RESOLVE。两阶段成功时，将服务端实际发送和收到的 UTF-8 正文按顺序交给 `Proof.capture(discoverRequest, discoverReply, resolveRequest, resolveReply)`。它核对两次请求摘要、同一节点固定版本、安装依据和发现摘要。不能重排集合后再计算请求摘要。发现失败时直接返回诊断，不发起解析。包服务使用安装目录代次、租约、受信摘要和当前 SDK 读取原件，在隔离进程核对实际工厂。规划器仅识别[完整组合](../operator-sdk/managed-callbacks.md)，包的 providedCapabilities 决定可选子集。旧包的能力视图不增加新组合。
2. 图编译方提供同次服务端生成的 ExecutionPlan。每个 NodeSpec 保存实际使用的固定依赖，resourceContextFingerprint 仍为 `PlanningFingerprint.of("node-resource-context-v1", context)`。编译器核对原包、目录代次、验证尝试、标准配置、资源、端口、连线及其上游身份。Proof 来自已鉴权的服务响应，摘要是内容绑定，不能替代来源认证。
3. 从已核验的资产版本和本次读取权限构造 Assets。documents 按 AssetResourceRef 传入精确版本的 UTF-8 JSON 原文。汇总用 RELATION 和 readMetering，日历用 CALENDAR 和 readCalendar，两者的 contentDigest 使用原文 SHA-256。逐表差值包的快照约定见下文。换键时 relations 按内容摘要提供完整 BindingSnapshot，目标节点需持有对应 readMembers 关系。禁止用本轮观察到的键替代完整成员。
4. Target 按目标宿主提供已验证的组合、可恢复状态格式、资源等级、各节点所有输入的联合可信进度来源、可靠截止能力及整批原子恢复证明。DUAL 必须同时具备两种时间证明。资源等级和格式均采用精确匹配。旧 EVENT_TIME_TIMER_V1 沿用事件时间。原周期关联每键一个活动槽，其他旧包需要由宿主按实际槽上界提高预算。
5. 用[逻辑分区规划](PartitionPlanningVerification.md)提供同一图的 Request 和显式策略。每个有键阶段按节点累加状态字节和待处理动作。受管窗口每个描述符按 16 份预留，每节点每键 64 个动作。成员声明低于下界、分区超额或组合不足均拒绝。动作载荷、元数据、恢复临时空间仍由宿主计入实际成员开销及可分配配额。
6. 调用 `OperatorPlanAdmission.compile(plan, proofs, target, assets, request, strategy)`。失败读取 Rejected.getMessage() 和 pointer()，按节点、阶段或交换身份定位。成功返回的 Compiled.preview 按所选节点投影 WorkbenchMessages.Plan，精确包为该节点的包，计划指纹绑定全图、包服务发现依据、时间证明和实际分区。原 ExecutionPlan 与分区请求使用原图指纹，组合指纹供报告和发布对照。不可把新增候选写成旧 Worker 已支持的运行格式。

## 受管包公共配置

字段由原包 Schema 校验、补默认值并计入配置指纹。时间毫秒、资产版本使用十进制字符串。旧包不解析这些新增字段。

- policy 为 STRICT 或 TIMELY。前者等待可信进度，后者按运行时钟可靠截止，两者均须与包选择的时钟相符。仅当包选择的组合只有 EVENT_TIME 且配置无 policy 时，按 STRICT 校验可信进度。不会改写包的规范配置或推测双时钟包的策略。
- window 使用实际左闭右开边界、时间依据 SAMPLE 或 FIRST_RECEIPT、对齐规则、指标与单位。班次、生产日和自然日可通过 calendar 指向精确版本和视图。关联继承窗口，显式重复声明必须一致。未分窗读数与已分窗结果不能混接。这里只核对当前计划的窗口边界，运行期滚动、迟到与定稿交给时间宿主。
- metering 的 selected 是表清单，target 是独立选定的最小覆盖对象。SUM 复用 MeteringScope.requireAdditive，COLUMNS 仅分列。范围可加不代表读数完整。
- `gewu.industrial.meter-delta` 按 spaceId、scopeId、scopeVersion 取精确授权范围。按发行包约定以 `MeteringResourceJsonCodec.writeScope` 输出的 UTF-8 正文计算摘要，将同一正文经 `ConfigurationJsonCodec.canonicalize` 后的值写入 EXTERNAL_RESOURCE 的 description，动作是 read。编译时重新读取并核对两者。逐表差值只允许方向、单位和倍率责任均匹配的成员，后续跨表汇总仍需单独校验覆盖与互斥。

[真实目录、版本化对象和资产 HTTP 联验](../package-service/src/test/scenarios/plan-admission/README.md)包含两阶段回执示例、消费方边界和复跑命令。

[白班互斥汇总](src/test/resources/operator-admission/v1/shift.json) · [总分表重复](src/test/resources/operator-admission/v1/overlap.json) · [等长错位窗口](src/test/resources/operator-admission/v1/shifted.json) · [上游资产样本](../contract-json/src/test/resources/metering-calendar/v1/) · [包服务到计划联验](../package-service/src/test/java/io/gewu/platform/packages/validation/ManagedPackageServiceTest.java)
