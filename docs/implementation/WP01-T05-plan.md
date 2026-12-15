# WP01-T05 滚动实施台账

2026-11-26；依据开工V0.3 §5.6、实施准入 §9及T04交付 §6。沿用执行计划/TDD，持续实施，不新增总体架构评审。工作区无Git/AGENTS，保留现有源码及历史设计。

当前检查点：83完整8模块verify成功，248项全通过；T05范围已退出，见platform/docs/WP01-T05-delivery.md。以下早期记录按发生时状态保留；后续执行docs/implementation/WP01-T06-T07-plan.md，不将T05退出误作S1/S2完成。

## 已核对事实与裁决

- T01/T02/T03/T04已有实际实现；T04最终161项是历史证据，本轮修改后重跑。
- 数据库建表/平台表写入/限定清理、指定测试库和桶已授权。凭据留仓库外，不安装中间件。
- 用户随后明确提供Nacos开发环境 `nacos.example.invalid:8848/nacos`，namespace=`test-space`、group=`DEFAULT_GROUP`，凭据在本地`本机受控凭据文件`。以用户声明的开发用途为准，后续仅本平台独立服务名/dataId；不修改其他应用配置。尚待实际连通/版本/权限及集成验证，不因提供地址就标为通过。
- Ruling：沿实施准入§9区分上传operation和安装operation。T05使用独立PACKAGE_INSTALL请求身份，关联原T02 sourceOperationId/uploadId；同一安装请求查回原operation，不重用或重解释T02的READY/SUCCEEDED。
- Ruling：同空间/精确摘要由一条目录责任和一个规范安装operation协调；请求别名表记录不同调用者的请求→原operation。重复请求不同source/digest拒绝；不同内容可并存；重复登记不重新启用DISABLED/REMOVED。
- Ruling：安装权限暂使用已有MANAGE＋READ；信任许可另按管理员精确摘要列表，不能把MANAGE当插件执行许可。账号/空间方向不再询问。
- Ruling：T05与T02均属包服务，可在同MySQL事务内复用原材料引用与审计；工作台不共享写表。原材料引用在开始校验前创建，成功登记需无缝转目录引用。
- Ruling：T04本地进程凭据不替代DB attempt。持久hostId/attempt，校验先VALIDATING；同宿主进程锁协作。存活或宿主材料未知时不强行换attempt/释放；完整跨服务验证仍待实施。
- Ruling：目录登记事务先新增CATALOG用途，保留INSTALL用途；持久结论之后，宿主确实关闭Session/PreparedMaterial才能调用清理完成接口释放INSTALL。两者暂时并存是有意的保护，不把AVAILABLE等同于临时资源已清理。当前内部接口尚未暴露HTTP，后续协调器必须负责实际清理事实。
- Ruling：内部登记/拒绝命令与公开DTO分离。领域记录不依赖JSON、验证进程或Spring；应用层裁决T03/T04观察，持久化适配层负责原报告/manifest编码。静态NOT_VERIFIED保留，新受控加载事实另列，不升级业务语义验证范围。
- Ruling：资源索引由T03在同一原包快照校验时产生，包含文件路径/大小/摘要、解析manifest和实际profile。只保存值，不保存临时Path。索引指纹使用明确字段长度及稳定集合顺序，同时绑定manifest语义；入库采用索引头＋分批条目，与AVAILABLE、目录用途和审计一个事务。索引编码保护上界65536条，当前原包profile仍为8192，不改变其准入上界。
- Ruling：验证历史独立于当前目录投影；claim前明确hostId/workspaceId并持久化只由operation/attempt派生的安全目录key。这里的逻辑workspaceId尚不是物理目录已创建证明。旧历史不由目录覆盖，缺失历史拒绝接续，不给先前内部测试数据补造进程事实。

## 当前验证记录

- `04-installation-external.log`：测试在@BeforeAll读取尚未初始化的实例TempDir，6项错误；改为类级TempDir。未据此修改产品路径或放宽材料规则。
- `05-alias-audit-red.log`：六项真实MySQL/MinIO接纳测试通过；新增别名审计故障注入复现1项失败。已修复：新别名与INSTALL_REQUEST_LINKED审计同事务，重复别名不重复写审计；待后续完整外部验证确认。
- `06-evidence-red.log`→`07-evidence-green.log`：4项登记证据契约测试通过。它们使用明确标记的契约观察，不能代替真实外部证据。
- `09-registration-external.log`：普通测试通过，但外部测试在建立MySQL连接时超时，未开始登记场景；保留失败记录。随后确认MySQL、MinIO、Nacos HTTP和gRPC端口TCP可达，再执行真实验证；没有跳过外部测试或将TCP连通算作集成通过。
- 新增实际T02→T03→T04→MySQL目录测试和拒绝/清理测试，正在执行；实际结果以后续日志为准。
- `11-terminal-external.log`：真实外部10项通过，包含实际JAR/JVM证据后登记及失败回滚；中间reactor只到package-service，不能替代双服务制品全量。
- 后续协调器必须承接准入稿“安装幂等与失败接续”中环境故障显式新attempt的规则（原文第288行）。当前只实现重试请求返回原责任，**尚未实现显式重新验证**，不得把它误写为永久禁止REJECTED环境故障重试。扩展需持久旧attempt/报告历史、独立用途身份、旧进程终结/清理证明及新请求幂等；普通accept不承担这项状态变更。此项属于当前T05待实现，不转交K3b或请求用户重复批准。
- `13-transactions-full-verify.log`：8模块全量成功（含10外部项），随后核对准入§5.4发现最小packageId/packageVersion不可覆盖约束尚缺。`14-version-binding-red.log`用两个真实包/子JVM并发登记复现两者均AVAILABLE的错误；已新增V004绑定表、事务唯一键与冲突诊断。该约束不是完整Artifact体系，当前等待修复后的全量验证。

## 建设顺序与退出

1. [x] 安装请求/目录/claim的领域与MySQL事务；原材料引用、审计、幂等、跨空间、同摘要并发、旧绑定拒绝；真实DB验证。最终证据`15-binding-full-verify.log`。
2. [x] 证据裁决与原子登记：T03/T04绑定、报告保留、catalog引用接替install引用；失败与清理责任。
3. [x] 协调器、同attempt查询/取消/重启，实际子进程与MinIO材料，稳定宿主/目录归属。
4. [x] 包服务HTTP和工作台薄代理、受控配置；Nacos按实际环境接入与验证。
5. [x] 真实双服务/DB/S3/验证JVM失败注入；全量verify、代码审查、B1证据与剩余边界。最终83：248项全通过，见T05交付记录。

本轮不创建页面、Worker、Planner业务执行、T08墓碑重装；K5/K3b保留。未做的步骤不得因先导事务通过而标成T05完成。

## 2026-11-26 事务增量检查点

- `15-binding-full-verify.log`：8个reactor项目SUCCESS，180项测试（其中11项真实InstallationExternalIT），0失败/错误/跳过；版本冲突红测已转绿。两应用制品、独立验证器制品与既有工程检查均执行。
- `transactions-test-summary.json`只从本次完整日志逐类汇总，没有拼入历史target结果；`transactions-records.json`保存本次真实材料、目录、报告和用途快照。
- `transactions-resource-check.json`：验证子进程剩余0；扫描276个源码/文档/证据文件，4个实际凭据值（含Nacos密码）命中0，不输出凭据。
- 已完成step2中的成功/拒绝证据裁决、报告/manifest持久化、最小包版本不可覆盖绑定、CATALOG/INSTALL用途衔接与原子审计。**step2未整体勾选**：尚需持久包资源索引（准入§5.3要求），并接入后续宿主/attempt历史及实际清理协调。当前仅内部事务接口，禁止直接暴露为完整安装API。
- 并发版本冲突的事务回滚已经验证；协调器还需将该明确登记失败持久为REJECTED并清理本地资源，不能让冲突责任永久停留VALIDATING。新工厂应保留成功校验报告并另加登记冲突诊断，不能篡改子进程结果为FAIL。
- 下一步沿同一T05继续：补齐持久包索引及attempt历史，再做宿主目录/锁/恢复协调；随后HTTP/薄代理/Nacos和真实进程故障验证。T05全范围最终审查尚未执行，不用本检查点替代。

## 索引与历史增量（实施中）

- `16-inventory-red.log`为缺失模型/接口红测；17/18记录新模型通配import导致Identity歧义的编译错误，已修正显式import；19中4项真实包索引测试通过，缺索引仍可登记的新增断言正确失败。
- `20-index-persistence-red.log`→`21-index-external.log`：资源索引与绑定接通，12项真实外部测试通过，含索引写入失败回滚/重试、跨空间、清理后读回。没有把临时文件存在当作持久索引。
- `22-attempt-history-red.log`→`23-attempt-history-external.log`：13项真实外部测试通过；新增workspace替换拒绝、claim/历史/审计原子回滚，以及终态报告/索引指纹/释放事实的历史读取。
- `24-index-manifest-red.log`复现索引指纹未包含解析manifest语义，已补全明确字段编码；等待最终全量回归，不把该红测当作通过。
- 后续仍须实现：登记版本冲突的明确拒绝结算；环境故障显式新attempt及请求幂等（保留旧历史，使用新INSTALL用途）；物理目录与进程恢复协调；HTTP/薄代理/Nacos。当前没有这些接口的假实现。

## 显式重验增量裁决

- `25-index-history-full-verify.log`已实际完成，8个模块全部SUCCESS，索引manifest语义红测转绿；具体逐类统计在最终证据中汇总。
- Ruling：版本登记冲突保留原受控加载成功事实，追加独立registration.package-identity失败；以真正的MySQL版本冲突为触发，不接受客户端声明冲突。
- Ruling：环境故障重验是独立显式动作，要求REJECTED＋旧attempt已清理、原材料READY、新请求身份及预期目录代次。首批允许ENTRY_LAUNCH_FAILED、ENTRY_TERMINATED_UNCONFIRMED；内容/构造失败不静默解释为环境问题。其他类别保留明确拒绝，后续按证据扩展，不降低可信包和入口要求。
- Ruling：重验请求保存不可变回执，重复调用返回原接纳代次和新用途身份；当前状态另查询。重验不等于已经启动新进程，新claim才创建attempt。旧报告保留在attempt历史；新INSTALL用途不复活已释放用途。
- Ruling：组织内另一个有MANAGE/READ权限的账号可以显式重验；当前安装周期发起者随新请求更新，原始请求/旧attempt/审计保留原发起者。内部Repository不承担认证，未来HTTP必须验证权限；不能为了释放方便限制成仅原账号可管理。
- `26-version-rejection-red.log`→`27-version-rejection-external.log`：拒绝工厂和13项真实外部回归通过，冲突方REJECTED且无活动INSTALL用途。
- `28-revalidation-red.log`→`29-revalidation-external.log`：15项真实外部测试通过；真实不可执行启动器产生LAUNCH_FAILED，再以真实Java重验成功；旧报告保留、另一管理账号新用途、审计失败回滚和请求查询均验证。没有伪造进程ACK。
- `30-revalidation-concurrency-red.log`复现等待目录锁后MVCC旧快照读不到新回执，导致重复请求REVALIDATION_PRECONDITION；修复为锁后current read。`32-workspace-concurrency-green.log`该真实并发场景通过，两个请求返回同一回执/单一INSTALL用途。
- Ruling：物理workspace由管理员配置的已有私有目录承载；首次必须空目录，绑定hostId/workspaceId；attempt目录仅由持久身份派生。OS文件锁独立于待删目录且不删除锁文件，避免不同inode导致并行持有。关闭协调器lease不等于清理材料；已启动但目录失踪时保留责任，不重建进程证据。
- HostWorkspace首批4项契约测试已在32日志通过；真实跨JVM锁及清理中断窗口继续验证，尚未接入完整协调器。
- `33-workspace-partial-cleanup-red.log`中跨JVM锁通过，但终态清理在owner标记已删/空目录未删时重入失败；修复为仅绑定宿主的终态空目录可继续删除，含未知文件仍拒绝。34全量日志已通过6项HostWorkspace测试，最终reactor状态尚待结束核对。

## 协调器接续清单（下一实际编码，非新架构评审）

1. 将claim后的持久attempt绑定到HostWorkspace；启动前持久STARTING阶段，同attempt仅在既有request/receipt上恢复；缺失已启动证据不自动重启。
2. 使用既有INSTALL用途读取T02不可变对象材料，校验大小和原摘要；内部接续基于已接纳责任及服务身份，不保存用户Bearer token。所有临时副本归属该attempt的scratch目录。
3. 接通MaterialPreparer、T04 Session与真实查询；成功/明确拒绝先写DB报告/索引/历史，再关闭Session及PreparedMaterial、清理workspace，最后确认INSTALL释放。DB结果未知保留本地证据与用途，同operation查询后接续。
4. 接续需要重新生成静态证据时只读取相同受保护原字节，不重新执行插件；报告身份按attempt固定。存活未知/宿主失踪/材料不足保持诊断与保护，不把缺证据解释为失败后可重跑。
5. 协调器真实正常/故障闭环后接HTTP权限入口、工作台薄代理和Nacos实际集成；全T05最终才发起一次完整评审。K5/K3b不阻塞这些步骤。

## 2026-11-26 重验与宿主组件最终检查点

- `34-revalidation-workspace-full-verify.log`实际结束：8个reactor项目SUCCESS，**198项，0失败、0错误、0跳过**，含16项真实InstallationExternalIT、6项HostWorkspace测试；33清理中断红测已转绿。
- `revalidation-workspace-test-summary.json`只汇总34日志，`revalidation-workspace-records.json`保存该轮真实材料/目录/当前attempt/索引/用途快照。没有复用29/32统计充当全量结果。
- 未对真实库/桶执行越界清理。故意保留具有有效责任的验证材料；重验接纳但未执行的测试记录仍是UPLOADED和活动INSTALL，不谎报释放，不篡改状态清理。
- step2事务组件已完成本增量（含资源索引、历史、拒绝结算、显式重验）。步骤3的物理workspace组件已通过；自动协调器、持久启动阶段、HTTP/双服务及Nacos接入仍待实际实现，因此不勾选T05全范围退出。
- 下一项实际工作就是上述协调器接续清单，不新增确认轮次或泛化设计。当前无新增用户实质阻塞项。

## 安装协调器增量（2026-11-26）

- 44完整reactor已实际BUILD SUCCESS；逐类汇总保存coordinator-test-summary.json，真实记录分别保存coordinator-records-44.json及installation-records-44.json。该结果不包含后加的物理workspace绑定/驱动器测试。
- Ruling：为每个本地workspace生成并保留随机实例标记，加上规范根路径生成指纹；每个attempt启动前以MySQL事务绑定唯一指纹及审计。指纹缺失、变化或另一物理根均不静默接管。旧已STARTING但无绑定的责任保持人工诊断，不能自动补绑。代价是workspace迁址/材料丢失需要明确恢复流程，不能直接复制目录继续执行。
- 45为缺失fingerprint/bindWorkspace接口红测。新增V009物理workspace绑定，46验证真实数据库及协调器；后续驱动器以有界keyset分页推进持久责任，不以内存队列作为任务权威。
- 46包服务及依赖模块verify通过：15项真实协调器外部场景，7项HostWorkspace契约测试。47驱动器缺失接口红测后，48定向验证通过：阻塞项不饿死后续项/keyset回绕、宿主7项、真实候选扫描驱动安装并在清理后退出候选（1项外部）。48为明确选定测试，不声称全量回归。
- Ruling：后台候选全空间查询仅在包服务内部使用；未认领责任必须匹配固定验证绑定，已认领责任必须属于本host及物理workspace指纹。没有绑定的PREPARING可按原固定策略继续，STARTING缺绑定不自动接管。分页返回有限身份投影，客户端没有该全空间接口；失败项保留责任并继续推进下一项。
- 49 HTTP接口缺失红测→50定向6项通过；51真实HTTP转发反例（T05路由返回400）后添加显式白名单，不能转发publish/reject/claim/finishCleanup。52缺少装配红测后添加独立开关＋外部runtime配置、受控扫描泵。
- 53定向集成通过：在真实Boot包服务HTTP端口上传实际ZIP→T02真实MySQL/MinIO→安装接纳→后台T03/T04真实JVM→目录/报告/资源状态查询；工作台代理两项传输测试通过。53使用选定测试，不代表全量；嵌入式Boot服务与测试处于同JVM，不冒充两应用跨进程或Nacos验证。
- Ruling：安装接纳要求已验证用户的UPLOAD＋READ及精确可信空间/摘要；取消/重验要求MANAGE＋READ。固定策略和SDK绑定来自宿主装配，客户端不能提交校验成功、owner或绑定。HTTP操作状态沿公共OperationSnapshot；管理回执仅表示意图接纳，资源状态独立查询；取消迟到重试使用原回执周期，不以当前materialUse覆盖原责任。
- 扫描泵仅保存有界观测投影，关闭停止新扫描，不取消或清空数据库责任；同宿主恢复仍依据V009绑定和实际进程凭据。显式外部RuntimeLayout避免Boot嵌套JAR被用作插件classpath。
- 54正在执行完整reactor/全部T05外部场景，新增管理取消迟到回执及代次不隐式转型测试；以结束后的真实汇总为准。
- 54已终结为FAILURE：125项包服务普通测试通过，17项协调器中16通过、引用观测分页压力项超时（101.5秒超过测试90秒）；16项InstallationExternalIT通过，后两模块因失败未执行。线程观察显示真实MySQL事务仍推进，未发现重复验证进程。测试原本为102个引用逐项提交/释放，fixture改为显式事务内建立/释放已知集合，仍全部经产品Repository与真实审计、在协调器调用前提交；未放宽90秒或产品超时/分页/引用规则。55先定向验证该失败项，再执行全量回归。初始化提交结果未知则保留保护，不伪报测试清理成功。
- 55原失败项定向真实验证通过（1项外部＋1项Driver契约），采用原90秒时限；56重新执行8模块完整verify和全部T05外部场景，结果待实际结束。
- 56已终结FAILURE：普通包服务125项通过，协调器17项中1项在fixture的T02 begin阶段遇到MySQL EOF断连（尚未进入该测试的审计故障注入），rollback又因连接已关闭失败。其余16项协调器及16项InstallationExternalIT通过；原引用分页项本轮通过。没有关闭测试或将该异常改作成功。只读探测database-readonly-probe.log确认MySQL 8.0.46当前可读、wait_timeout=28800、uptime=1380868秒；没有改参数/业务表，也不能仅据此认定断连根因。57先运行两个应用接口反例，修正后再完成全量验证。
- 57实际9项HTTP测试中2项失败，分别为并发取消重试返回409而非原202回执、资源投影缺少catalogGeneration。已最小修正：明确REQUEST_CONFLICT后只读查询原回执并核对操作/代次/原因，不再次发起取消；资源投影附其读取时的规范代次字符串。58正在重新执行完整verify＋全部T05外部测试，不将前两轮失败删除或计为通过。

## 下一接入的具体工作（沿T05，不另立设计专题）

- 接入前接口收尾已实现：57复现取消首次查询未命中后的并发重验窗口，应用层现已在明确REQUEST_CONFLICT后只读核对原回执，不改变持久取消协议；同时补充资源投影代次。58的9项HTTP契约测试已通过，完整外部结果尚待终结。下一实际产品步骤仍为以下Nacos接入。
- 两个接口反例已在57复现并修正，结果以58最终验证为准；57不会被混入56统计。
- Nacos凭据已从用户指定忽略文件整理至仓库外`C:/example/config/wp01-t05/nacos.properties`，保存明确serverAddr/namespace/group及凭据，不打印内容；尚未做注册/配置写入，不计入Nacos联调通过。

1. 两应用加入已锁定Alibaba 2025.1.0.0 config/discovery starter，默认显式关闭联网；用仓库外配置开启。官方2025.x[接入指南](https://sca.aliyun.com/en/docs/2025.x/user-guide/nacos/quick-start/)要求spring.config.import，不能用bootstrap或关闭兼容检查（2026-11-26核对）。
2. 在用户指定开发Nacos nacos.example.invalid:8848、namespace ID test-space、DEFAULT_GROUP内仅用gewu-wp01-t05-*-it-随机ID的服务/config；先确认目标不存在，注册/发布本次无敏感配置，并在退出时仅删除/注销本次资源。不升级服务端，不改变其他服务。
3. 原凭据文件留在仓库外/忽略列表；启动参数只引用配置路径，不输出密码/token，不把数据库、对象存储密钥发布到Nacos。官方SDK3.x在旧服务端的默认空间差异不适用于显式test-space，但真实gRPC/导入/发现仍必须验证。
4. 验证两个真实应用制品的注册、配置导入及工作台通过DiscoveryClient寻址（固定上游模式保留为明确替代，不能把直连HTTP算作发现成功）；不自动重试结果未知的写入。注册信息不能替代安装权威记录。
5. 仍需目录分页/历史报告产品查询、双服务进程故障证据，再进行一次整个T05的fresh review及全量验收。当前不宣称B1/S1完成；K5/K3b到依赖任务再集中确认。

- 已实现InstallationCoordinator，复用实际T02对象材料、T03准备与T04会话，不另写包执行器。内部advance推进同一持久operation；尚未接通后台扫描/HTTP。
- Ruling：验证启动阶段先以STARTING＋必要审计同事务持久化，再允许当前持锁宿主发起T04.start；RUNNING是实际观察后的记录，不能授予其他宿主接管权。材料副本全部放入attempt的scratch目录，原材料由既有INSTALL用途保护，不保存用户Bearer token。
- Ruling：本地活跃句柄容量有界；DB结果未知不关闭/删除会话。下次按原operation查询：已提交则仅清理，未提交则用同一证据重试。历史STARTING/RUNNING但本地证据缺失时保留责任，不把缺失解释为允许再启动。
- `35-coordinator-red.log`→`36-coordinator-external.log`：首批5个真实协调器场景通过。包括正常成功、静态拒绝、登记已提交但响应丢失、启动审计回滚及已启动材料缺失；不是模拟检查器成功。
- `37-coordinator-crash-external.log`：6项真实外部场景通过，新增独立协调器JVM在真实插件退出后、目录登记前halt；新协调器从原request/exit receipt接续，保持attempt且验证器start次数为0。继续增加登记后清理前崩溃窗口。
- Ruling：取消意图独立持久化并绑定当前materialUseId（安装周期），带请求身份/预期代次/原因及事务审计；接纳取消不是进程已退出。登记事务检查同周期取消，先持锁提交取消的一方阻止AVAILABLE，取消不能撤销已经完成的目录登记。
- Ruling：取消后显式重验允许沿已有重验契约创建新用途/attempt；旧取消意图不作用于新用途。本项补充此前“仅环境失败”的首批限制，理由是用户明确取消不应要求篡改原包字节才能再次验证；仍需旧资源已释放及显式新请求，内容失败/版本冲突不因此放宽，K3b墓碑重装不受影响。
- `38-cancellation-red.log`为缺失取消协议红测；新增V008取消意图表/Mapper和协调器取消路径，真实环境结果待39日志核对。
- `39-coordinator-cancellation-external.log`为10项中1项失败：慢构造fixture的JarOutputStream自动添加ZIP extra字段，被T03按现有profile拒绝；已改测试材料为普通ZIP/JAR写法，未放宽产品校验。`40-coordinator-cancellation-external.log`11项通过，覆盖取消前/后、取消审计回滚、取消与发布竞争、旧取消不影响显式重验及登记前/后真实协调器JVM halt。
- `41-runtime-binding-red.log`复现SDK指纹变化直到T04.start才被拒绝；已增加claim前实际指纹核对，避免先分配无法继续的验证责任。它是明确的环境故障注入测试，不证明任意宿主文件热替换安全；运行时分发文件仍须受控。
- `42-material-use-page-red.log`在真实MySQL建立102个合法测试读取引用后复现INSTALL_MATERIAL_PROTECTION_MISSING：原activeUses有101项观测上限，不能作权威判断。新增内部精确materialUse查询，复用现有Mapper.findUse，不扩大观测页面和不改变引用身份；测试仅释放自身创建的读取引用。
- 43日志执行完整reactor＋全部T05外部场景，结果待结束核对。当前仍没有HTTP安装接口、工作台代理、后台扫描与Nacos运行接入，不能据内部协调器通过宣称B1完成。
- 43全量失败在分页压力测试复用了42留下的全局use_id，受到真实数据库唯一身份约束拒绝；其余12项协调器及16项安装事务场景通过。测试改用operation派生的唯一aaa前缀，不修改产品引用保护，44重新全量验证。
- 下一增量优先验证宿主身份误配置边界：两个不同物理根若被配置同一hostId/workspaceId，本地OS锁不共享。应在启动前把attempt与稳定物理workspace实例指纹绑定到持久权威记录，拒绝另一根认领同attempt；不能仅靠运维约定当作已经验证。先补反例和最小持久绑定，再接后台扫描/HTTP。属于T05实现收尾，不需新增用户选择，也不是完整控制面租约体系。

## 2026-11-26 网络干扰确认与 Nacos 集成

- 58实际FAILURE：普通包服务127项通过；协调器17项中1失败、11错误，多处MySQL EOF/读超时/无法建连；随后InstallationExternalIT的16项通过。保留失败记录，不计作已通过。
- 用户确认该时段确有网络问题，并明确Nacos用于统一config及微服务治理。无需再次确认已有技术方向；恢复环境回归仍须实际执行，不能因网络原因直接宣布通过。
- 59正在执行不含外部环境profile的完整8模块verify，结果与真实环境验收分别记录。
- Ruling：两应用装配Nacos config/discovery，外部配置显式启用；使用spring.config.import读取非敏感管理配置，包/可信许可/运行绑定不声明热刷新。工作台增加基于DiscoveryClient的明确服务寻址模式，保留固定地址作为显式模式；无实例不自动回退或重放写入。Nacos注册不取代用户/服务认证或安装持久责任。
- 发现候选扫描可能遗漏已改变验证绑定的UPLOADED取消责任：协调器允许无执行地结算取消，但扫描器仍要求旧绑定匹配。待用真实反例补齐同周期取消选择，不放宽任何插件执行许可。
- 59普通8模块完整verify通过，未带外部profile，不当作真实持久化复验。60缺失Discovery locator红测→61五项工作台测试通过；62制品缺少Nacos运行依赖红测后，两应用引入既有BOM的config/discovery starter。
- 63普通模块测试及新制品守卫通过，Nacos实际应用配置导入成功但测试进程清空环境后java.io.tmpdir落入C:/Windows而启动失败；清理立即读取还遇到配置删除的可见性滞后。修正独立私有临时目录、保留原始失败及有界删除确认等待；未改变Nacos服务器或绕过兼容检查。
- 64定向真实Nacos验证通过：两个实际应用JAR分进程，从指定Nacos读取配置/注册，工作台按服务名转发，包服务退出后503、重启后恢复转发。自有实例和配置已核对清理；63两份旧配置亦经只读API确认404。测试业务关闭，404是到达真实上游的证据，不冒充安装成功。
- 65开始验证旧可信绑定的待取消责任扫描缺口；网络干扰之后重新使用真实MySQL/MinIO，结果以本轮结束证据为准。
- 65真实反例复现：旧可信绑定UPLOADED安装已明确取消，但扫描候选遗漏；66定向真实场景转绿。SQL选择增加同tenant/org/space/operation/当前materialUseId的取消意图，覆盖UPLOADED和未绑定PREPARING；协调器既有取消路径结算拒绝与清理，验证器start次数为0。没有让旧取消作用于新重验周期，也没有扩大执行许可。
- 67开始完整8模块verify，包含全部T05真实MySQL/MinIO/验证JVM与新Nacos双应用测试；不采用单项成功拼接整体通过。

## Nacos 与网络恢复后的完整增量检查点

- 67实际结束：8模块SUCCESS，**233项、0失败、0错误、0跳过**。统计仅由67日志逐类汇总至nacos-installation-test-summary.json，包含18项协调器外部、16项安装外部、1项Nacos实际应用测试。旧56/58网络失败仍保留，不改为通过。
- coordinator-records-67.json、installation-records-67.json从本轮已核对时间戳的真实记录归档；Nacos双进程本轮事实在nacos-ref-c372d2eb8996/facts.json，实例已撤销、测试配置已删除。
- 扫描389个源码/文档/关闭后的证据文件，4个实际敏感值命中0；验证器/崩溃fixture/宿主锁probe及本次Nacos应用剩余进程0。未改动无关Java进程；有目录/恢复责任的真实材料未越权删除。
- 用户关于Nacos用途的明确要求已经落实到两个应用的config/discovery运行依赖、显式配置导入、工作台发现寻址和真实进程验证。服务端未升级；凭据留仓库外；缺实例/网络结果未知不触发自动重放写入。
- **T05尚未全部完成**。下一实际工作仍是目录/历史报告的用户查询收尾，以及把两个独立服务进程的认证、真实材料上传、实际验证器、持久登记和重启原结果查询串成同一B1验收；当前Nacos测试仅证明传输/config/discovery，业务关闭时真实404不是安装成功。
- 后续双进程业务验收建议复用现有T05真实包fixture（先生成受校验测试制品），两个打包JAR＋外部精确SDK/验证器RuntimeLayout，固定隔离测试用户/DELEGATE服务身份、唯一tenant/org/test服务名；只经工作台HTTP发起，包服务/工作台重启后按原请求查回，保存真实目录/报告/引用及审计证据。不要绕过Planner/运行内核扩展业务或重新写演示安装器。
- 到整个T05完成时再做一次fresh-context全范围审查；现在不以局部通过关闭T05或S1/S2目标。K5/K3b仍待相应页面/移除任务再确认，不阻塞当前独立工作。

## B1双服务实际安装与查询收尾

- 上一目标轮属于实际进展：67全量233项通过，Nacos配置/发现已具真实证据。本轮继续同一S1/S2目标，不缩减为只接入Nacos。
- 68缺失B1验证驱动红测后，复用T04真实测试类导出的ZIP，新增B1ApplicationsIT与独立t05-b1 profile；69定向B1通过（真实两个Boot JAR、Nacos、MySQL、MinIO、验证JVM）。这不是重新实现安装器，所有业务修改通过工作台HTTP。
- nacos-ref-01f284e9876d保存真实报告、引用、初始及重启快照、只读MySQL审计。首次安装响应体在客户端主动丢弃，再按原request查询；这是客户端结果未知场景，不声称注入了真实网线断开。包服务与工作台分别退出/重启，原operation/attempt/report保留；重复请求未增加attempt；活动原材料用途只剩CATALOG。服务委托actor及一次INSTALL_ACCEPTED/VALIDATING/AVAILABLE/RESOURCES_RELEASED审计均读回核对。
- 失败时若可能已有未终结责任，B1驱动保留私有host/runtime路径，不为测试清理删除恢复材料；结束的CATALOG原材料继续保留，不越过T08清理。
- 下一补齐最小目录页/descriptor和attempt历史报告查询：复用既有manifest和报告；有界keyset、空间READ权限，不暴露host路径，不新增规则/包发布体系。70先验证缺路由的真实HTTP契约反例。
- 70目录/历史路由反例为404而非应有的401；71新增受授权查询路由后10项HTTP契约通过。72工作台目录转发反例失败，补充严格GET白名单及仅after/limit的有界参数，不放开任意查询转发。
- 73未进入目标HTTP测试，当前VerificationWire源码缺少Identity显式import而编译失败（文件时间14:31:05，非本轮查询修改清单）；保留现有文件其余内容，仅补所需import。没有通过覆盖该文件或跳过验证器编译绕开问题。74重新运行真正的存储证据损坏反例。

## T05整体审查后的单轮修复

- 75全量8模块verify实际SUCCESS，包含t05-external与t05-b1（实际业务双服务、纯Nacos config/discovery均执行）。它证明当前测试范围，尚不能替代下列审查缺口。
- 整体独立审查已结束：无Critical，五项Important。修复范围为：①清理提交但回复丢失后本地槽位不能由扫描器释放；②递归清理中途崩溃丢失request后的接续；③启动前runtime检查失败被永久当作启动未知；④同客户端重验请求因服务端绑定变化失去幂等；⑤无原字节摘要的暂态静态失败被缓存，阻塞重试和取消。逐项用反例核对，不重复广泛审查或扩展架构。
- 76重验请求反例13项中2失败（期待202而得503/409）；77修复后13项HTTP测试通过。重放匹配客户端原意图，返回原持久回执，不重新选择服务端绑定或再次执行插件；新请求仍检查当前许可。其他四项仍在实施验证，T05不退出。
- 78真实反例复现清理已提交但响应丢失后driver无法释放容量；79复现启动前验证器材料不可用直接抛IO而未留下明确未启动观察。80测试失败来自同目录IntelliJ Maven install同时重编译，出现ObjectStore.Receipt/Rejection类暂时不可加载；不是数据库网络故障，不计作功能验收。待IDEA构建结束后81串行复跑，不停止用户的IDEA进程。
- 81串行测试确认容量回收、启动前失败修复有效；同时复现无摘要静态观察被当作拒绝证据的两个反例。新增子JVM清理注入使用Mockito后受清空环境的临时目录影响，三处崩溃fixture未到目标切点；为子JVM显式提供宿主私有临时目录，并保留私有stderr定位路径，未改变产品进程协议。
- 82定向复验SUCCESS：7项真实协调器参数场景全通过，包含容量1/清理提交后应答丢失、真实中途删除request.bin后JVM halt、原attempt不重跑构造、验证器未启动失败及显式重验、无摘要I/O观察恢复与取消。无摘要结果在MaterialPreparer转为暂态IOException，不再进入持久拒绝缓存；没有伪造摘要报告或PASS。
- 当前五项Important已完成对应修复与定向验证；下一执行完整8模块、T05真实环境+B1双应用+Nacos回归。新增HostWorkspace终态/真实退出前置的契约测试亦纳入最终回归；不提前宣布T05退出。

## 用户确认的后续产品政策（2026-11-26）

- **U / K5a**：管理页面与插件页面不同origin；首批已审核可信插件共用专用插件origin。不向插件提供管理凭据，不宣称同origin插件之间的存储完全隔离。
- **U / K5b**：首批PACKAGE_PREVIEW_V1使用临时节点、无规则图身份；宿主内存暂存跨iframe重载，整个工作台页面关闭后可丢失；不显示“规则保存成功”，正式图保存由WP02负责。
- **U / K3b**：保留移除墓碑，首批拒绝直接重启用同空间已移除包绑定；将来恢复同包需明确安装代次与审计，不擦历史。
- 来源为用户对本轮三项集中确认的明确回复；不改写历史V0.3的当时决策状态。T05后可直接按既有持续实施授权推进T06/T07及T08，环境安装或超出现有授权的资源变更仍按实际边界处理。
