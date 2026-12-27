# 工作台读写与诊断 2.0.0

[索引](index.json) · [测试](../../java/io/gewu/platform/json/WorkbenchJsonCodecTest.java) · [验证记录](VERIFICATION.md)

这是脱敏离线契约。按索引相对位置读取 UTF-8 文件。它们只进入测试或独立评审入口，正式请求失败时不能退回这些样本。发布、鉴权、持久化和外部效果均由后续服务实现。没有增加路由、修改 Vue 或调整公共编解码注册。

## FE17 接入

从平台目录用 Node 读取三页和时间线，浏览器测试可按同一索引导入。

~~~js
import {readFileSync} from 'node:fs'
const root = 'contract-json/src/test/resources/workbench/'
const read = path => JSON.parse(readFileSync(root + path, 'utf8'))
const index = read('index.json')
const message = key => read(index.messages[key])
const {home, window: draft, diagnostic} = index.pages
console.log(message(home).data.context, message(draft).data.output, message(diagnostic).data.targets)
for (const frame of index.timeline) {
  const {result} = message(frame.complete).data
  console.log(frame.atMillis, message(frame.timely).data.result.value, result.value ?? result.reason)
}
~~~

- `pages` 对应首页异常、窗口配置、固定只读诊断。首页与诊断共享 `context`，用其中的空间、图、修订和节点定位草稿，运行、来源、对象、事件、区间和观察时刻固定在会话内。返回时重验权限和修订。切空间或撤权清除，不把正文、写权放进 URL。迟到响应不得替换已固定的上下文。
- `messages` 是文件字典，`commands` 给出各次交互顺序，`owners` 标注接线职责。样本集 2.0.0 使用 `formatVersion=2`、`kind`、`data`。键严格匹配，缺值使用明确允许的 null。未知版本、缺键、多键、重复键、错误类型或相斥状态拒绝。路径身份与 GET 查证参数也用消息表达，实际 GET 不发请求体。
- `timeline` 是案例 `unit-temperature-late-reading` v2 的观察帧，时间均为从 10:00:00 起计的毫秒。C72 独立预期见索引 `oracleCommit` 下的 `platform/docs/pump-samples/v2/unit-temperature-late-reading.csv`。第 13 秒沿用及时分支上次快照，勿改写其观察时间。同期完整分支先见业务结果，再从 `delivery.before` 查看交付，按 `delivery.lookup` 查得 `delivery.after`。
- U01 业务对象 P101 对应 D1（外部 iot-801），P102 对应 D2（外部 iot-802）。原事件 s1、s2、t9、t5 依接管顺序排列。D1 第 5 秒的报文 t5 在第 12 秒接管。窗口采用 held，等待时不发布结果身份，CSV 中 WAIT 的占位修订 0 对应投影 null。
- `zero`、`missing`、`partial`、`expired` 是不同规则的最小例，合法零用数值 0，缺失或失效用 null 和原因。部分例允许仅一泵参与，不降级 U01 的全员门槛。拒绝见 `errors/access_denied`，未知见 `publish-unknown` 和 `diagnostic`。未观测不显示失败，空目标列表不证明交付完成。

| 时刻 | 及时分支 | 完整分支 |
| --- | --- | --- |
| 10 s | 截止已收，D1 保持 10×9 + 30×1，均值 12，机组 26 ℃ | 同样覆盖，可信进度未到，等待 |
| 12 s | t5 接管已迟，原定稿 26 ℃ | t5 按采样时刻插入，D1 保持 10×5 + 20×4 + 30×1，均值 16，当前值仍为 30，未定稿 |
| 13 s | 原值不变 | W=10 s 封闭 [0,10)，两泵各覆盖 10 s，D2 均值 40，等权 28 ℃ |
| 13 → 14 s | 交付例沿用完整结果 | 第 13 秒计算已提交，A-1 已确认，B-1 回执未知。第 14 秒查证 B-1 已确认，发送次数保持 1 |

## 操作清单

`W=/api/workbench/spaces/{space}`，`G=W/graphs/{graph}`，`C=/api/control/spaces/{space}`，`R=C/point-rules/{graph}`，`D=W/debug-sessions/{id}`。以下均以路径空间和当前身份重新授权。浏览器使用现有 Bearer 会话，不得依靠投影取得写权。仅 GET 可在授权有效、上下文一致时重复读取。丢包、超时、5xx 或响应无法验证时保留原身份查证，查无记录也不能推断未生效。动作需重新授权。

### 既有接口（基线格式，受各服务开关限制）

| 方法和路径 | 权限 · 请求 → 响应 | 重试与查证 |
| --- | --- | --- |
| GET W/graph-directory[/after/{after}]、G | 图读 · 游标或图 → Page、DraftView | GET G 读当前版本，不自动换写入基准 |
| POST W/graphs，GET W/graph-create-requests/{requestId} | 图写、查读 · requestId、title → Created | 原号 GET |
| POST G/plan-preview、G/plan-explanation | 图写 · 下列五字段 → Preview、GraphExplanation | 无写效果，基准不变才重算 |
| POST G/saves，GET W/graph-save-requests/{saveId} | 图写、查读 · 五字段 → SaveView | 原号 GET，非终态不能另起保存 |
| POST W/graph-save-requests/{saveId}/resume 或 /cancel | 图写 · 空体 → SaveView | 仅显式操作，未知查同一 saveId |
| GET G/revisions/{revision}/contract-report、/point-inputs，GET W/output-targets | 图读 · 指定图修订或空间 → ContractReport、PointInput 列表或目标目录 | 同范围读 |
| POST G/point-trial、G/sampling-trial | 试算授权 · 图修订、计划指纹、节点、消息或 SamplingTrials.Request → Report 或 Result | 旧同步试算，无新报告复用保证 |
| POST/GET W/debug-requests/{id}，GET D、D/inputs、D/report | 调试授权 · Spec 含图修订、计划指纹、夹具、节点选择 → View、Spec、Report | 创建查原请求，后续按会话读 |
| POST D/advance 或 D/cancel | 会话授权 · commandId、expectedVersion → View | 先读会话，禁止自动推进 |
| POST /internal/workbench/spaces/{space}/graphs/{graph}/run-preparation（含 /published、/active、/sampling/{current或published}、/debug/{id}） | 控制服务凭据和用户授权 · graphRevision、planFingerprint → 冻结计划、摘要及适用资源 | 仅内部按原范围重验，不向页面开放 |
| GET R，POST R/commands，GET R/commands/{id} | 生命周期读、发布或启动写 · action、requestId、graphId、graphRevision、planFingerprint、controlRevision → 版本视图或命令回执 | PUBLISH 和 START 各自查原 id，202 待查 |
| POST C/runs/{operation}/commands，GET 同路径/{id} | 运行控制 · action、requestId、operationId、runScope、version、ownerEpoch、controlRevision → 回执 | 同操作原号查证 |
| GET C/runs、C/runs/{operationId}/deliveries 或 /frames | 组织观测授权 · 运行及筛选参数 → 运行、目标、帧视图 | 按原位置读，不发起 captures |
| GET C/sample-starts/observations/{operationId}[/time]、C/sample-starts/results/{operationId}/{time或report}/{limit} | 运行观测 · 操作及条数 → 采样进度、时间视图或结果 | 原操作读 |
| GET C/sample-starts/{requestId}/sample-delivery[/{effectId}] | 运行授权 · 原请求和效果 → Summary 或 Progress | GET，不能替代为 POST advance 或 reconcile |
| GET C/assets、C/acquisition/source?topic=…、W/scenario-templates | 空间目录读 · 资产、来源、模板 → 可见目录或来源 | 同范围重读，模板发布与规则发布分开 |

以上核对 GraphWorkbenchController、GraphDraft、GraphSaveCoordinator、GraphSaveRecovery、DebugSessionController、RunPreparationController、RuleCommands、RunStartController、PointRunObservationController、TimeRunObservationController 及 workbench-ui/src/api 的 graph、debug、asset、acquisition、scenario、workbench 客户端。workbench-api 的 preview-sessions 是包预览，不能当成图计划或试算报告。

**兼容保存**。GraphDraft 指向当前快照。旧 DraftView 可读，已知标题变更只提交 `saveId,expectedRevision,title,graphJson,editorStateJson`。后两项保留原字符串，分析和模板来源仍由服务端负责。见 v1 四个样本。未知必需字段导致不能无损写回时显示只读原因。旧客户端不能向旧路径发送新版信封。新版不能把旧草稿缺少的资源、进度、授权补成已验证。

原接口 SaveView 以 COMMITTED 表示已提交（resultRevision 为基准加一），ABORTED 为已终止，PREPARING 和 ABORTING 尚未终结。POST 对应 200、409（取消时 200）和 202。原意图按请求先查，异文 GRAPH_SAVE_REQUEST_CONFLICT，旧基准 GRAPH_REVISION_CONFLICT。已有 GET 只查，不做 resume。恢复扫描无用户凭据时只核实已有引用或完成原责任，缺失的新引用等待重新授权或到期，不能绕过授权。

### 扩展与待新增（v2 草案，未注册）

下表中扩展路径由宿主另行协商版本，不允许把新增键直接发给现有严格解析器。GET 路径里的参数取自对应消息。所有写命令在同租户、空间、调用者和动作下绑定原请求号、图及基准修订和完整内容，按已接纳输入先比对，异文拒绝。查证只读。相同内容只能关联原意图，恢复动作须由宿主明确支持，不能靠页面重发。

| 类型、方法和拟用路径 | 权限 · 消息 → 响应 | 重试条件及查证 | 负责 |
| --- | --- | --- | --- |
| 扩展 GET G/revisions/{revision} | 图读 · 图修订 → draft，含资产及可选日历 | 指定修订读取 | C101、C80 |
| 扩展 POST G/saves，GET W/graph-save-requests/{saveId} | 图写、查读 · save → receipt，requestId 映射 saveId | 原号 lookup | C101 |
| 扩展 POST G/plan-preview | 图写 · preview → plan 或 error | 原修订和本地序号不变才重算 | C87、C101 |
| 新增 POST G/isolated-trials，GET W/trial-requests/{requestId} | 调试 · trial → report 或未知 receipt | lookup 原号 | C98 |
| 新增 POST G/release-reviews | 计划及目标复核授权 · 候选 plan 和原报告引用 → review | 同候选可重验，无法复用则重新试算 | C98、C101、控制服务 |
| 扩展 POST R/commands，GET R/commands/{id} | 发布授权 · publish → receipt.publishedId；另取启动授权 · start → receipt.runId | 两次独立 lookup | 控制服务 C102、C103 |
| 新增 GET C/runs/alerts，GET C/runs/{runId}/events/{eventId}/windows/{startMillis}/{branch} | 受限观测 · 空间或固定事件、窗口、分支 → home 或 observation | 固定证据只读 | C100 |
| 新增 GET C/runs/{runId}/targets/{targetId}/bindings/{bindingRevision}/effects/{effectId}/attempts/{attemptId} | 授权查证 · attemptLookup → attemptReceipt | 重读原尝试，不创建新尝试 | C100、交付宿主 |

**草稿和证据链**。样本中保存基准 7，服务端提交 8，本地序号 19。表单和画布共享 draft，输入来源、端口、类型、单位、下游和布局一起保存。preview 仅解释候选，trial 才用隔离状态和模拟目标。report 嵌入原 trial，绑定图、计划指纹、包摘要、资源快照、样本、时钟脚本、预期、实际输出和报告号。服务端发布前重新验权并核对候选、报告、兼容性和控制修订。发布只冻结，启动按发布身份重新验权。样本中的摘要为脱敏占位，不用于实际准入。

`reviewCases` 按差异分别给出服务端决定。首发、公式、输入范围、时间口径、告警或计量状态变化必须取得匹配的试算报告。纯布局和说明保留证据。仅改目标也要核对绑定修订、映射、写权、影响路径和接收能力，只有明确 REUSE 才能复用。全部检查通过仍可要求重算。决定缺失拒绝，复核失败不得凭新报告绕过写权检查。

### 字段归属与错误表

| 来源 | 页面映射 | 限制 |
| --- | --- | --- |
| C74 来源与时间 | context.sourceId、samples.eventId、sampledAtMillis、receivedAtMillis、takenOverAtMillis、validUntilMillis | 指回原事件。样本把首次接收与可靠接管设在同一时刻，两者独立。segments 对应前值保持的业务生效区间 |
| C74 分支与结果 | branch、cutoffMillis、trustedThroughMillis、finalizedAtMillis、resultKey、resultRevision、completeness、computation | 区间左闭右开。可信进度和时间覆盖分别展示，不从墙钟或最大观测值推断 W |
| C74 目标 | runId、targetId、bindingRevision、effectId、attemptId、receipt、confirmedAtMillis | effect 是业务效果，attempt 是一次尝试。不同目标和绑定独立。allowedAction 来自服务授权，不是写权 |
| C75 资产与日历 | asset 和 calendar 的 spaceId、resourceId、publishedVersion、origin | 已发布版本，显式指定或继承。缺版不能回退最新。时间窗口可无日历，calendar 样本另示引用 |
| 工作台 | graphRevision、editSequence、sampleVersion、planFingerprint、reportId、publishedId、runId | 各自独立，不能以本地序号代替修订。上述映射只表达业务语义，不声明上游具体线格式已联验 |

**日历版本和来源**。v2 草稿以及保存、预览内的同一草稿，均以 `calendar.publishedVersion` 对应资产侧 `AssetResourceRef.version`。有日历时必须使用 Revision 的规范十进制字符串，允许 `"0"` 或 1 至 128 位无前导零的正整数字符串。拒绝 `"v5"`、`"05"`、JSON 数字等输入，不转换或回退。通过格式检查仍需核验精确版本及权限。该约束不扩展至 `asset.publishedVersion`。无日历引用时保留显式 null。

`calendar.origin` 仅映射来源类型。资产侧按本次授权与原草稿修订保留或重新解析 `AssetResourceRef.Binding.sourceId`。继承时指实际提供默认值的资产，指定时指显式选版的规则。不得从当前对象、图或诊断的 `context.sourceId` 推断，不信任客户端提交的来源身份。缺少原修订绑定、授权或可核实的来源依据时必须阻止保存。工作台消息不携带日历 sourceId，来源查证必须由后续服务执行。

旧错误仅返回 code。v2 使用 `data.code/message/location/action/lookupRef`。location 含节点端口及相关业务表单字段路径，lookupRef 只在原空间和授权范围解析。无权限必须清除受限状态，不能查受限引用。

| code | 业务含义 | 下一动作及查证 |
| --- | --- | --- |
| POINT_MISSING | 轴温点缺失 | SELECT_POINT，回查资产快照 |
| GRAPH_REVISION_CONFLICT | 基准已变更 | COMPARE_REVISION，回查图后显式处理差异，不覆盖 |
| TRUSTED_PROGRESS_REQUIRED | 来源没有可信进度能力 | REVIEW_SOURCE，阻止严格策略。与已有能力但暂未到窗尾的 WAITING 分开 |
| CALENDAR_VERSION_MISSING | 指定版本不可用 | SELECT_CALENDAR，查资源原版 |
| REQUEST_CONFLICT | 同号异文，兼容旧 GRAPH_SAVE_REQUEST_CONFLICT | LOOKUP，只查原号 |
| TARGET_UNKNOWN | 发送后回执未知 | LOOKUP_ATTEMPT，按原绑定、效果和尝试查证 |
| ACCESS_DENIED | 无权读取 | REQUEST_ACCESS，固定文案，位置与引用均为 null |

`invalidCases` 每项按 base 取一份原始消息，以 JSON Pointer 替换指定键，`<remove>` 表示删键。所有结果均应被拒绝，不能作为业务错误响应展示。
