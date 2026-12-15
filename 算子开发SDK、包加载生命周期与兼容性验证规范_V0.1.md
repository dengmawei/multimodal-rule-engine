# 格物工业数据处理中台：算子开发 SDK、包加载生命周期与兼容性验证规范

版本：SDK 契约候选稿 V0.1  
日期：2026 年 11 月 25 日  
关联文档：[总体架构](工业数据处理中台架构分层设计方案_V0.1.md)、[算子契约](统一元模型与算子包契约设计_V0.1.md)、[阶段与分区](执行阶段与分区模型设计_V0.1.md)、[运行时内核](统一计算运行时内核与执行协议设计_V0.1.md)、[控制面](控制面与任务生命周期编排协议设计_V0.1.md)、[数据接入与交换](数据接入、阶段交换与输出连接器协议设计_V0.1.md)、[Planner](规则编排、语义校验与执行计划生成协议_Planner_V0.1.md)、[工业算子规范](工业算子体系、业务语义与场景组合规范_V0.1.md)。

本文收敛可供开发者使用和平台验证的公共契约，尚未冻结 SDK、生产协议或工程制品。Java/JSON 片段是接口和消息样例，不是可运行 SDK。前稿建议仍保持待评审属性；本文不生成产品实现、脚手架，不选择 JDK 基线、前端框架、中间件或性能阈值，不建设完整规则版本与 Artifact 发布体系。

工作台侧的编辑、校验、隔离调试与运行操作衔接见 [可视化编排工作台与调试验证协议 V0.1](可视化编排工作台与调试验证协议_V0.1.md)。该专题为候选交互设计，其中新增能力仍需评审与实现验证。

运行指标口径、证据诊断、有限追踪及运维保障细化见 [可观测性、诊断追踪与运行保障协议 V0.1](可观测性、诊断追踪与运行保障协议_V0.1.md)。新增契约保持候选属性，不改变本稿的权威状态与执行协议。

**目录**

- [1. 基线、候选决策与冲突处理](#chapter-1)
- [2. SDK 模块、依赖与公共边界](#chapter-2)
- [3. 公共类型与运行事件](#chapter-3)
- [4. 变化、时间、覆盖与有界终结契约](#chapter-4)
- [5. 设计期接口及解析流程](#chapter-5)
- [6. 运行实例、上下文与回调协议](#chapter-6)
- [7. 托管状态、编码和恢复兼容性](#chapter-7)
- [8. 定时器、异步与输出接口边界](#chapter-8)
- [9. 算子包目录、manifest 与安装](#chapter-9)
- [10. 加载、引用、释放和卸载生命周期](#chapter-10)
- [11. 自定义页面与宿主桥接](#chapter-11)
- [12. 能力协商、兼容性矩阵与准入](#chapter-12)
- [13. 错误分类与责任范围](#chapter-13)
- [14. 开发者验证流程与代表契约](#chapter-14)
- [15. 不变量、验收场景与冻结清单](#chapter-15)

<a id="chapter-1"></a>

## 1. 基线、候选决策与冲突处理

### 1.1 已确认方向与继承设计

已确认方向包括 Java 自研内核、有状态算子图、可视化组合、独立算子包、随包完全自定义配置页与后端动态加载、规则停止修改后启动、按设备/机组局部迁移。本文承接上述方向，不把“已提出协议”写成“已实现能力”。

OperatorInstance 继续表示逻辑节点配置；运行对象由 Factory 创建。runScope、Unit、StageReplica、StageSpec、UnitAssignment、提交帧、C/F/R 和 ownerEpoch 保持既有含义。普通算子不直接持有输入确认、事务提交、授权或迁移接口。Source/Sink 沿用数据接入专题的专门能力，不要求伪造 onEvent 来驱动读取或交付。

### 1.2 本稿候选决策

| 议题 | 可选方向 | 候选选择及原因 |
|---|---|---|
| API 扩展 | 修改基础接口；新增可选接口 | 尽量新增可选接口及能力码，避免旧包被迫实现无关方法 |
| 实例并发 | 所有键共享并发对象；每键对象；通道对象 | 节点×StageReplica×执行通道对象，同对象不并发；业务状态按 Unit 托管 |
| 类型边界 | 任意 Java 对象；公共受约束值树 | 后者用于事件、状态、异步续体和跨进程 DTO，避免私有类型泄漏 |
| 兼容结论 | 一个 compatible 标志；分层报告 | 分层给出安装、解析、部署、恢复、业务验证结果 |
| 页面保存 | 页面直写；宿主校验后条件提交 | 后者保留编辑身份、规范化配置及服务端并发检查 |
| 恢复升级 | 编码能读即续跑；精确运行绑定 | 首期按相同 RunSpec 恢复，跨包/配置继承后延 |

候选字段、能力名、消息及限制需要后续评审；不因使用“必须”描述候选协议的不变量，就代表用户已经批准某个接口名称或实现方案。

### 1.3 既有冲突、歧义及收敛

| 出处 | 歧义/风险 | 本稿收敛 |
|---|---|---|
| 算子契约第 6.1 节“每个节点的运行实例” | 可能误解为全 Worker 一个节点对象或每设备一个对象 | 按内核第 2.3 节节点与执行通道解释，详见第 6 章 |
| 算子契约第 7.1 节 OperatorContext 有当前键 | 容易将当前键捕获到 open、异步线程或对象字段 | 生命周期上下文无键；仅业务轮次拥有受检查的键与工作集权限 |
| Planner 第 4.2 节两步端口发现 | 旧 OperatorPlanner 只有 validateConfig/resolve | 用可选 ConfigNormalizer/PortDescriber 补充，旧固定端口包受限适配 |
| 算子契约第 8.3 节状态兼容即可更新的概括 | 可能把读得懂字节当作可跨包 RESUME | 采用控制面第 3.2 节更严格首期限制：相同 RunSpec；新包/语义配置使用新范围 |
| 包释放时“取消定时器和异步” | 可能误删可恢复业务责任 | 只撤销本地执行投影/资源；托管注册、请求和 Outbox 按原责任保留 |
| 控制面准备状态与内核 UNIT_INIT | 可能在执行授权授予前写入活动业务状态 | 被动恢复/准备可先做；真正 UNIT_INIT 帧在合法授权下且首条业务回调前提交 |
| 前端 CONFIG_CHANGED“更新草稿” | 混淆页面暂存、宿主编辑副本和服务端持久配置 | 第 11 章区分三层，GET_CONFIG 取快照、校验、CAS 提交后才确认保存 |
| 工业算子第 5/15 章 coverage 与终结前收尾 | 尚未成为所有 Worker 的内置支持 | 作为可选能力候选，明确声明、验证和准入，缺少时拒绝对应配置 |
| 内核异步请求和包契约的 Planner/Factory 入口 | 只写 operation/codec 身份不足以在新 Worker 找到随包实现 | 第 9.4 节补充受控扩展入口与恢复绑定，避免依赖原 Operator 或临时全局注册 |
| 元模型中的 state scope 示例含“分片” | 容易把物理位置写进稳定状态身份 | 采用分区专题 runScope/nodeId/keyDomain/businessKey/stateName；分片只作存储索引 |

<a id="chapter-2"></a>

## 2. SDK 模块、依赖与公共边界

### 2.1 逻辑模块

| 模块 | 公共内容 | 使用者 |
|---|---|---|
| Contract Core | 类型、事件、端口、配置、诊断、能力及资源引用 | Planner、运行时、前端桥接 DTO、测试工具 |
| Planner API | 校验、规范化、端口发现、ResolveContext、ResolvedNode | 包内 Planner 与平台规划宿主 |
| Runtime API | Factory、Operator、上下文、状态/时间/异步/输出句柄 | Java 算子与 Worker Runner |
| Connector API | Source/Sink 已有读取、接管、交付专用接口 | 连接器包与专门 Runner |
| Frontend Bridge | 消息信封、握手、配置交换、受控宿主能力 | 随包页面与编排宿主 |
| Package Contract | manifest、文件清单、入口、能力和引用检查 | 打包工具候选、安装器、加载器 |
| Conformance Kit | 契约检查、可控进度驱动、回放样本与结果报告格式 | 开发者、验证 Worker、平台准入 |

这是逻辑依赖，不要求拆成七个仓库、微服务或最终 JAR。首期可以保留既有 gewu-operator-api 对外入口，再按不循环的依赖组织内部模块。

![SDK 模块与依赖](assets/operator-sdk-v0.1/01-modules.png)

<details>
<summary>展开 Mermaid 图源</summary>

```mermaid
flowchart TB
  packageSpec["Package Contract
包描述与能力声明"]
  plugin["独立算子包
Planner · Factory · 配置页面"]
  plannerApi["Planner API"]
  runtimeApi["Runtime / Connector API"]
  bridge["Frontend Bridge"]
  core["Contract Core
类型 · 契约 · 诊断 · 能力"]
  host["平台宿主适配
规划服务 · Worker · 编辑器"]
  verify["Conformance Kit
包、协议与业务样例验证"]
  internal["平台内部机制
UnitInbox · 提交 · 授权 · 迁移"]
  packageSpec --> plugin
  plugin --> plannerApi
  plugin --> runtimeApi
  plugin --> bridge
  plannerApi --> core
  runtimeApi --> core
  bridge --> core
  host --> plannerApi
  host --> runtimeApi
  host --> bridge
  host --> internal
  verify --> packageSpec
  verify --> core
```

</details>

箭头表示使用/依赖。包只使用公共接口；通过宿主适配器访问服务，不反向依赖平台内部类型。

### 2.2 稳定面、可选面与禁止面

“稳定公共面”在本稿中指计划冻结的长期契约，不是今天已发布稳定版本：EventRecord、受约束 Value、基本 Planner/Factory/Operator、诊断与输出声明应进入该层。

可选能力接口包括 keyed 状态、Unit 初始化、定时器、WatermarkAware、异步完成、配置驱动端口、coverage 和有界终结。声明能力、实现接口和 Worker 提供实现三者必须匹配。类实现了接口但未声明，不自动获得权限。

禁止向插件暴露 UnitInbox、UnitTransaction.commit、帧复制、owner 授权、源 offset 确认、内部 Outbox 修改、恢复点选择和 Worker 位置控制。公共诊断可以提供脱敏运行关联标识，但不能据此取得平台内部写权限。

<a id="chapter-3"></a>

## 3. 公共类型与运行事件

### 3.1 类型候选表

| 类型 | Java 公共表达轮廓 | JSON/桥接候选表示及规则 |
|---|---|---|
| boolean、string | SDK 布尔/文本值 | JSON boolean/string；文本编码及长度受契约约束 |
| int32 | 受范围检查的整数值 | JSON number，禁止小数与溢出 |
| int64 | SDK 长整数值 | 十进制字符串，禁止通过前端浮点往返；契约决定类型，不按内容猜测 |
| decimal(p,s) | 显式精度/小数位的十进制值 | 规范化十进制字符串；精度、舍入模式由契约声明 |
| float64 | 有限双精度数值 | JSON number；首期普通数值契约拒绝 NaN/±Infinity，精度丢失不得静默 |
| timestamp | SDK TimestampValue | epochSeconds 十进制字符串＋nanoAdjustment 整数；精度另由时间契约约束 |
| duration | 受范围约束的持续量 | 持续量和单位明确，不把“月”当固定秒数 |
| bytes | SDK 不可变字节值 | base64 字符串；大内容使用受控资源引用 |
| object/list/map | 受约束不可变值树 | 字段有 Schema；首期 map 键为字符串，列表次序保留 |
| tagged union | 公共判别联合 | recordKind 或明确 discriminator 决定变体，禁止反射加载任意类 |
| opaque | 带内容类型的受限载荷 | 只能传递给明确接受 opaque 的端口，不能用于键、时间或数值算法 |

此表是候选线格式，不决定传输中间件或实际编码库。timestamp 的 nanoAdjustment 范围为 0 至 999,999,999，负时刻采用 epochSeconds 与非负小数部分的规范表示；声明的 quantum 必须可精确表示，转换不得暗中截断。Java 目标版本另定，不因采用概念记录类型就要求某个 JDK。

缺失与 null 分开：对象无字段为 MISSING，有字段且值为 null 为 NULL。required 与 nullable 分别约束；默认值只填符合策略的 MISSING，不覆盖显式 null 或非法值。规范化禁止重复键、非确定数字表示等歧义，不能对具有业务顺序的数组排序。

定义期字段类型决定如何解码桥接 JSON，例如 int64 字符串不能被当作普通业务文本。前端显示与编辑使用同一公共编码规则；页面不得自行把大整数或高精度 decimal 转成 number 后保存。

### 3.2 契约与记录的对应

| 定义期内容 | 运行期对应 | 检查责任 |
|---|---|---|
| EventContract.recordKind/fields | EventRecord.recordKind/payload | 入口、Planner 和运行输出校验 |
| 字段单位/语义 | 类型化字段与受控单位代码 | 转换显式，不能靠更改标签改变物理量 |
| keySemantics | entityKey 及业务身份字段 | 与执行分区键分开；平台按既有规则路由 |
| timeSemantics/businessTime | eventTime 与 payload 中的生效/网格/区间字段 | 按声明赋时及推进规则检查 |
| qualitySemantics | quality 标记、方法和有限来源引用 | 不把合成/未知改成 GOOD |
| changeMode/result identity | change 元数据、resultKey、revision/changeId | 类型及顺序契约检查，跨恢复稳定 |
| PortContract | InputEvent.inputPortId/输出 portId | 端口存在、类型/基数及来源映射 |

EventRecord 不承载内部 WATERMARK、授权、提交或输入确认。运行信封仍属于内核。事件 payload、错误详情、状态值及异步 continuation 不得跨边界传递插件私有类、连接、线程、ClassLoader 或 Java 调用栈。

公共值按不可变快照处理。输入和输出不能保留可写共享集合；Collector.emit 后再改原对象不得改变已登记输出。公共资源引用有范围、摘要及权限，不能将任意文件路径或未授权 URL 当作可访问资源。

### 3.3 质量、身份与错误

沿工业算子建议保留原始有效、无效、缺失、过期、合成、估计、不完整、未知等可组合质量。未知必需质量代码不能当 GOOD。具体业务是否接受合成证据由端口声明，不由 SDK 自动放宽。

eventId、resultKey、业务 episodeId、输出交付身份用途不同。平台依据既有输出协议生成/维护传输与输出身份；插件可声明稳定业务结果键或 episodeId，不能把 Worker、尝试次数或当前墙钟写入需要恢复稳定的业务身份。包不得伪造输入 eventId 来逃避去重。

统一错误 DTO 包含 errorCode、category、nodeId、portId/edgeId（适用时）、configPath、expected、actual、inputRef、retryDisposition 和安全诊断引用。日志栈留在受控诊断中；凭据、完整敏感样本和插件异常对象不直接序列化到页面或错误流。

<a id="chapter-4"></a>

## 4. 变化、时间、覆盖与有界终结契约

### 4.1 append、upsert 与 retract

| 模式 | 候选元数据及约束 | 首期范围 |
|---|---|---|
| append | 追加不可变事实，eventId 标识该事件；业务结果身份另列 | 基础支持，不能把快照重复相加 |
| upsert | resultKey＋严格递增 revision＋UPSERT；同一修订内容必须一致 | 可选更新能力；同 scope/node/output-domain 内修订托管并跨恢复保留 |
| upsert 删除 | resultKey＋新 revision＋DELETE 墓碑 | 独立可选能力，消费者必须声明支持；不以 null 自动表示删除 |
| retract | ADD(changeId,resultKey,value) 或 RETRACT(changeId,targetChangeId,resultKey)；撤回明确指向先前贡献 | 后期能力候选；首期未验证端到端支持时拒绝 |

retract 的 changeId 是本次变化身份，targetChangeId 是被撤回的 ADD 身份，不能用一条“负数记录”隐式代替。重复撤回不得重复减值，目标不存在、身份相同内容不同和跨结果域撤回为契约错误。若以后支持更正，则明确撤回旧贡献再添加新贡献的顺序/原子范围；本稿不承诺跨 Unit 原子更正。

upsert revision 在 resultKey 的声明范围内比较，不跨无关节点比较；重试同一次输出复用原修订，不因网络重发递增。完整变化序列要求消费者收到每个有效变化，Exchange 不得按键压缩成最后一个值。当前快照存储允许覆盖，不代表持续告警输入也可覆盖。

### 4.2 时间与变化序列

EventContract 声明 eventTime 字段和精度，businessTime 分别声明 effectiveTime、gridTime、intervalStart/End、periodStart/End 和 sourceEventTime。半开区间 [start,end) 必须有 start≤end；业务是否允许零长度单独校验。

TimelineRequirements 包含完整变化要求、排序依据、同时间冲突策略、迟到比较、确认前沿和有效期。SDK 不保证跨输入全局事件时间有序；算子负责未确认历史缓存。是否采用 `< W` 或 `≤ 已结算前沿` 由具体契约声明，不在 SDK 内统一改掉旧语义。

WatermarkAware、TimerAware 只提供回调能力，不能证明实现了 EVENT_TIME_TIMELINE。Planner 检查语义声明，契约测试再核对 TRUE@0、FALSE@150、W=200 等业务反例。

### 4.3 coverage 联合事件

候选能力 BUSINESS_COVERAGE_V1 在普通 EventRecord 中表达 `quantityInterval | coverageBoundary`，联合的 discriminator、每个分支 Schema 和允许的顺序必须明确。区间有 known/estimated/unknown，boundary 有 domain、analysisStart、closedThrough、publishTime；closedThrough 表示此前责任已解释，不表示全是已知量。

同一域/键先输出区间，再输出 coverage；边界单调且不得覆盖尚未解释的缺口。SDK 可检查类型、范围、单调性和输出顺序，不能只凭字段合法就证明工业数量正确。普通 Map/Filter 若不理解 coverage，不能接入需要完整覆盖的链路并丢弃边界。

正常推进时按工业算子第 5.5 节将区间/coverage 的 eventTime 设为本轮尚未发布的有限 W，真实区间起止单列；下游最终周期结果继承其结算 publishTime。首期这一 profile 只承诺单个上游 coverage 域；跨多来源的业务完成合并需要完整声明与验证，不由 Merge 隐式补足。

### 4.4 有界终结能力候选

BOUNDED_FINALIZE_BEFORE_TERMINAL 必须由包、ResolvedNode、Worker 和相关下游共同声明。沿用 WatermarkAware，不在普通输入端口投递伪 INPUT_END；终结上下文增加 analysisEnd=H、固定 finitePublishTime=P、isTerminal 和已完成责任范围。

按工业算子规范，`P=max(H, successor(B), L)`：B 为已发布的最后有限 W，L 为已接收的最大有限输入事件/进度时间，successor 依据契约精度。P 与收尾标记随既有提交记录恢复；溢出或不存在有限值则拒绝/失败，不取墙钟。最后尾部区间、coverage 及延后结果先于终结进度发出。

onWatermark 终结轮次有界同步执行；仅排空有限分析范围内的有效定时器，范围外责任按声明终结，不用无穷枚举周期。当前包只支持普通 WatermarkAware 时，不自动认为支持该 profile。它是待评审扩展，不是所有 Worker 的既有保证。

<a id="chapter-5"></a>

## 5. 设计期接口及解析流程

### 5.1 固定调用顺序

1. 固定 packageDigest、定义、配置结构、资源快照、契约及平台能力修订。
2. 结构检查原始配置，区分缺失、null 和非法类型；按明示默认策略生成基础配置。
3. 若声明 ConfigNormalizer，调用纯规范化扩展，再检查 Schema。规范化幂等，不能读取当前墙钟、随机状态或运行业务状态。
4. 对规范化配置调用既有 validateConfig；结果包含诊断，不临时改变配置。
5. 由 PortDescriber 或固定定义得到 PortShape，冻结 portId、方向、角色及连线基数。
6. 平台校验图结构，收集上游契约，调用既有 resolve。
7. 复核返回配置等于前述规范化配置、端口集合不变、所有 DTO 可编码、能力可兑现；然后做全图语义与阶段规划。

输入契约可以改变输出字段类型、单位与需求，不能反过来默默增删端口或改配置。需要用户选择的输入字段由页面明确写入配置后重新解析；首期不增加隐式的多轮端口收敛算法。

### 5.2 接口轮廓与旧包适配

```java
// 沿用基础接口；以下只定义职责，不是完整可编译 SDK。
interface OperatorPlanner {
    ValidationResult validateConfig(ConfigView normalizedConfig);
    ResolvedNode resolve(ResolveContext context,
                         ConfigView normalizedConfig,
                         InputContracts inputs);
}
interface ConfigNormalizer {
    NormalizedConfig normalize(ConfigView config, NormalizationContext context);
}
interface PortDescriber {
    PortShape describePorts(ConfigView normalizedConfig);
}
```

新增方法不直接添加为旧基础接口的抽象方法。平台通过明确能力发现和适配器调用。旧包若只有固定定义端口，平台可代做 describePorts；若其 resolve 才动态创建端口，则不伪装成固定包，返回 PORT_DISCOVERY_REQUIRED，要求开发者补齐接口或受限配置。

没有 ConfigNormalizer 的包使用平台 Schema 默认规范化，且 resolve 不得再输出不同配置。旧行为确需改配置的包需要显式适配或拒绝，不能靠多次循环调用掩盖不确定性。兼容适配器本身有固定身份并进入规划输入；不修改原包摘要。

### 5.3 ResolveContext 与最小 ResolvedNode

ResolveContext 仅提供这次冻结的契约、单位/字段字典、固定关系/日历/资源描述、能力视图和受控诊断服务。凭据只给逻辑引用及权限描述；不建立真实业务连接，不读设备当前状态，不实例化 Factory。

ResolvedNode 至少包括 nodeId/operatorType/packageDigest、canonicalConfig 与 configFingerprint、有效 PortShape、各端口契约、stateDescriptors、时间/顺序/异步/输出需求、分区键与键编码、资源预算类别、固定依赖引用、必需能力与诊断。声明不可包含线程、Class、连接或闭包。

使用可选扩展时，另包含已解析的 CodecRef/OperationRef 及允许调用的绑定集合；它们进入计划指纹和 RunSpec。运行时不能接受未在本节点绑定集合中的任意 operationId；所选扩展分别加入 CUSTOM_CODEC_V1、PACKAGE_ASYNC_EXECUTOR_V1 等宿主能力要求。

插件提出资源和分区要求，平台决定 StageSpec、ExchangeSpec；节点 Planner 不能指定 Worker、UnitAssignment 或执行代次。返回值被平台复核，插件声明不能自证执行能力。

### 5.4 失败与缓存

缓存键覆盖摘要、规范化配置、实际输入契约、被访问资源快照、适配器及规则修订。无法准确跟踪依赖时纳入完整冻结上下文。超时/异常结果不缓存成有效节点，旧 draftRevision 结果不能覆盖新编辑。

受控执行环境记录 invocationId 和终态；超时使该调用结果失效，迟到返回直接丢弃。线程中断不是强制终止任意 Java 代码的保障；不可信或不可取消 Planner 按信任策略使用进程隔离，不把上传 API 变成代码执行进程。

![设计期解析与运行实例创建](assets/operator-sdk-v0.1/04-planning-runtime.png)

<details>
<summary>展开 Mermaid 图源</summary>

```mermaid
sequenceDiagram
  participant E as 编排宿主
  participant G as 图 Planner
  participant N as 包内 Planner
  participant C as 控制面
  participant W as Worker
  participant O as Operator 对象
  E->>G: 图修订、节点配置、固定包摘要
  G->>N: normalize / validate / describePorts
  N-->>G: 规范化配置与 PortShape
  G->>N: resolve 冻结输入契约
  N-->>G: ResolvedNode
  G->>G: 全图复核与阶段生成
  G-->>C: 计划与精确绑定
  C->>W: 准备同摘要包及 StageReplica
  W->>O: Factory.create / open（无当前键）
  W->>W: 恢复状态和进度，目标保持被动
  W-->>C: READY 及能力证据
  C->>W: 授予有效执行权并放行
  W->>O: 新 Unit 才执行初始化回调
  W->>O: 绑定 Unit 后调用业务回调
```

</details>

图中初始化回调只适用于新 Unit；恢复 Unit 不重置状态。图不新增授权协议，准备失败时沿控制面撤销本次部署意图并释放本地资源。

<a id="chapter-6"></a>

## 6. 运行实例、上下文与回调协议

### 6.1 实例与执行单元

| 对象 | 创建/共享范围 | 可保存内容 |
|---|---|---|
| 类加载器 | 每加载进程、每 packageDigest 一个受管理加载上下文 | 类定义、受管理依赖；不跨不兼容 SDK profile 共享 |
| Factory | 可按包共享，线程安全、无业务状态 | 创建逻辑及不可变元数据 |
| Operator Java 对象 | nodeId×StageReplica×执行通道 | 不可变配置、资源和无当前键绑定的状态句柄 |
| Unit | 某 stage/keyDomain/businessKey 的串行执行归属 | 托管业务状态、定时器、请求及进度 |
| 业务轮次上下文 | 单次回调的当前 Unit/节点/工作集 | 当轮受控访问，回调后失效 |

StageReplica 可有多个执行通道和 Operator 对象，承载多个 Unit；不要求每设备一个对象或线程。同一对象不同时处理两个回调；同一 Unit 不同时存在两轮业务执行。不同对象/Unit 可以并行，但 Factory、共享只读资源和自定义编码器需满足各自线程安全契约。

Unit 不能在异步待完成时依赖原 Java 对象继续存活。异步完成路由至逻辑 Unit 及当前合法对象，续体从公共 DTO 恢复。对象重建、通道重排不改变业务状态身份。

### 6.2 上下文与接口轮廓

```java
interface OperatorFactory {
    Operator create(ResolvedNode node, OperatorContext context);
}
interface Operator {
    void open();
    void onEvent(InputEvent input, OutputCollector output);
    void close();
}
interface UnitInitializer {
    void onUnitInit(UnitInitContext context);
}
interface TimerAware {
    void onTimer(TimerEvent timer, OutputCollector output);
}
interface WatermarkAware {
    void onWatermark(WatermarkEvent watermark, OutputCollector output);
}
interface AsyncResultAware {
    void onAsyncResult(AsyncResultEvent result, OutputCollector output);
}
```

OperatorContext 的生命周期部分只提供固定身份、配置、句柄获取、资源和诊断。动态 `current()` 返回经平台检查的当轮视图，包含当前键、确定时间观测和受限服务；Factory/open/close 调用 current() 失败。可保存状态句柄定义，不能保存绑定某轮的 StateView、迭代器、OutputCollector、当前键对象视图或工作集引用供下一轮使用。

SDK 适配器按轮次令牌/有效性检查访问，不只靠 ThreadLocal 隐含绑定。回调退出、权限失效或线程不属于当前轮次时，旧视图访问返回 CONTEXT_EXPIRED/NO_ACTIVE_CALLBACK；平台仍需内核提交检查，公共句柄检查不替代授权隔离。

### 6.3 回调权限矩阵

| 回调/阶段 | 当前键 | 托管状态 | 定时器注册/取消 | 业务输出 | 发起业务异步 |
|---|---|---|---|---|---|
| Factory/create、open | 无 | 只创建声明句柄，不读写某键 | 否 | 否 | 否 |
| 新 Unit 的 onUnitInit | 有 | 按声明初始化，仅一次已提交初始化 | 可，需明确时间语义 | 首期候选禁止 | 否 |
| onEvent 同步模式 | 有 | 读/写 | 可 | 可 | 若转异步则遵循下一行 |
| onEvent 登记异步意图 | 有 | 可记录处理中状态 | 可按声明管理 | 首期不产生对外业务结果 | 每 Unit 至多一项待完成业务请求 |
| onTimer | 有 | 读/写 | 可 | 可 | 否 |
| onWatermark/终结上下文 | 有 | 读/写 | 可，但不得越过发布边界 | 可 | 否 |
| onAsyncResult | 有 | 读/写 | 可 | 可 | 否，不能链式启动新请求 |
| 被动快照恢复 | 非业务轮次 | 平台装载，插件仅纯编码解码 | 不执行触发 | 否 | 否 |
| pause/freeze/resume/stop | 平台控制动作 | 不自动调用业务写状态钩子 | 保留注册或按原协议终结 | 不在控制钩子输出 | 否 |
| close | 无 | 不清空托管状态 | 不删除托管责任 | 否 | 否 |

异步模式若已 emit 又登记请求，或反之，Runner 将整轮视为协议错误，不部分提交。初始化若需产生首次业务输出，首期应由明确输入/水位线/定时器触发；UnitInitializer 是新增可选能力，不能假定老包已有此钩子。

### 6.4 生命周期与失败重试

加载及 create/open 建立资源；恢复装载状态、进度、请求和输出责任；READY 不执行业务。授权有效后，新 Unit 由初始化帧完成默认状态，已有 Unit 直接接续。暂停冻结只改变对应 Unit 的运行门，不关闭仍服务其他 Unit 的对象。

首期不新增可修改业务状态的 onPause/onResume/onRestore 回调。恢复只调用纯编码逻辑和必要 open，不能由插件重新播放“设备上线”业务。正常对象关闭在其服务范围排空及资源使用终结后；强制终止可能来不及 close，必须可靠的结果不能放在 close/finally。

未提交的业务回调可能整体重试，插件不直接执行不可幂等外部动作。提交结果未知先查询，不重跑；已提交帧恢复不重复调用原回调。普通异常若污染对象资源，重建该通道对象，业务状态从受管边界接续；共享静态业务状态导致跨键污染属于违规。

<a id="chapter-7"></a>

## 7. 托管状态、编码和恢复兼容性

### 7.1 声明与访问

StateDescriptor 沿用 nodeId、stateName、kind、keySemantics、valueSchema、codecId、stateFormatVersion、cleanupPolicy、resourceLimit。候选支持 ValueState、MapState、ListState；创建句柄必须匹配 ResolvedNode 声明，不按运行数据动态创建未声明的类型。

稳定身份为 `runScope/nodeId/keyDomain/businessKey/stateName`。stageId、replicaId、Worker、ownerEpoch 和物理分桶不是状态名组成部分。业务窗口等子命名空间通过声明字段建立，不允许用户代码直接指定其他节点或运行的 scope。

```java
// 轮廓：句柄可保留，实际值访问必须处于合法当前轮次。
interface ValueState<T extends PublicValue> {
    Presence<T> read();
    void update(T value);
    void clear();
}
interface StateAccess {
    <T extends PublicValue> ValueState<T> value(StateDescriptor descriptor);
}
```

Presence 区分不存在与存在的 null（若 schema 允许）。Value 不可变，修改后必须显式 update；不能通过改对象引用绕过状态变更记录。Map/List 遍历必须有界并受当前轮次约束；不可跨异步等待保存活跃迭代器。

### 7.2 初始化、TTL 和清理

Factory/open 只建句柄，不默认填零。新 Unit 初始化以既有 UNIT_INIT 帧写默认状态及必要注册；初始化标记与状态共同恢复。重试未提交初始化允许重做，已提交或恢复 Unit 不重复初始化。

业务 TTL 描述有效性及清理时间域，不替代周期结算。删除状态、相关定时器、索引和墓碑在受控轮次表达。运行时根据恢复/迁移/重放保护决定何时回收历史材料；TTL 到期不得直接删唯一恢复快照或未交付输出。

### 7.3 编码器契约

首期优先平台公共值编码。自定义 Codec 为受控可选能力，只把公共值与字节相互转换，不暴露私有 Java 对象；声明 schema、格式修订、确定性和最大尺寸。编码/解码可在非业务恢复线程执行，必须纯函数、可并发，不访问当前键、不做 I/O、不修改状态。

恢复材料保存 codecId、实现所属包摘要、格式修订及 schema 指纹。不能仅因两个包使用相同 codecId 就假定编码相同；解码成功也不等于业务语义兼容。禁止以 Java 默认对象序列化作为隐含公共事件/状态格式，避免包类名与未声明对象图成为恢复依赖。

候选 CodecRef 区分 PLATFORM 与 PACKAGE。平台公共编码绑定明确的公共编码 profile；随包编码绑定 packageDigest、codecId、formatVersion、接口 profile 和 schema 指纹，由第 9.4 节扩展入口表解析实现类。StateDescriptor 及恢复清单保留该引用；不能从 stateName 推测类名，也不允许编码器只在旧 Operator.open 中临时注册。

任何自定义编码执行仍受信任和资源限制；测试包括确定编码、往返等价、损坏输入、未知字段/格式、尺寸上限和重复调用。字节内容可读性、业务含义及运行绑定分别检查。

### 7.4 恢复矩阵

| 变化 | 首期处理 |
|---|---|
| 同 RunSpec 暂停继续 | 沿用状态、进度、定时器和身份；重新核验授权 |
| 同 RunSpec 正常迁移/Worker 接管 | 验证完整恢复材料，按原包/codec 恢复，位置变化不改身份 |
| 停止后 RESUME | 同 RunSpec、旧执行权已隔离、材料完整才允许 |
| 包摘要改变，即便 codec 格式相同 | 首期不跨包继承；重新规划，显式 FRESH 或拒绝旧状态恢复 |
| 配置、键、日历/关系、阶段边界改变 | 视为运行语义变化，不以“Schema 没变”通过 |
| 状态 schema/codec/格式改变 | 拒绝原范围恢复；通用转换工具后延 |
| Worker SDK 修订改变 | 只有通过原 RunSpec 所需 API/行为/编码兼容准入才可接管，不自动重编译计划 |
| 仅编辑器布局改变 | 不改变规范化业务配置和 RunSpec 时不影响状态；由平台核对而非包自报 |

FRESH 必须是明确启动选择，创建新 runScope，不原地清零。旧状态及引用继续按保留策略维护；本期不自动生成跨版本迁移函数或状态回滚发布系统。

<a id="chapter-8"></a>

## 8. 定时器、异步与输出接口边界

### 8.1 定时器

插件提供 timerName、时间域、dueTime 和公共 payload。运行时构造既有 TimerKey、generation、occurrence 并管理注册/取消及候选失效；插件不自增 ownerEpoch 或自行删除定时器索引。

重复注册、取消后重注册和迁移恢复遵循内核代次协议。处理时间通过平台当轮 Clock 观测，不能任意读取墙钟影响需要重放的业务；事件时间定时器仅由安全进度驱动。周期行为显式注册下一次并声明错过周期策略，资源上限后定。

### 8.2 异步请求与回调

```java
interface ManagedAsync {
    RequestHandle submit(AsyncOperationSpec operation,
                         PublicValue parameters,
                         PublicValue continuation);
}
interface OutputCollector {
    void emit(String outputPortId, OutputRecord value);
}
```

submit 登记意图而非立即启动裸线程；请求身份、deadline、重试策略、受控服务引用和 continuation 进入提交帧，恢复确认后派发。RequestHandle 只是当轮关联句柄，不提供任意线程改状态的能力。平台完成通道把成功/超时/失败终态回到当前合法 Unit，再调用 onAsyncResult。

外部工作不持有 OperatorContext、StateView 或 OutputCollector。请求旧回调、取消与迁移后的迟到响应由内核验证；取消不保证外部动作未发生。普通算子外部查询默认为只读能力，设备动作等副作用经明确输出与 Sink 责任处理。

超时及重试不让插件无限递归 submit；预算耗尽产生一个确定终态。onAsyncResult 若失败则按该终态回调重试/失败，不重新发一次已经完成的外部查询来掩盖本地错误。更多并发、链式异步等后延。

首期候选允许两种明确绑定：平台已登记的受控服务操作，以及随包声明的只读/纯计算执行器。两者由 OperationRef.providerKind 区分，不按 operationId 是否恰好存在进行自动 fallback。随包执行器受第 9.4 节入口契约约束；请求意图保存确定 OperationRef、参数/结果/续体 schema 指纹及资源绑定，不能只保存指向旧 Java 对象的 lambda。

### 8.3 输出与身份

emit 只暂存合法端口输出，不表示网络已发、Sink 已写或设备已执行。Runner 核对实际输出契约、大小、展开和运行权限；任一必要检查失败，整轮工作集不提交。插件可在业务设计中输出显式 error 记录，但抛出数据异常后的默认错误处理由平台在新轮次完成，不保留半次累计。

OutputRecord 提供业务 payload、质量、业务结果身份和声明的事件时间。平台补齐既有 EventRecord/Outbox 交付身份；SDK 不提供插件自填 frameId、ownerEpoch、source ACK 的入口。所有节点间传递使用公共值，插件不能旁路调用另一个包的 Java 对象来避开端口校验。

首期不以任意直接 HTTP/文件/设备 SDK 调用替代 Collector；必要业务副作用属于 Connector API。可追踪日志与指标不是业务可靠输出，不得拿“日志写成功”当作告警已经交付。

<a id="chapter-9"></a>

## 9. 算子包目录、manifest 与安装

### 9.1 包布局

```text
example-counter.opkg
├── manifest.json
├── definition.json
├── schemas/config.schema.json
├── contracts/interval-and-coverage.json
├── frontend/index.html
├── frontend/assets/...
├── backend/operator.jar
├── backend/lib/...
└── examples/
    ├── config.json
    ├── input-and-progress.json
    └── expected-output.json
```

沿用可直接加载的 JAR 与预构建静态页面；平台上传过程不运行 npm 构建或任意包安装脚本。SDK 依赖由平台提供，包不得内嵌 SDK 副本。示例及报告是验证材料，不是自动授权代码；平台不执行包提供的任意安装命令。

首期候选保持一包一 operatorType，可包含该类型的可选能力实现。未来一包多类型需明确扩展 manifest 格式，不能把 definition 数组塞进现有单类型字段。页面、Planner、Factory、私有依赖和可选 Codec 来自同摘要。

### 9.2 manifest 候选样例

```json
{
  "packageFormatVersion": "1",
  "packageId": "example-counter",
  "packageVersion": "0.1.0",
  "operatorType": "example.measure.counter-delta",
  "definition": "definition.json",
  "configSchema": "schemas/config.schema.json",
  "compatibility": {
    "backendSdkMajor": 1,
    "frontendBridgeMajor": 1,
    "javaRelease": 21,
    "contractProfile": "core-candidate-1"
  },
  "requiredCapabilities": ["KEYED_STATE_V1", "WATERMARK_AWARE_V1"],
  "providedCapabilities": [
    "PORT_DISCOVERY_V1",
    "BUSINESS_COVERAGE_V1",
    "BOUNDED_FINALIZE_BEFORE_TERMINAL"
  ],
  "frontend": {
    "mode": "iframe",
    "entry": "frontend/index.html",
    "requestedCapabilities": ["catalog.read", "config.validate", "sample.preview"]
  },
  "backend": {
    "mode": "java-plugin",
    "entryJar": "backend/operator.jar",
    "dependencyDirectory": "backend/lib",
    "plannerClass": "example.counter.CounterPlanner",
    "factoryClass": "example.counter.CounterFactory"
  },
  "verification": {
    "sampleConfig": "examples/config.json",
    "scenario": "examples/input-and-progress.json",
    "expected": "examples/expected-output.json"
  }
}
```

数字 21、主版本 1、profile 名及 capability 名均为格式示例/候选，不决定工程 JDK 选型，也不表示该组合今天可用。javaRelease 要与实际字节码及目标环境一起核验，不只信任 manifest。

requiredCapabilities 是该包整体可工作的最低宿主要求；providedCapabilities 是包实现并接受验证的能力，不代表每个配置都启用。resolve 根据所选配置生成本节点的准确必需集合。例如有界表计模式启用上述两项业务扩展时，Worker、下游及计划必须满足；不能因为安装时只要求基础能力就跳过部署检查。

包 format 扩展字段必须属于已识别字段或有名称空间的非语义 annotations；不能把影响执行的新字段当未知装饰忽略。首期新候选字段需要安装器显式支持，同 formatVersion 不意味着所有旧安装器都接受该样例；必要时提升格式修订或通过能力门拒绝。

### 9.3 摘要与校验次序

平台对收到的原始包字节计算 packageDigest，不在 manifest 内写自身摘要。重打包即使源码相同也可能产生新摘要，不能视作旧运行绑定。相同 packageId/packageVersion 不允许不同字节覆盖；完全相同字节重复上传可返回已有结果。

静态检查涵盖解压路径、符号链接/路径穿越、文件数与尺寸、入口存在、保留包名/SDK 类、重复类及依赖布局、Schema 和 manifest 自洽。不得在静态检查时加载会执行静态初始化的入口。验证 Worker 再做受控类加载、接口、能力、样例及资源释放检查。

安装器生成摘要到受保护文件的索引；前端和后端整体可取得才允许启用。AVAILABLE 只表示安装层通过，不表示任意配置、任意 Worker、任意旧状态均可用。

### 9.4 受控扩展入口与可恢复绑定

新增建议：manifest.backend 可声明 codecs 与 asyncOperations 两类扩展表。只允许公共接口定义的用途，不提供任意服务容器注册，也不允许 entryClass 从运行数据动态传入。无扩展的旧包无需提供此表；引用扩展的包要求安装器及 Worker 支持对应 profile，未知字段不能静默忽略。

下面是一个 Lookup 类型包可使用的局部 manifest 片段，其他必需字段省略，不是完整安装包：

```json
{
  "backend": {
    "codecs": [
      {
        "id": "example.lookup.cache-value",
        "interfaceProfile": "PUBLIC_VALUE_CODEC_V1",
        "implementationClass": "example.lookup.CacheValueCodec",
        "formatVersion": "1",
        "valueSchema": "contracts/cache-value.json"
      }
    ],
    "asyncOperations": [
      {
        "id": "example.lookup.dimension",
        "interfaceProfile": "PACKAGE_ASYNC_EXECUTOR_V1",
        "implementationClass": "example.lookup.DimensionExecutor",
        "operationRevision": "1",
        "parameterSchema": "contracts/query.json",
        "resultSchema": "contracts/query-result.json",
        "continuationSchema": "contracts/query-continuation.json",
        "effectMode": "READ_ONLY",
        "requestedCapabilities": ["resource.dimension.read"]
      }
    ]
  }
}
```

入口类从同摘要 entryJar/lib 中加载，id 在该类扩展表内唯一；不同包同 id 由摘要隔离。安装索引固定 id→接口 profile→入口→schema 的映射，节点解析确认引用存在并匹配模式。扩展表不接受未经声明的任意字节码、URL 或其他包实现。

首期候选入口构造规则统一为宿主调用公共无参构造，再按对应接口注入上下文；Planner、Factory、Codec 和执行器均不得依赖某个未声明的应用容器。构造本身不执行业务 I/O，所需资源在受控准备入口获取。

```java
// 可选扩展的候选接口轮廓。
interface PublicValueCodec {
    Bytes encode(PublicValue value);
    PublicValue decode(Bytes encoded);
}
interface PackageAsyncExecutor {
    void open(AsyncResourceContext resources);
    PublicValue execute(PublicValue parameters, AsyncWorkContext work);
    void close();
}
```

Codec 由宿主按声明入口独立构造，必须纯函数、可并发且不需要 Operator 对象。执行器也由宿主独立构造，可持有受管连接/只读资源；每个执行器对象候选为串行 execute，并发任务使用多个独立对象。受管执行服务提供工作线程，插件不得自行创建长期线程。open/close 不产生业务效果，失败清理与不可取消任务隔离沿用加载协议。

AsyncWorkContext 只提供不可变 requestId/attemptId、受控截止/取消观测及本次授权资源，**不提供** OperatorContext、当前键状态句柄、TimerService 或 OutputCollector。execute 返回公共结果，由服务校验和登记，再进入原 Unit 的 onAsyncResult。continuation 是 Runner 恢复业务续接的值，不允许执行器改写它。纯计算/只读限制不构成对任意代码的安全证明，仍按信任等级隔离。

PACKAGE OperationRef 固定 packageDigest、operationId、operationRevision、interfaceProfile 及 schema 指纹；PLATFORM OperationRef 固定平台注册的服务契约身份和修订。请求参数中的资源引用还要绑定声明权限/语义快照。两类绑定都进入既有请求意图，重试不能切到最新实现或另一 provider；同 requestId 的多 attempt 重试规则仍由内核负责。

Worker 准备时先校验并登记扩展入口，再解码恢复状态或续接异步责任。Codec 在被动恢复中可以做纯解码；执行器可准备只读资源，但不得在授权和原请求可派发条件成立前 execute。若请求已有已保存终态，只恢复并派发该终态，不重新执行；只有原协议判定仍需执行的请求才调用绑定执行器。

缺少入口、接口/格式不匹配、schema 不符或原摘要不可取得时，拒绝恢复，不能改用默认 Codec、猜类名或调用新版本。持久状态/请求对扩展实现的依赖形成包保护引用；本地 Codec 调用、执行器资源和在途任务持有短期使用引用，释放前不能关闭加载上下文。

<a id="chapter-10"></a>

## 10. 加载、引用、释放和卸载生命周期

### 10.1 安装目录状态

![包安装与移除状态](assets/operator-sdk-v0.1/02-package-state.png)

<details>
<summary>展开 Mermaid 图源</summary>

```mermaid
stateDiagram-v2
  direction TB
  [*] --> Uploaded
  state "已上传 UPLOADED" as Uploaded
  state "校验中 VALIDATING" as Validating
  state "拒绝 REJECTED" as Rejected
  state "可用 AVAILABLE" as Available
  state "禁用 DISABLED" as Disabled
  state "受控移除 REMOVING" as Removing
  state "已移除 REMOVED" as Removed
  Uploaded --> Validating: 固定摘要与操作身份
  Validating --> Rejected: 静态或隔离验证失败
  Validating --> Available: 前后端完整且验证通过
  Available --> Disabled: 禁止新增业务引用
  Disabled --> Available: 重新校验并启用
  Disabled --> Removing: 引用归零并锁定
  Removing --> Removed: 释放并删除完成
  Removing --> Disabled: 失败保留禁用与诊断
  Removed --> [*]
```

</details>

安装状态由包目录维护，与每个进程的缓存/加载状态分开。REJECTED 包修复后产生新内容需按身份规则重新上传，不原地修改已绑定摘要。

### 10.2 本地加载与释放

![进程内加载和卸载状态](assets/operator-sdk-v0.1/03-loader-state.png)

<details>
<summary>展开 Mermaid 图源</summary>

```mermaid
stateDiagram-v2
  direction TB
  [*] --> Absent
  state "未缓存" as Absent
  state "获取与校验" as Fetching
  state "缓存就绪" as Cached
  state "加载准备" as Loading
  state "已加载" as Loaded
  state "释放中" as Releasing
  state "资源已关闭" as Closed
  state "异常隔离" as Quarantined
  Absent --> Fetching: 有效包引用
  Fetching --> Cached: 摘要与索引匹配
  Fetching --> Quarantined: 损坏或能力不符
  Cached --> Loading: 取得加载引用
  Loading --> Loaded: 入口与依赖验证通过
  Loading --> Quarantined: 创建失败并清理
  Loaded --> Releasing: 本进程无活动使用者
  Releasing --> Closed: 排空并释放资源
  Releasing --> Quarantined: 仍有不可回收使用者
  Closed --> Cached: 保留可重建缓存
  Cached --> Absent: 缓存清理
```

</details>

Closed 表示加载资源关闭，不宣称 JVM 已立即卸载类。已加载类仍可能可访问；释放成功应以线程、连接、引用和资源证据判断，不能只以一次 close 返回判断。该区别与 [URLClassLoader 官方说明](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/net/URLClassLoader.html#close())一致；这里引用 API 事实不构成选定某个加载器实现。

### 10.3 同摘要准备与依赖边界

规划宿主和 Worker 分别获取同摘要、同定义/依赖索引；验证字节码及 SDK 后创建加载上下文，按显式入口加载。Java 平台及 SDK 强制使用宿主公共类型，包实现和私有依赖按明确的隔离策略加载；共享库仅通过平台显式清单及兼容范围提供。

包内若出现 SDK 同名类、重复的实现类或依赖冲突，拒绝或在打包阶段显式消除。不同包之间不互相加载实现类，跨包事件只用公共 DTO。自定义加载顺序与资源查找同样要验证，不能认为建立独立加载器就自动解决所有冲突。

共享 Factory/Codec 和不可变资源有引用计数与线程安全要求。禁止 static 可变业务状态、ThreadLocal 残留当前键、注册不可回收全局回调。contextClassLoader 及宿主注册表的临时引用必须在调用结束或释放路径恢复，不让某包长期绑在公共线程上。

### 10.4 权威引用与移除竞争

权威包引用覆盖节点配置、保存的当前计划/RunSpec、受保护恢复材料和未完成外部责任。短期引用还覆盖规划调用、页面会话、本地加载/实例、Codec 解码及在途托管执行任务。持久引用不能只用活跃 Worker 心跳推断。

DISABLED 禁止新增业务绑定；已有合法引用可按指定用途获取同包，例如恢复旧 RunSpec、扩容原阶段或打开原节点编辑。需要核验原引用身份，不能通过复制其 ID 为新任务绕过禁用。

打开原节点查看或暂存草稿不授权部署新的语义配置；新 RunSpec 的绑定仍需通过目录策略，首期要求包重新 AVAILABLE。原 RunSpec 的恢复/扩容不属于该新增语义绑定。

进入 REMOVING 前，以目录状态代次和权威引用进行条件操作，阻止并发新获取；不能先查零再无锁删除。页面/Planner 等短期引用在会话过期后可失效，但旧响应和加载结果同时作废。持久引用只能按其责任终结释放，不因超时自动删除。

缓存可重建与原包可删除不同：本地磁盘缓存清理不应影响受保护的共享材料；即便当前没有 Operator 对象，仍可能需要旧包解码恢复状态。已进入移除流程的摘要不能通过本地残留缓存绕过目录授权重新激活。

### 10.5 资源清理及异常

释放次序为停止新增对象/调用→排空或受控终结活动使用→关闭 Operator 资源→释放共享服务与 Factory 引用→解除日志/指标/回调/类加载器引用→关闭加载资源。加载中途失败也执行已取得资源的补偿清理，不能只依赖完整构造后的 close。

托管 Timer/Async/Outbox 的持久责任不因对象 close 被删除；本地堆索引、连接及调度句柄可释放，由新 owner 重建。资源不可中断或存在泄漏时，隔离对应加载上下文/执行进程并报告，不冒称已卸载；受影响任务按既有故障协议接管。

部分 Worker 准备失败时，控制面保留运行计划和摘要，重试或另选兼容资源；未准备完的阶段不能因另一 Worker READY 就整体放行。不得自动换包、降级事件语义或在准备时试发设备控制动作。

类加载器隔离用于类型/依赖边界，不等同 CPU、内存、文件、网络安全沙箱。首期可区分平台内建/审核信任包与需要独立隔离的包；不可信代码若所需隔离能力不可用则拒绝启用。新包安装和旧实例替换是不同操作：新包可用后，旧运行仍绑定原摘要，升级按停更启动规则处理。

<a id="chapter-11"></a>

## 11. 自定义页面与宿主桥接

### 11.1 会话、页面与权限

沿用 iframe 独立页面与跨来源宿主桥接。前端资源自带运行所需依赖，按 packageDigest URL 加载；主应用与页面来源隔离，不向页面暴露管理 Cookie/凭据。不同包间的强不可信隔离需要额外能力，首期不因路径不同就声称隔离完成。

宿主创建 sessionId、绑定 nodeId/packageDigest 和新 pageInstanceId；iframe 每次重载都创建新页面实例会话，旧请求全部失效。首个 READY 例外地尚未获知正式会话时，仅允许能力声明，通过已创建 iframe 的来源和窗口对象匹配，不能携带业务读写请求。

INIT 确定协商 bridge 修订、会话、基线配置、contextRevision、persistedGraphRevision、授权能力和只读状态。INIT_ACK 才进入 ACTIVE。双方发送使用确切 targetOrigin，宿主检查 origin、source、消息结构及当前绑定，不能仅相信 payload 中的 sessionId；这些校验遵循 [postMessage 文档](https://developer.mozilla.org/en-US/docs/Web/API/Window/postMessage)说明的边界。

权限取包申请、用户权限、节点上下文和平台策略的交集，服务端再次检查。目录查询、字段选择、样本预览使用受限桥接能力；预览在独立状态/输出范围运行，不访问生产状态或触发真实设备动作。

### 11.2 修订与配置所有权

| 身份/修订 | 维护者 | 用途 |
|---|---|---|
| sessionId / pageInstanceId | 宿主 | 防止重载/旧页继续请求 |
| nodeId / packageDigest | 宿主从图绑定取得 | 固定节点和随包实现，不信任页面自选 |
| editRevision | 当前页面会话递增 | 页内每次语义配置修改的顺序；重载不跨会话比较 |
| contextRevision | 宿主 | 输入契约、权限、资源描述等上下文变化 |
| persistedGraphRevision | 服务端 | 图的并发保存条件，沿用既有 draftRevision 角色 |
| requestId / saveId | 发起方/宿主 | 请求匹配、保存幂等与结果查询 |

配置分为页面编辑值、宿主暂存副本、服务端持久图三层。CONFIG_CHANGED 传递完整快照和 editRevision，只更新前两层，不直接标“已保存”。页面若连续变更，宿主只接受同会话更高修订；相同修订内容不同为协议错误。

### 11.3 消息表与信封

| 消息 | 方向 | 核心含义 |
|---|---|---|
| READY / INIT / INIT_ACK | 页面↔宿主 | 协议能力协商，绑定会话与配置基线 |
| CONFIG_CHANGED / CONFIG_ACCEPTED | 页面↔宿主 | 编辑暂存及宿主已接收修订，非服务端保存确认 |
| CONTEXT_CHANGED | 宿主→页面 | 新 contextRevision，作废依赖旧上下文的校验结果 |
| GET_CONFIG / CONFIG_RESULT | 宿主↔页面 | 取得可核验的一致编辑快照 |
| VALIDATE / VALIDATION_RESULT | 宿主↔页面 | 页面交互提示，不覆盖服务端 ERROR |
| REQUEST / RESPONSE / CANCEL | 双向 | 受控能力调用，取消不保证远端没有发生动作 |
| APPLY_NORMALIZED / NORMALIZED_ACK | 宿主↔页面 | 条件应用规范化后的配置基线 |
| SAVE_RESULT | 宿主→页面 | 明确哪次快照已持久化、是否仍有新编辑 |
| DISPOSE / DISPOSED | 宿主↔页面 | 尽力释放；不依赖页面必定响应才能关闭会话 |

```json
{
  "bridgeVersion": "1",
  "sessionId": "edit-session-42",
  "pageInstanceId": "page-instance-7",
  "requestId": "config-query-8",
  "nodeId": "counter-node",
  "packageDigest": "sha256:<bound-package-digest>",
  "type": "CONFIG_RESULT",
  "editRevision": "12",
  "contextRevision": "5",
  "payload": {
    "config": {"valueField": "payload.total", "resetPolicy": "UNKNOWN_INTERVAL"}
  }
}
```

身份与摘要为占位值；协议修订例子不代表已发布。修订在 JSON 中采用字符串以保持整数精度，服务端按受约束整数比较。消息不得包含函数、DOM 节点、窗口引用、运行时状态或私有序列化对象。

### 11.4 保存协议与迟到结果

1. 宿主请求 GET_CONFIG，记录请求身份。页面按自身事件队列返回某一 editRevision 的完整配置；若快照比宿主已见修订旧则重取，不能回退暂存值。
2. 宿主固定 config、editRevision、contextRevision、packageDigest 和 expected persistedGraphRevision；调用后端规范化、校验与图分析。
3. 校验返回后再次核对会话/上下文/修订。已知发生新编辑则废弃本次提交意图；不将旧结果覆盖新页。需要调整动态端口时，报告删除端口及失效边，不自动重连；草稿保存可按已有模型保留无效边并标 PARTIAL。
4. 使用 saveId 向服务端提交已校验快照。服务端在同一条件写入中核验图修订、节点包绑定和分析前提，原子保存规范化 config 及相应节点解析状态；冲突返回 STALE/CONFLICT，不由页面最后写入覆盖。
5. 请求飞行中仍可能出现新编辑。服务端成功只表示被命名的那一份快照保存成功；宿主更新已保存基线，保留更新的页面/暂存值，标有未保存修改，不能将整个节点标为“当前编辑已保存”。
6. 若页面仍停留在被提交修订，宿主发 APPLY_NORMALIZED，携带 expectedEditRevision/contextRevision。页面匹配才应用、递增修订并 ACK 规范化身份；宿主把该规范化视为同一保存基线而非用户新修改。不匹配则不覆盖，保持 dirty。

保存超时先按 saveId 查询，重试复用 saveId 与相同内容。相同 saveId 不同内容拒绝；查询结果不明时保持“保存状态待确认”，不误报失败或成功。页面本地校验成功只是提示；服务端仍拒绝非法配置及不兼容端口。

![配置页与宿主交互](assets/operator-sdk-v0.1/05-frontend.png)

<details>
<summary>展开 Mermaid 图源</summary>

```mermaid
sequenceDiagram
  participant P as 配置页面
  participant H as 编辑宿主
  participant V as 校验服务
  participant S as 图保存服务
  P->>H: READY 与桥接能力
  H->>P: INIT 会话、摘要、配置及修订
  P-->>H: INIT_ACK
  P->>H: CONFIG_CHANGED 修订 12
  H->>P: GET_CONFIG
  P-->>H: CONFIG_RESULT 修订 12
  H->>V: 固定配置、上下文和图修订
  V-->>H: 规范化配置及分析结果
  H->>H: 核对当前会话与编辑修订
  H->>S: saveId 与条件提交
  P->>H: CONFIG_CHANGED 修订 13
  S-->>H: 修订 12 对应快照已保存
  H->>P: SAVE_RESULT 保留修订 13 未保存
  H->>H: 不向页面覆盖旧规范化结果
```

</details>

### 11.5 故障、重载与资源访问

页面崩溃保留服务端配置和最后收到的宿主暂存值；尚未发送的页内输入无法保证恢复，界面明确提示。重载创建新会话，以宿主选定基线/暂存快照初始化，旧页的响应、能力请求和 CONFIG_CHANGED 失效，不用空对象覆盖原配置。

桥接主版本或必需能力不兼容，停留可诊断错误/只读状态，不尝试降级成任意表单保存。资源缺失/超时不代表节点配置为空。DISPOSE 作废会话并取消宿主请求与监听；页面无回应也可移除 iframe，但保存操作结果仍由 saveId 跟踪。

宿主目录和预览返回值须与请求上下文匹配；contextRevision 变化使旧样本/字段建议失效。前端不得直接请求 Worker、读取其他节点运行状态或绕过平台授权加载业务凭据。

<a id="chapter-12"></a>

## 12. 能力协商、兼容性矩阵与准入

### 12.1 兼容性不是单一版本号

Java 二进制兼容、源代码兼容与业务行为一致不是同一结论；接口变更要做实际链接/调用验证，不能只看“主版本一样”。[Java 语言规范第 13 章](https://docs.oracle.com/javase/specs/jls/se25/html/jls-13.html)说明二进制兼容边界，本稿在其基础上另外要求事件、状态与业务语义验证。

最小兼容描述包含 format 修订、backend SDK API profile、公共值/状态编码 profile、桥接 profile 及具名能力。profile 对应平台维护的明确支持集合，不是自动兼容所有未来 minor 修订。未定义兼容关系时返回 UNKNOWN/拒绝必需能力，而非乐观放行。

### 12.2 能力协商流程

安装器确认包最低要求及可验证实现；节点解析选出配置所需能力；部署在目标 Worker 能力集合中验证；恢复再核验原 RunSpec 和编码。页面桥接另以双方实际支持集合协商，不直接继承后端 SDK 版本。

对可选能力，只有当配置未依赖该能力，或提供事先声明且经 Planner 确认为同一业务语义的替代实现时可缺省。改变时间、质量、状态或交付保证的“降级”必须回到用户可见配置与重新规划，不属于自动 fallback。

| 能力候选 | 包侧要求 | 平台要求 | 缺少时 |
|---|---|---|---|
| PORT_DISCOVERY_V1 | PortDescriber 或固定端口可验证适配 | 端口发现及复核 | 动态端口配置拒绝 |
| KEYED_STATE_V1 | 状态声明与合法句柄使用 | 托管状态及恢复 | 有状态节点拒绝 |
| UNIT_INITIALIZER_V1 | UnitInitializer 声明 | 初始化帧及幂等标记 | 需要自定义初始化的节点拒绝 |
| TIMER_AWARE_V1 / WATERMARK_AWARE_V1 | 实现回调并声明语义 | 定时器/进度服务 | 相关模式拒绝 |
| STRICT_ASYNC_V1 | AsyncResultAware、公共续体 | 托管执行及终态路由 | 耗时异步模式拒绝 |
| BUSINESS_COVERAGE_V1 | 联合契约及覆盖规则 | 公共类型/顺序校验，兼容下游 | 区间最终结算配置拒绝 |
| BOUNDED_FINALIZE_BEFORE_TERMINAL | 有界收尾声明及 WatermarkAware | 终结上下文、固定 P、顺序保证 | EOF 补尾模式拒绝 |
| CUSTOM_CODEC_V1 | 纯编码实现及格式描述 | 隔离验证、引用保护 | 改用已声明公共编码或拒绝 |
| PACKAGE_ASYNC_EXECUTOR_V1 | 扩展入口、输入输出 schema、只读/纯计算限制 | 受控执行、恢复绑定及资源保护 | 对应 operation 拒绝，不自动换 provider |
| RETRACTION_V1 | 明确撤回目标及状态语义 | 全链兼容与校验 | 首期默认不支持 |

### 12.3 五层准入矩阵

| 维度 | 安装通过 | 节点解析通过 | 部署通过 | 状态可恢复 | 业务验证通过 |
|---|---|---|---|---|---|
| 包格式/摘要 | 文件、结构、唯一绑定 | 节点绑定一致 | 目标读取同字节 | 原引用材料可得 | 不证明算法正确 |
| Java SDK/字节码 | 基线与入口可加载 | Planner API 可用 | 实际 Worker 可调用 | 原行为 profile 兼容 | 代表场景验证 |
| 公共事件/编码 | profile 可识别 | 字段/端口组合合法 | 输出校验可执行 | codec/schema/键可解释 | 数值/质量/时间期望 |
| Planner 能力 | 接口及样例 | 冻结输入解析确定 | 计划要求可兑现 | 不自动重编译原计划 | 跨配置合法性样本 |
| 前端桥接 | 资源完整及握手验证 | 配置结果可校验 | 运行不依赖页面存活 | 页面不承载业务状态 | 编辑/迟到响应场景 |
| Worker 能力 | 不承诺每 Worker 都有 | 形成 required 集合 | 目标满足准确集合 | 支持原计划和待完成责任 | 迁移/故障演练 |
| 配置/状态范围 | 不验证所有配置 | 规范化及契约合法 | RunSpec 固定 | 同 RunSpec 与恢复材料限制 | 工业样例及边界 |

安装报告可复用已验证摘要，但环境变化仍要部署复核。恢复不能因新 SDK 能加载旧类就替换包摘要或状态格式。完整历史发布、升级审批和自动回滚不属于这套最小能力登记。

<a id="chapter-13"></a>

## 13. 错误分类与责任范围

| 分类/示例代码 | 发现者 | 默认处理范围 |
|---|---|---|
| PACKAGE_INVALID / DIGEST_MISMATCH | 安装器/加载器 | 拒绝该摘要或隔离缓存；不加载损坏代码 |
| SDK_LINKAGE_INCOMPATIBLE | 验证 Worker/运行加载器 | 拒绝目标环境；保留原包，不改类路径碰运气 |
| CONFIG_INVALID / PORT_SHAPE_UNSTABLE | Planner 宿主 | 节点分析失败，草稿可保留，不能启动 |
| CAPABILITY_REQUIRED_UNKNOWN | 安装/规划/部署 | 对应层拒绝，不忽略必需声明 |
| CONTEXT_EXPIRED / ILLEGAL_CALLBACK_OPERATION | SDK 适配器 | 终止轮次；隔离违规对象/包能力，不能部分提交 |
| OUTPUT_CONTRACT_VIOLATION | Runner | 整轮失败，按节点契约错误处理 |
| DATA_INVALID / LATE_EVENT | 算子/平台错误处理 | 回滚未提交工作集，再显式错误/迟到终结 |
| ASYNC_TIMEOUT / EXTERNAL_UNKNOWN | 异步服务/连接器 | 保存确定终态或未知外部责任，有限重试/核对 |
| STATE_FORMAT_MISMATCH / MATERIAL_MISSING | 恢复协调者 | 拒绝或扩大恢复范围，不初始化零状态 |
| BRIDGE_SESSION_STALE / EDIT_CONFLICT | 宿主/服务端 | 作废迟到结果、保留新编辑，返回可重试冲突 |
| RESOURCE_LIMIT / RESOURCE_LEAK | Worker/加载管理 | 回压或失败、资源隔离，不能无限排队 |
| PACKAGE_PINNED | 包目录 | 拒绝物理删除，说明引用类别，不删除恢复责任 |

插件可以提供业务错误原因，但不能自行决定重启整个 Worker、扩大恢复域或绕过控制面。平台以结构化分类决定重试范围；Java 异常类名本身不作为跨包公共协议。

<a id="chapter-14"></a>

## 14. 开发者验证流程与代表契约

### 14.1 分层验证流程

| 阶段 | 自动可检查内容 | 仍需业务/人工判断 |
|---|---|---|
| 本地静态检查 | 包布局、Schema、保留类、声明引用、示例格式 | 是否满足目标工业目的 |
| 设计期契约检查 | normalize 幂等、端口固定、resolve 确定、错误位置 | 任意表达式业务正确性与完整性 |
| 受控 Runner 检查 | 输出类型、回调权限、状态编码、异步限制 | 业务阈值、缺失和估计策略是否合适 |
| 故障与重放检查 | 回调失败、提交未知、定时器/异步重投、迁移重建 | 外部设备实际执行语义和来源真实性 |
| 页面协议检查 | 会话、来源、修订、保存超时、重载及权限 | 专用配置页是否易用、解释是否充分 |
| 隔离安装验证 | 真实入口、加载/释放、声明能力与资源 | 信任分级与不可静态证明行为 |
| 场景验收 | 给定输入/进度下输出与期望比较 | 未覆盖配置、生产数据分布和后续性能规模 |

Conformance Kit 是未来工具契约：支持虚拟受控时间/水位线、固定资源、故障注入及脱敏报告，不需要现在生成可运行测试框架。禁止测试直接操作生产设备；对外部效果使用声明能力的模拟目标或授权测试环境。

报告保存包摘要、SDK/运行能力、配置/契约指纹、测试套件修订、场景输入摘要、通过/失败/未覆盖和资源释放证据。包自带报告仅为证据输入，不能替代平台验证；同一摘要配置不同仍可能解析失败。

### 14.2 四类代表性契约

| 代表算子 | 声明与回调 | 验证输入/期望 | 关键拒绝条件 |
|---|---|---|---|
| UnitConvert 无状态 | measurement append、K→Cel；onEvent，同键保持 | 300 K→26.85 ℃；输出保留原始来源和质量 | 字段非有限/单位错误；不能修改输入对象或私建状态 |
| LatestAssociation 有状态 | groupId、固定成员、托管序列、WatermarkAware、完整 upsert 变化 | D1/D2 同组，过期与更新同刻裁决；TRUE@0→UNKNOWN@150 在 W=200 前完整输出 | 未声明历史缓冲、端口/成员不完整；只保留最新对象字段 |
| CounterDelta 区间计算 | KEYED_STATE、BUSINESS_COVERAGE；有界模式再要求终结能力 | M=1000、998→5 且确认一次回绕输出 7；先区间后 coverage；复位证据不足为 unknown | 无回绕证据却猜值；W 越过班次不代表 coverage 到达 |
| Lookup 异步外部查询 | STRICT_ASYNC、独立阶段、公共 continuation、只读资源引用 | onEvent 登记意图，无业务输出；onAsyncResult 一次形成最终结果 | timer 发起业务异步、完成线程改状态、旧回调绕授权 |

这些类型可以各自随包提供任意布局的配置页；验证只依赖桥接和输出 config，不依赖具体前端框架。覆盖一个样例不等于允许省略 requiredCapabilities 或 stateDescriptors。

### 14.3 故障验证重点

同一对象轮流处理两个设备，确认状态不串键；对象关闭重建后结果连续。onEvent 在写状态后抛错，验证整轮回滚；提交 ACK 丢失查询后不重跑。异步结果在迁移后回到新对象但原 Unit，续体可恢复，旧回调无效。

Codec 在并发解码和损坏输入中不触碰业务上下文；关闭未交付责任时不删 Outbox。页面保存飞行期间新编辑不丢失；保存成功响应丢失可按 saveId 查询。资源泄漏不能靠“样例已输出正确值”判包通过。

<a id="chapter-15"></a>

## 15. 不变量、验收场景与冻结清单

### 15.1 必要不变量

| 编号 | 不变量 |
|---|---|
| S1 | 页面、定义、Planner、Factory 和依赖绑定同一精确摘要 |
| S2 | 逻辑节点、Java 对象、StageReplica、Unit 和线程不混同 |
| S3 | 当前键与状态工作集仅在合法轮次有效，不能跨异步保留 |
| S4 | 状态、定时器、异步意图和输出仍由既有提交协议管理 |
| S5 | emit 不等于交付，close 不承担可靠业务完成 |
| S6 | 公共事件、状态值和续体不携带插件私有运行对象 |
| S7 | 规范化幂等、端口身份固定、resolve 不偷偷改配置 |
| S8 | 必需能力缺失拒绝，可选能力不静默改变业务 |
| S9 | 编码可读不等于跨包/配置可恢复，同 RunSpec 边界不放宽 |
| S10 | 权威引用与移除互斥，禁用不等于删除受保护包 |
| S11 | 同一编辑快照保存成功不代表更新的页面编辑已保存 |
| S12 | 页面校验不替代后端校验，桥接会话字段不替代来源检查 |
| S13 | coverage/终结扩展需显式准入，不重定义运行时 W |
| S14 | 验证报告限定声明配置和场景，不证明任意代码正确 |

### 15.2 后续验收场景

以下为研发验收要求，尚未运行。本次只检查文档、图表和样例格式。

| 编号 | 场景 | 应观察到的结果 |
|---|---|---|
| V01 | int64/decimal 经页面往返 | 无浮点精度损失，错误类型拒绝 |
| V02 | 缺失、null、默认值、非法值 | 分别处理，不用默认值掩盖错误 |
| V03 | timestamp 精度转换/溢出 | 明确拒绝或显式转换，不暗中截断 |
| V04 | 私有 Java 对象跨事件/状态边界 | 类型或编码校验拒绝 |
| V05 | upsert 同修订不同内容、重试修订 | 冲突拒绝，重试不递增 |
| V06 | retract/删除能力缺失 | 不以负数/null 静默替代 |
| V07 | 多次规范化、resolve 并发 | 结果确定，配置及端口不漂移 |
| V08 | 旧固定端口包与旧动态端口包 | 前者适配，后者未提供发现能力则拒绝 |
| V09 | Planner 超时迟到与缓存依赖变化 | 迟到丢弃、缓存失效、不产有效假计划 |
| V10 | 同对象轮流处理两设备 | 状态按当前键隔离；对象不并发调用 |
| V11 | 对象重建/跨通道接续 | 托管状态连续，字段内业务状态违规被发现 |
| V12 | open/close/异步线程访问当前键 | NO_ACTIVE_CALLBACK/CONTEXT_EXPIRED |
| V13 | 新 Unit 初始化提交丢回应 | 查询原帧，不重复初始化；恢复 Unit 不清零 |
| V14 | 未授权目标被动恢复 | 不触发定时器、业务输出或请求 |
| V15 | onEvent 输出同时登记异步 | 整轮协议错误，不部分提交 |
| V16 | onTimer/onWatermark/onAsyncResult 发异步 | 首期拒绝，不递归新请求 |
| V17 | onAsyncResult 本地失败 | 重试终态回调，不重新发外部查询 |
| V18 | 提交未知/已提交后重投输入 | 查询与去重，不重复已提交业务 |
| V19 | 输入/输出可变对象别名 | 输出快照不受后续修改污染 |
| V20 | TTL 与周期关闭、恢复保留冲突 | 不删除未结算责任或唯一恢复材料 |
| V21 | Codec 同 ID 不同摘要/格式 | 不据 ID 判兼容，原恢复引用固定 |
| V22 | Codec 损坏输入、并发、尺寸超限 | 有界失败，不访问业务上下文 |
| V23 | 包/配置改变后 RESUME | 拒绝或明确 FRESH，不自动清零 |
| V24 | 包同版本异内容上传 | 拒绝覆盖，原摘要不变 |
| V25 | 解压越界、重复类、SDK 副本 | 静态拒绝，不执行入口 |
| V26 | 部分 Worker 准备失败 | 不整体放行，不自动换包 |
| V27 | 禁用包后的合法恢复/新绑定 | 按原引用允许恢复，新业务绑定拒绝 |
| V28 | 最后引用释放与并发加载 | 条件操作保护，无查零后删除竞态 |
| V29 | close 有泄漏或未完成责任 | 隔离/报告，持久 Timer/Async/Outbox 保留 |
| V30 | 类加载资源关闭后仍有类引用 | 不报告即时类卸载，不继续创建新业务对象 |
| V31 | 页面重载/旧窗口响应 | 旧会话失效，保留新配置 |
| V32 | 伪造 sessionId 但来源/窗口不符 | 拒绝消息和能力调用 |
| V33 | 配置校验返回前用户新编辑 | 旧结果不覆盖、不提交已知过期意图 |
| V34 | 保存请求飞行中出现新编辑 | 旧快照成功可记录，新编辑保持 dirty |
| V35 | 规范化结果条件应用 | 匹配才应用，不匹配保留新编辑 |
| V36 | saveId 超时重试/不同内容复用 | 查询或同内容幂等；不同内容拒绝 |
| V37 | 同图并发保存改变包/上下文 | 服务端 CAS 冲突，不最后写覆盖 |
| V38 | 动态端口删除与旧边 | 明确失效，草稿可 PARTIAL，不自动重连 |
| V39 | 桥接版本/能力不兼容或页面崩溃 | 保留持久配置，不用空对象保存 |
| V40 | 样本预览访问生产输出 | 隔离范围和权限阻止真实副作用 |
| V41 | 只有安装通过但状态不兼容 | 分层报告拒绝恢复，不显示全局兼容 |
| V42 | 未知必需能力/改变语义的 fallback | 拒绝或回到显式重新配置 |
| V43 | coverage 边界先于区间/域不符 | 顺序和契约失败，不提前关闭班次 |
| V44 | 有界收尾 W 已超过 H | 使用固定有限 P，尾部先于终结进度 |
| V45 | 收尾过程中迁移/恢复 | 复用 P 和已完成标记，不重复补尾 |
| V46 | UnitConvert/关联/表计/Lookup 四类样例 | 声明、回调权限与业务期望均匹配 |
| V47 | 通知或设备已执行但回执未知 | 外部责任按既有连接器能力核对，不在 close 重发 |
| V48 | 测试报告范围外的配置/环境 | 重新解析/准入，不把样例通过当全面保证 |
| V49 | 新 Worker 仅凭持久状态/请求和原包恢复扩展 | 由 CodecRef/OperationRef 定位实现，无需原 Operator；已有异步终态不重新执行 |
| V50 | 扩展入口缺失、同 id 换摘要、执行器仍在途 | 拒绝不兼容恢复；原绑定不漂移，活动引用阻止卸载 |

### 15.3 候选冻结清单与后延范围

建议依次评审：公共值与时间/数字线格式；基础 Planner/Factory/Operator 签名；上下文生命周期及状态句柄；能力注册与兼容报告；manifest 扩展；页面会话/修订/保存协议；coverage 与终结 profile；四类契约验证样本。每项记录接受、修改或后延，避免一次冻结所有行业字段。

本期不提供任意字节码安全证明、全语言脚本沙箱、跨版本自动状态迁移、运行中实例热替换、任意撤回链路、完整 Artifact 发布或规则历史回滚。后续工程实现计划应以通过评审的契约子集为边界，再分别落实 SDK、加载宿主、前端桥接和验证工具。
