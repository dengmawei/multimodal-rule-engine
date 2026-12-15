# WP01-T05 安装事务、协调器与证据裁决（实施记录）

2026-11-26。本稿记录事务、协调器和管理接口及其边界。T05最终83全量验证248项通过，范围结论见[交付记录](WP01-T05-delivery.md)；下文分阶段日志保留当时事实，不将早期未完成描述当作当前状态。依据开工V0.3 §5.6、§6/§8和T04交付 §6；未修改历史决策文档。

## 1. 当前实际范围

- 复用T02真实原材料、空间及账号归属、用途记录和本地审计事务。
- 独立安装operation，关联原上传operation；按空间＋精确摘要保存规范安装责任。
- 原请求查询、重复请求冲突、同摘要并发收敛；在校验前持久VALIDATING、hostId、attemptId及profile/SDK/信任快照摘要。
- 应用层分别裁决登记和拒绝证据；持久化报告、manifest、目录代次及本地审计。
- 同一原包快照产生的资源索引随目录事务持久保存，绑定路径、实际大小、摘要、manifest及校验profile；不保存临时文件路径。
- 独立保存attempt的宿主/workspace/目录key、绑定和终态报告，实际清理完成后记录释放事实。
- 环境故障后的显式重验保留旧历史、建立新INSTALL用途和幂等回执；普通安装请求仍不自动重验。
- 宿主私有workspace绑定稳定hostId/workspaceId；按持久attempt获得OS文件锁，拒绝错宿主、失踪的已启动目录及来源不明的目录。
- 实际InstallationCoordinator推进T02受保护材料→T03静态检查→独立JVM入口验证→结果事务→本地清理→引用释放；不是测试中直接拼装成功报告。
- 取消请求与审计同事务保存，绑定安装周期；真实进程终结前不得确认清理，取消与目录登记在权威事务中裁决。
- 原子建立CATALOG用途；实际本地清理结束后，独立释放INSTALL用途。

已接入InstallationDriver/Pump持久扫描、HTTP管理接口及工作台白名单转发，具体边界见§7–§8。两个实际应用JAR已通过Nacos读取配置并注册，由工作台按服务名寻址包服务，完成真实上传、安装、报告与引用查询以及分别重启后的原请求查询。见[运行说明](WP01-T05-nacos.md)及最终83全量日志；整体审查五项恢复/幂等缺口已修复并完成定向及全量回归。

## 2. 权威数据与事务

`V003__wp01_t05_installation.sql`在已授权的`gewu_it`中创建`wp01_t05_catalog`、`wp01_t05_request`；`V004__wp01_t05_package_binding.sql`补充不可覆盖包绑定。没有创建数据库或修改无关表。启动不自动执行DDL；集成测试显式执行这些平台迁移。

`V005__wp01_t05_resource_index.sql`补充资源索引头/条目；`V006__wp01_t05_attempt_history.sql`补充独立验证历史；`V007__wp01_t05_revalidation.sql`保存显式重验接纳回执。V003–V007均已在真实外部测试使用，尚无启动自动DDL。

协调器增量的`V008__wp01_t05_cancellation.sql`保存取消请求，`V009__wp01_t05_workspace_binding.sql`保存物理目录实例绑定；没有为STARTING/RUNNING重复建状态表，沿用V006的attempt阶段字段及条件更新。

| 记录 | 权威与边界 |
|---|---|
| T02 upload/operation/原材料 | 继续由AdmissionStore管理；READY不代表安装完成 |
| 安装目录责任 | 一个spaceId＋digest一条规范operation；不同摘要可并存 |
| 请求别名 | spaceId＋actorId＋requestId；绑定sourceOperationId、digest、安装operation |
| 最小包绑定 | spaceId＋packageId＋packageVersion唯一绑定digest/operation；与目录登记同事务，重复上传不覆盖，保留给后续墓碑保护 |
| 包资源索引 | 从同一校验快照生成，索引头及条目与AVAILABLE同事务；读回校验数量、顺序、路径摘要、manifest及整体指纹 |
| attempt历史 | operation＋attempt唯一；绑定host/workspace/安全目录key和INSTALL用途，旧报告独立保留；逻辑定位不代表物理宿主恢复已实现 |
| 重验回执 | space＋actor＋request唯一，绑定原attempt、预期代次、下一代次、新用途、校验绑定与原因；不能把回执的接纳代次当作当前状态 |
| 取消回执 | space＋actor＋request唯一，绑定operation、当前INSTALL用途、预期代次及原因；多份合法请求只表达同周期的取消，不影响以后显式重验 |
| INSTALL用途 | 接纳事务创建；整个校验与结果未知期间保护原材料 |
| CATALOG用途 | AVAILABLE事务创建；先接替保护，随后才能清理INSTALL用途 |
| 审计 | 沿T02本地审计表；接纳、别名关联、claim、登记、拒绝、释放随写入事务提交 |

用户资源读取/更新绑定tenantId、orgId、spaceId；唯一跨空间候选扫描为包服务内部、按宿主/目录指纹和固定策略过滤的有限身份查询，不对外暴露。改变状态使用revision和必要的hostId/attemptId前置。业务SQL只位于InstallationMapper.xml。目录、材料与引用属于同一包服务数据库责任，工作台不共享写表。

锁顺序为原材料→目录；所有权不靠Nacos在线实例或进程内Map裁决。相同请求返回原结果，不因重试更换attempt；同宿主/同物理目录重启后查询原attempt，不同宿主不能直接接管。物理宿主或本地证据丢失时保留责任及未知结论，不支持自动转移到另一宿主重新执行构造。

## 3. 内部接口与结论

| 接口 | 成功含义 | 结果未知及约束 |
|---|---|---|
| accept | UPLOADED责任、原材料引用和审计已在一个MySQL事务内提交 | 按原请求查询；不同内容/来源冲突 |
| claim | VALIDATING与固定host/attempt已持久化 | 不先启动任何T03/T04检查；同host不换attempt |
| RegistrationEvidence.checked | 静态必要检查明确PASS，原材料/SDK/profile/attempt匹配，T04真实成功终结符合登记条件 | 仅应用层使用，不能接收客户端“成功”声明 |
| publish | 报告、manifest、资源索引、终态attempt、AVAILABLE、CATALOG用途及审计已同事务提交 | 原operation查询；不同报告重放冲突；保留INSTALL用途 |
| RejectionEvidence / reject | 绑定材料的明确静态失败，或确已终结的非成功进程，形成持久REJECTED | 活进程、存活未知、缺少原字节摘要不得凭空终结 |
| finishCleanup | 宿主实际关闭Session及PreparedMaterial之后，INSTALL用途释放及审计已提交 | 此接口不替代清理；仅已终结目录状态可调用，失败继续保留引用 |
| inventory / attempt | 读取真实持久索引和历史事实 | 全空间条件；材料损坏或历史缺失明确拒绝，不清空重建 |
| revalidate / revalidation | 显式重验接纳、回执、当前周期发起者、新INSTALL用途及审计同事务 | 仅已清理的准入环境失败或明确取消；普通accept不复用该动作；重复查询回执不再重置状态 |
| beginEntry / entryRunning | 当前attempt的STARTING意图或实际RUNNING观察及审计已持久 | 先STARTING后T04.start；RUNNING不授予新执行权，不替代T04进程凭据 |
| requestCancel / cancellation | 取消意图及审计已持久 | 不等于已停进程；绑定当前用途，结果未知按原请求查询 |

`Registration`/`Rejection`是内部持久命令，不加入公共传输DTO白名单。领域层依赖公共值；应用层处理验证观察；JSON编码位于持久化适配。未来HTTP不能直接暴露publish/reject/finishCleanup。

登记使用当前安装周期发起者身份并记录实际服务调用者，防止释放另一账号持有的引用。组织内其他有MANAGE/READ权限的账号可显式重验，当前周期与新用途归属新发起者；原请求、旧attempt及审计保留原账号。后台接续必须从已持久化责任及受控服务身份建立上下文；不将请求体actorId当可信身份。

重验接纳`ENTRY_LAUNCH_FAILED`、`ENTRY_TERMINATED_UNCONFIRMED`及本增量加入的`INSTALL_CANCELLED`；要求REJECTED、预期attempt/目录代次一致、旧历史已CLEANED、旧用途确已释放、原材料READY。后者是明确取消后的显式重验，避免为了重试而要求修改原包字节，不涉及K3b墓碑重装。内容错误、构造异常和版本冲突不能通过“重试”绕过。旧报告不清空：仅当前目录投影重置，旧attempt历史保留。新profile/SDK/信任摘要由管理服务实际环境提供，不能由客户端声称已支持。重验回执读取在事务锁后使用current read，避免重复请求看到旧MVCC快照。

HostWorkspace负责真实文件归属与排他，已接入产品后台协调器。workspace首次必须是已存在的空私有目录，之后核对不可覆盖的绑定；每个attempt使用确定性目录key和独立OS锁。关闭lease只释放锁。清理前要求数据库终态与真实进程终结观察，再在process目录之外原子写入绑定该attempt的cleanup.authorized；重启时以终态历史、原目录身份和该标记共同允许继续删除，不再依赖已被部分删除的request.bin。没有此标记时仍须从原T04证据恢复并确认终结，不能因文件消失猜测未启动。目录归属标记最后删除；未知文件和非终态失踪目录不自动认领。锁文件保留，避免删除锁inode后出现两个持有者。该协议用于已约定的同宿主进程故障，未承诺任意磁盘丢失恢复。

## 4. 证据及清理不变量

1. 静态报告原有NOT_VERIFIED不改为PASS。受控加载事实另记`entry.controlled-load`；业务Planner、页面行为、Worker及恢复仍未验证。
2. 子进程报告PASS不足以登记；必须有监督器确认的成功终结，并核对报告与请求身份。
3. 退出码未知不升级成功。旧attempt、错误空间、SDK/profile/信任绑定不符不能登记。
4. 报告/manifest持久化后才能清理本地证据。AVAILABLE与本地清理完成是两件事；两种用途短暂并存是有意保护。
5. 拒绝不会自动删除原包或重新安装。K3b墓碑政策仍未确认；没有新增自动重装行为。
6. 普通审计投影失败不改变已提交事实；事务内必要审计失败必须回滚相应写入。
7. 包字节经过真实T02读取与摘要核验，MySQL和MinIO没有共同原子事务；本增量不改写T02分步接纳机制。

## 5. 验收映射与边界

新增子项使用T05后缀，保留原父编号：

| 子项 | 验证内容 | 证据 |
|---|---|---|
| A01-S12-01-WP01-02-T05-TXN01 | 同请求幂等、来源/摘要冲突、并发同摘要收敛；同包版本不同摘要的并发登记拒绝 | E03；InstallationExternalIT，真实数据库与对象材料 |
| A01-S12-01-WP01-03-T05-TXN02 | 新Repository实例查询原责任、持久attempt不被重试替换 | E03；只证明持久查询，尚非操作系统进程重启验收 |
| A23-S12-01-WP01-01-T05-TXN03 | 接纳、别名、登记审计失败同事务回滚 | E03/E11；真实事务＋明确故障注入点 |
| A25-S12-01-WP01-01-T05-TXN04 | 原材料/目录跨空间查询拒绝 | E03/E12；真实Repository空间条件与安装HTTP授权分别核对 |
| A01-S12-01-WP01-01-T05-TXN05 | T02保护材料→T03→真实T04 JVM→目录与报告持久化 | E01/E03/E12；真实包、class、进程及MySQL/MinIO |
| A20-S12-02-WP01-01-T05-TXN06 | 旧attempt拒绝、登记后清理引用接替、静态拒绝保留报告 | E03/E12；不替代协调者崩溃接续 |
| A01-S12-01-WP01-03-T05-RETRY01 | 实际启动器故障→终结清理→显式重验→真实Java成功；旧报告、新用途、回执和旧回调拒绝 | E03/E12；真实MySQL/MinIO/子JVM，非HTTP |
| A23-S12-01-WP01-01-T05-RETRY02 | 重验审计失败全部回滚；并发相同请求仅一份新责任 | E03/E11；真实事务，故障注入与锁等待 |
| A20-S12-02-WP01-01-T05-HOST01 | 私有workspace绑定、跨JVM排他、终态清理与中断窗口 | E12；实际文件/锁/独立JVM；数据库终态样例是明确契约fixture，不冒充完整故障恢复 |
| A20-S12-02-WP01-01-T05-HOST02 | 同host/workspace名称的另一物理根拒绝认领；绑定/审计回滚；实际目录继续原attempt | E03/E11/E12；V009真实事务和协调器，46日志 |
| A01-S12-01-WP01-03-T05-DRIVE01 | 有界分页、失败项继续、回绕与清理后退出候选 | E03/E12；调度契约测试与48真实MySQL/MinIO/JVM场景 |
| A25-S12-01-WP01-01-T05-HTTP01 | 安装HTTP未认证/只读/跨空间/身份伪造拒绝，固定绑定，不泄露异常 | E12；HTTP契约测试，Repository替身仅证明接口边界 |
| A01-S12-01-WP01-01-T05-HTTP02 | 实际HTTP上传→持久安装→应用后台驱动→目录/报告/释放查询 | E01/E03/E12；53真实Boot端口、数据库、对象及验证JVM |
| A01-S12-01-WP01-03-T05-HTTP03 | 结果未知查原请求、取消迟到回执、代次严格传输 | E03/E12；HTTP与持久回执职责分别验证，不以模拟响应代替事务 |

首次外部验证存在测试临时目录初始化错误，以及一次MySQL连接超时，均保留原日志；不能将这些记录解释为通过。`11-terminal-external.log`已执行10项外部集成测试，全部通过；此后新增诊断和SQL约束测试，最终全量结果另行记录。

测试使用独立`t05-test-tenant`、每轮随机org及既有桶内授权前缀。未执行原材料删除或绕过用途记录清理数据库；含有效目录/引用的测试材料保留为受保护证据，后续按T08真实清理协议处理。

每轮外部验证结束从真实Repository读取材料、目录与用途记录，保存`package-service/target/t05-external-evidence.json`。该快照不含凭据，包含可核对的空间、operation和digest；它证明本轮内部集成观察，不冒充完整B1。版本约束加入前的历史测试范围仅作开发过程证据，不作为最终目录约束验收。

最终事务增量验证：`platform/evidence/t05/15-binding-full-verify.log`中8个reactor项目成功，**180项测试，0失败、0错误、0跳过**，其中真实`InstallationExternalIT`为11项。快照已保留到`transactions-records.json`，逐类统计为`transactions-test-summary.json`。结束后验证子进程数为0，源码/文档/证据扫描未发现4个实际凭据值泄漏（含Nacos密码）。未重跑T02独立外部profile，不把它历史结果拼入180项。

索引/历史检查点：`25-index-history-full-verify.log`为8模块全量验证，**188项，0失败/错误/跳过，其中13项真实外部测试**；统计为`index-history-test-summary.json`。它接替前述180项检查点的当前测试覆盖，但不混入未重跑的T02独立外部profile。

版本冲突结算检查点：`27-version-rejection-external.log`中13项真实外部测试通过，成功JVM结果仍保留PASS，登记冲突追加独立失败诊断；实际关闭两个会话后，失败方无CATALOG用途且INSTALL释放。该次reactor仅到package-service，不替代最终双服务全量验证。

上述25/27历史检查点仅覆盖内部索引、报告、引用与历史事务，当时尚无产品自动协调器和HTTP安装入口，不作为当时B1验收完成；当前实现范围以§1及后续检查点为准。

显式重验检查点：`29-revalidation-external.log`的15项真实外部场景通过；`30-revalidation-concurrency-red.log`复现旧快照导致相同请求误拒绝，`32-workspace-concurrency-green.log`修复后并发场景通过。HostWorkspace的首次4项测试也在32日志通过；33日志验证真实跨JVM排他通过，但发现清理已删除标记、尚未删除空目录的恢复缺口，已修复，最终全量回归结果随后补录。

本增量最终全量结果为`34-revalidation-workspace-full-verify.log`：**8个reactor项目SUCCESS，198项测试，0失败/错误/跳过**，其中16项真实外部测试、6项宿主目录测试；清理中断红测已转绿。逐类统计见`revalidation-workspace-test-summary.json`，真实记录见`revalidation-workspace-records.json`。双服务制品、验证器制品和既有工程边界检查均执行。该结果仍不含尚未实现的HTTP/自动协调器/Nacos集成，不把历史T02外部测试计入198项。

## 6. 下一实施边界

### 6.1 协调器当前调用与故障语义

`advance(scope, operation)`读取权威记录，再claim和持有独占workspace；有限活跃句柄只保存当前宿主资源，不作为执行权来源。当前是内部产品接口，必须由已经完成鉴权的安装接纳责任或受控后台扫描调用，不向客户端暴露publish/reject/finishCleanup。后台服务身份记录在审计中，用户Bearer token不持久保存。

- PREPARING先读取原对象（现存INSTALL用途、READY、大小及摘要均核对），所有本地副本进入该attempt的scratch目录。
- 原材料用途使用按身份精确查询；面向观测的activeUses分页不能用于证明不存在引用。claim前重新核对实际SDK指纹，变化时保持等待诊断，不先启动新的验证。
- STARTING及审计持久化成功后才调用T04.start；结果未知时保留责任。重启遇到既有STARTING/RUNNING，只能恢复相同request/receipt，不能因为文件缺失就启动第二次。
- 入口终结后先保存结果、索引和历史，再关闭T04 Session和PreparedMaterial、清理workspace，最后释放INSTALL。登记已提交而响应丢失时，下一次查询已提交状态后仅执行清理。
- 目录登记前协调器JVM退出时，若T04退出凭据已持久，新协调器读取原凭据、重建同摘要静态证据并登记；不会重跑插件构造。缺少退出观察仍沿T04的UNKNOWN/TERMINATED_UNCONFIRMED规则，不将子进程PASS文件单独视为成功。
- 取消在未发起入口时可直接形成明确取消结果；已发起则请求T04取消并等待真实终结。若入口已成功但取消先于登记提交，保留入口成功事实并追加取消结果，不发布AVAILABLE。
- 活跃状态或未清理责任存在时，close明确报错，不将关闭管理对象当作资源已清理。宿主材料未知仍保留INSTALL和诊断；完整后台巡检/跨服务问题呈现尚待实现。

`36-coordinator-external.log`中首批5项真实协调器场景通过；`37-coordinator-crash-external.log`为6项，包含真实协调器JVM halt后同attempt恢复。取消与登记后崩溃窗口的最终结果以后续全量日志为准；39日志存在一个失败：慢构造测试包使用JarOutputStream加入了当前profile不接纳的ZIP extra字段，被静态检查正确拒绝，已修正测试包写法，没有放宽产品校验。

`40-coordinator-cancellation-external.log`的11项协调器场景已通过，含登记前/后两处真实JVM halt、持久取消、审计回滚及取消赢得登记锁时禁止AVAILABLE。`41-runtime-binding-red.log`、`42-material-use-page-red.log`分别复现运行时变化检测过晚、观测引用分页误判；对应修正纳入43全量回归。所有入口仍仅执行已确认的类型校验/初始化/无参构造，没有调用Planner业务或Factory.create。

### 6.2 T05退出与后续承接

继续同一T05工作包，无需再次确认既有技术或可信插件方案：

1. 目录列表、descriptor、attempt列表与历史报告查询及双应用跨进程B1已实现并在75全量验证通过。
2. Nacos config/discovery已用实际Boot应用验证，限定本平台测试配置与注册实例，没有升级共享服务端。
3. T05整体审查五项恢复/幂等问题已修复；83最后全量回归248项通过，退出证据已归档。审查发现与反例见实施计划，不以75正常流程结果替代后续修复证据。

K5页面隔离/内存预览与K3b墓碑限制已由用户在本轮明确确认，实际实现留T06–T08；本增量不实现页面、Planner业务、Worker，也不把S1/S2整体标为完成。

## 7. 物理宿主与后台推进

V009将每次attempt绑定到一个物理workspace实例指纹。指纹取自平台生成并保留的随机实例标记、规范根路径及宿主/工作区身份；不向插件或HTTP公开本地路径。相同宿主名称配置到另一个目录时，持久绑定拒绝第二目录。绑定与审计同事务，之后才取得本地OS锁和准备材料。

已启动责任缺少绑定或本地进程证据时保持未知与原引用，不自动补绑/新建进程。迁移根目录、丢失实例标记不是普通重启，需后续明确恢复流程。独立初始化目录不能伪装成旧实例；部署仍须使用唯一宿主身份，不支持克隆整台机器连同活动workspace后双机启动。

`InstallationDriver.tick()`采用有界keyset分页；未认领责任匹配当前固定profile/SDK/信任策略，已认领责任匹配宿主及物理实例指纹。每项失败独立记录有限原因并推进下一项，扫描尾部回绕。`InstallationPump`只负责调度与最近一批观测，不持有任务权威；停止管理服务不会默默取消数据库责任。诊断投影丢失后可重新查询，不能据投影推断资源已释放。

同周期的已接纳取消允许从旧绑定的未启动责任中被扫描；它只触发无执行的取消结算，不扩大插件执行许可。调度器另将有界本地活动身份与数据库候选去重合并，优先核对本机句柄的原责任；解决CLEANED已经提交、应答丢失后候选SQL不再返回该项的情况。本地身份只触发权威查询；分页游标仅由数据库页推进，不由本地句柄改变。

首次根目录初始化中断留下不完整标记时保守拒绝；禁止自动覆盖未知目录。46日志已验证15项真实协调器场景与7项宿主测试；48通过驱动器定向测试与真实DB候选→完整安装。

## 8. 当前管理API与装配

所有路由以`/api/t05/spaces/{space}`开头，复用T02隔离测试身份；生产身份仍未验收。服务端从验证上下文取得actor、tenant/org，不接受请求体身份替代。写入接纳、权限、用途与审计仍由包服务拥有。

| 方法/相对路径 | 权限和输入 | 成功含义 |
|---|---|---|
| POST `/installations` | UPLOAD＋READ；requestId、sourceOperationId、packageDigest均字符串；精确可信空间/摘要 | 202，公共OperationSnapshot；仅持久接纳，后台推进 |
| GET `/requests/{request}` | READ，当前账号的原请求身份 | 查询结果未知的原安装操作 |
| GET `/installations/{operation}` | READ | 当前公共操作/包状态、目录代次 |
| GET `/catalog/{digest}` | READ，完整sha256摘要 | 已登记目录；未AVAILABLE/DISABLED不作为目录返回 |
| GET `/catalog?limit=&after=` | READ，limit为1–50默认20；after为上一页返回的operation身份 | 有界目录展示信息及nextAfter，不包含尚未登记的安装 |
| GET `/catalog/{digest}/descriptor` | READ，精确摘要 | 已登记manifest公共描述，不返回宿主路径 |
| GET `/installations/{operation}/report` | READ | 已持久报告；未形成报告时409，不生成虚拟PASS |
| GET `/installations/{operation}/attempts?limit=&after=` | READ，按attempt身份分页 | 历史阶段、结果与释放摘要，不暴露内部执行定位 |
| GET `/installations/{operation}/attempts/{attempt}/report` | READ，原operation及attempt | 原持久报告；缺失与未就绪分别表达 |
| GET `/installations/{operation}/resources` | READ | 读取时的catalogGeneration、attempt/阶段/实际resourcesReleased；仅与同代次状态合并，独立于AVAILABLE |
| POST `/installations/{operation}/cancel` | MANAGE＋READ；requestId、expectedGeneration、reason | 202，CANCEL_ACCEPTED；不是进程终结确认 |
| GET `/cancel-requests/{request}` | READ，当前账号请求 | 原取消回执，保留原周期；不自动作用于新重验 |
| POST `/installations/{operation}/revalidate` | MANAGE＋READ；requestId、previousAttemptId、expectedGeneration、reason；精确信任 | 202，原规则允许的显式重验回执 |
| GET `/revalidation-requests/{request}` | READ，当前账号请求 | 原重验回执，与当前执行进度分离 |

JSON请求严格拒绝未知字段；代次使用规范非负十进制字符串，超出当前持久BIGINT范围明确拒绝。每个请求体上限64KiB。HTTP错误只暴露结构化安全错误码，不暴露JDBC、对象凭据或异常原文。SQL异常/响应丢失不能被解释为操作已回滚，应查原请求。

目录和历史分页按稳定身份的字典序，不代表时间先后，也不是跨页一致性快照；新增项若位于已有游标之前，需要从首页重新查询。仅两类分页接口接收after/limit，重复参数、未知参数及无界值拒绝。已存manifest或报告损坏返回503的证据错误码，不误报为客户端400，也不自动重建。

重验HTTP先在当前账号/空间权限下查原请求回执，匹配operation、previousAttempt、expectedGeneration及reason。服务端SDK/许可绑定使用原回执记录，不因另一实例的新策略快照改变同请求的含义；首次请求仍按当前精确信任准入。相同请求并发接纳造成冲突时只查询原回执，不重放修改，不借历史许可启动插件。

取消首次回执查询未命中后，若另一相同请求先完成并触发后续重验，本次可能读取到新用途。发生明确请求冲突时应用层只读原回执并重新核对operation、预期代次及原因；相同载荷返回旧接纳事实，不再次作用于新周期；不同载荷仍409。资源查询使用其实际观察到的目录代次，前端不能将旧周期的释放投影合并到新的安装状态。

工作台复用受控传输适配，显式开启`gewu.t05.proxy-enabled=true`，仍使用T02已有的代理凭据配置。只允许表中路由，不提供publish/reject/claim/finishCleanup转发，浏览器伪造的服务身份头被宿主自身服务凭据替换。上游支持明确的固定地址或Nacos服务发现模式；无实例不自动回退，不重放写入。配置及真实验证边界见[统一配置与服务注册发现接入](WP01-T05-nacos.md)。

包服务装配要求`gewu.t02.enabled=true`、`t02-isolated-test` profile以及`gewu.t05.enabled=true`，并通过仓库外`gewu.t05.runtime-file`提供：

| 配置 | 责任 |
|---|---|
| host.id、workspace.id、workspace.directory | 稳定唯一宿主身份、现有私有目录；不会自动创建或接管其他目录 |
| trust.file | 管理员维护的精确space＋digest许可；一次装配固定，不从上传内容获取 |
| runtime.java、runtime.verifier、runtime.contracts、runtime.sdk | 明确Java及外部分发位置，避免使用Boot应用整体classpath |
| service.actor | 后台接续审计的服务身份；原周期业务发起者保留 |
| entry.timeout-seconds、entry.capacity | 默认30秒/4，仅当前有界验证profile，不是容量承诺 |
| scan.batch-size、scan.delay-millis | 默认32/250，有限扫描；可在既有范围调整，不能替代持久责任 |

数据库升级仍由独立版本化SQL执行，应用启动不自动建表。MinIO/MySQL配置沿T02仓库外文件，不写入本runtime文件或Nacos。53日志通过真实Boot HTTP上传→实际材料/校验JVM→目录/报告/清理查询；嵌入式Boot处于测试JVM中，不能代替双应用独立进程或Nacos验收。
