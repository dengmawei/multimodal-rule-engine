# 服务配置与工程约定

## 采样图隔离试算

工作台和 Worker 的 Nacos 开关 `gewu.sampling-trial.enabled` 默认关闭。工作台需要图保存、规划、图工作台及 `gewu.graph-workbench.asset-service-id=control-service`。通过 `gewu.sampling-trial.worker-service-id` 发现隔离 Worker，默认值为 `worker-service`。混合部署时配置独立服务名，避免调度到未启用实例。内部调用沿用工作台图保存的请求超时，默认 5000 毫秒。授权取样另需控制服务启用接入预览。

两端由环境注入同一个独立的 `SAMPLING_TRIAL_SERVICE_TOKEN`，允许 32 到 256 位字母、数字、下划线及短横线。Worker 通过 `WORKER_SAMPLING_TRIAL_PACKAGES` 指定本机受控只读绝对目录，文件名为去掉 `sha256:` 的小写摘要加 `.zip`。仅预置通过当前 SDK 验证和信任审核的原包。试算进程不配置正式数据写权和外发凭据。更换包时先核实计划、准入及完整摘要。缺少原包直接拒绝，不回退其他版本。接口、样本和联验边界见[采样试算记录](../docs/sampling/trial/README.md)。

## 算子版本审核及计划用途

升级包服务前，先确认 V015、V016 已完成，再显式应用 [V021](../package-service/src/main/resources/db/migration/V021__operator_version_decisions.sql)。升级脚本新增版本决定表，将既有图引用保留为 GRAPH。停旧实例再切换，避免旧版绕过审核或按 GRAPH 释放 PLAN。回退前先用新版结算 PLAN 引用并停止受管类型的新建操作。旧版无法执行新的限制策略。

不增加配置键。包服务沿用接纳、安装和生命周期开关，工作台沿用生命周期代理开关。部署环境从 Nacos 提供，仓库默认关闭。上架、推荐与限制要求本空间 MANAGE，重试须沿用原主体、请求号和请求体。工作台取得 PLAN 需开启图引用接口和 GRAPH_WRITE，控制服务使用独立 RUN 接口，取材仍要求受控身份与本机宿主指纹匹配。SDK 增加点输入与回执输出接口后，部署时须统一包服务验证器、规划器、Worker 的 SDK 和契约制品。已验证的旧版材料不得直接替换指纹。

[参数、调用路径、验证报告与精确引用](../docs/group-temperature-versions/README.md)

## 按空间配置只读设备维表查询

工作台的 `gewu.graph-workbench.profile-file` 沿用既有空间、精确包摘要、规范化配置和连接器描述绑定。启用设备区域查询时，加入 `asyncModes: ["NONE","STRICT"]` 和 `lookupProviders: [{"spaceId":"实际空间","dimensionRevision":"asset-2026-12"}]`。每个空间可以授权一个当前设备区域目录修订；变更后重新校验草稿，运行使用原计划固定值。部署模板默认空列表。服务级开关由 Nacos 管理，访问令牌由受控凭据渠道注入执行端。

三包样例从样本入口按设备键进入查询阶段，再向捕获端重分区。规划能力应覆盖 `time=["event-time"]`、`ordering=["ordered","unordered"]`、`publication=["append"]`、`resourceClasses=["default"]`、`keyEncodings=["device-key"]` 和 `exchange={"KEY_BY":["ordered"],"REBALANCE":["unordered"]}`。在共享 profile 中合并这些能力并保留已有规则的声明。分别登记 SOURCE、OPERATOR、SINK 的三个精确摘要及其配置；运行端准入文件中的有限来源、捕获目标和排序也须匹配冻结计划。

## 配置在哪里

启用 Nacos 的部署统一在共享和服务级 Data ID 中维护可共享的运行参数，包括端口、功能开关、服务发现目标、超时、容量和扫描间隔。四个服务的 `src/main/resources/application.properties` 保留配置入口说明和离线启动的安全默认值。

| 文件模板 | 消费者/用途 |
|---|---|
| connections.properties.example | MySQL 连接池；包服务另读取 MinIO API、桶、专用前缀 |
| identity.properties.example | 包服务隔离测试身份、主体权限和有效期 |
| installation.properties.example | 验证宿主身份、许可清单、Java/SDK/验证器制品与调度参数 |
| package-preview.properties.example | 两个 origin、资源私钥文件、临时目录、读取额度 |
| proxy.properties.example | 工作台服务身份、固定寻址或 Nacos discovery 寻址 |
| workbench-preview.properties.example | 工作台自己的数据库配置、会话有效期和收敛参数 |
| nacos-bootstrap.yaml | 本机 Spring YAML 引导文件，启用 Nacos 配置管理与服务发现 |
| nacos-service-application.yaml | 各服务工作目录中的 `config/application.yaml` 模板 |
| nacos/*.yaml | 可直接发布到 Nacos 的共享和服务级 Data ID |

模板必须复制到仓库外，替换占位值后再启用。普通 `.properties` 子文件通过 `java.util.Properties` 读取，**不自动展开环境变量占位符**；Nacos/Spring 配置由 Spring 解析。不要将真实凭据写回模板，也不要把测试生成的临时配置当作部署配置。

## Nacos 统一配置与内部调用

在 Nacos 控制台选择目标 Namespace 和 Group，配置格式选择 YAML。Data ID 沿用已发布的无后缀名称。先发布公共配置，再发布四份服务配置。

| Data ID | 用途 | 默认端口 |
|---|---|---:|
| [gewu-common](nacos/gewu-common.yaml) | 四个服务共用的负载均衡和重试配置 | |
| [package-service](nacos/package-service.yaml) | 算子包、目录、预览授权、规划和 Worker 取材 | 18082 |
| [workbench-service](nacos/workbench-service.yaml) | 工作台、规则保存与规划、运行准备 | 18083 |
| [control-service](nacos/control-service.yaml) | 运行控制、样本执行授权与捕获 | 18084 |
| [worker-service](nacos/worker-service.yaml) | Worker 准备、取材和算子执行 | 18085 |

端口和业务开关沿用当前 S1/S2 隔离演示。确认本机端口及 Nginx 上游一致后，再启动新的制品。Vue 前端和 Nginx 由各自的部署配置管理。每个服务先导入公共配置，再导入同名服务配置，配置变更通过服务重启生效。既有已部署的 Properties 导入链可继续使用其原模板，切换到 YAML 时由启动引导指向新的 Data ID。

从既有 Data ID 迁移时，保留环境中已经设置的值，按模板补齐缺少的运行参数。包移除扫描、图保存恢复扫描、尝试遥测的参数已在各自的 YAML 中列出。这些参数只在对应功能启用后生效，补齐时沿用现有开关状态。新增条目保留原有环境变量占位符，环境变量未设置时使用 YAML 中冒号后的值。

| 配置归属 | 加载方式 |
|---|---|
| Nacos 地址、Namespace ID、Group、用户与凭据、Spring 导入位置 | 仓库外 Spring 引导文件和环境变量。 |
| 公共治理开关、功能开关、服务 ID、业务运行限额 | Nacos 公共及服务级 Data ID。 |
| 数据库和对象存储凭据、服务委托令牌、主机工作目录及本地受信材料 | 仓库外受控配置，按主机或部署身份提供。 |
| 无注册中心的离线演示 | 用原固定地址及仓库外配置。生产/联验启用服务发现时使用注册服务名。 |

### 服务启动

为每个服务指定独立工作目录。将 [nacos-service-application.yaml](nacos-service-application.yaml) 放到该工作目录的 `config/application.yaml`，写入准确的服务名和仓库外引导文件路径。Spring Boot 启动时会自动加载该文件。共享的 [nacos-bootstrap.yaml](nacos-bootstrap.yaml) 在本机设置 `spring.config.import`、Nacos 地址和命名空间，先读取 `gewu-common`，再读取同名服务 Data ID。地址使用 `host:port`，凭据通过环境变量或引导文件的仓库外受控副本提供。以当前 S1/S2 受控演示为例，启用 `t02-isolated-test` profile。

下面列出对应启动进程从仓库外提供的变量。涉及既有 Java 私有子文件时，仍按绑定接口的格式提供该文件。这些变量也可由已有外置 Spring 配置提供。

| 服务 | 需保留的本机环境变量 |
|---|---|
| `package-service` | `PACKAGE_CONNECTIONS_FILE`、`PACKAGE_IDENTITY_FILE`、`PACKAGE_TEMP_DIRECTORY`、`PACKAGE_INSTALLATION_FILE`、`PACKAGE_PREVIEW_FILE`、`PACKAGE_RUN_MATERIALS_WORKSPACE`、`PACKAGE_PLANNING_RUNTIME_FILE`、`PACKAGE_PLANNING_RPC_WORKSPACE` |
| `workbench-service` | `WORKBENCH_PROXY_FILE`、`WORKBENCH_PREVIEW_FILE`、`WORKBENCH_GRAPH_SAVE_FILE`、`WORKBENCH_GRAPH_PROFILE_FILE`、`WORKBENCH_RUN_PREPARATION_CONTROL_TOKEN` |
| `worker-service` | `WORKER_PREPARATION_FILE` |
| `control-service` | `CONTROL_RUN_START_FILE`，该文件保留原 Worker 会话对应的 `worker.origin` 和凭据 |

先在部署环境中提供上表所列的本机配置。建议依次启动包服务、工作台、Worker、控制服务。以包服务为例，从已配置的包服务工作目录运行 JAR。Windows Java 17 的服务进程设置 UTF-8，确保解析包含中文注释的 Nacos YAML。

```powershell
Set-Location '<包服务工作目录>'
$env:JAVA_TOOL_OPTIONS = (($env:JAVA_TOOL_OPTIONS + ' -Dfile.encoding=UTF-8').Trim())
java -jar '<包服务 JAR 的绝对路径>'
```

迁移原本地 Spring 配置时，保留本机凭据、路径和受控身份 profile。端口和业务开关从 Nacos 导入。复用本地环回绑定时，确保 Nacos 注册地址与调用服务实际能到达的监听地址一致。

工作台对包服务的引用、规划及页面授权，控制面对工作台和包服务的授权/准备调用采用 OpenFeign 与 Spring Cloud LoadBalancer。控制面对绑定 Worker 会话的命令走 OpenFeign 固定地址，Worker 取材和工作台代理按同一套服务发现规则寻址，沿用有界流式传输。外部审计目标和业务收据目标按各自的协议配置。

Nacos 服务发现仅选择可联系实例。委托凭据、运行权限、原请求查询和回执校验继续由对应业务模块处理。没有可用实例时返回未知或不可用，业务修改调用不在另一实例上自动重试。部署前用独立开发配置验证 Data ID、服务名、鉴权和实例下线行为。


现有 `gewu.t02/t05/t06/t08` 键为兼容已实现入口而保留。新增配置使用业务命名。功能默认关闭，开启时提供所需材料。建表、凭据和插件准入按部署流程独立处理。

## 场景模板与整图试算

启用图工作台的环境升级前，在工作台自有 MySQL 库的 V006 之后显式执行 [V007__scenario_templates.sql](../workbench-service/src/main/resources/db/migration/V007__scenario_templates.sql)。该迁移创建模板、当前整图试算结论和幂等命令回执三张表。旧图无需回填，历史试算没有服务端审阅依据，另存前需重新执行整图试算。应用启动不会自动建表。

沿用图工作台、包服务授权、资产绑定和结果目标授权配置。另存与发布要求当前图写入、调试和样本结果读取权限，停用要求图写入权限且为模板创建者。套用只产生未绑定的草稿，保存、试算和运行按新规则重新检查。详情见[真实服务联验](../docs/scenario-templates/real/README.md)。

## 业务表命名与迁移

表名使用领域含义，例如 `package_upload`、`operator_package_catalog`、`package_material_reference`、`workbench_preview_session`。不得使用 WP/T/S 等实施任务前缀。原 18 张表的精确映射位于 `../build-support/business-names.json`；当前 Mapper、DDL、测试证据查询均已切换。

2026-11-26 已对授权的 `gewu_it` 执行一次原子多表 RENAME，逐表核对迁移前后行数一致，详见 `../evidence/engineering-cleanup/table-rename.log`。没有删除数据，没有修改其他数据库或无关表。旧版服务不兼容新表名，必须和本次制品一起切换；出现新旧表同时存在时维护工具会拒绝执行，不自动覆盖或合并。

`RenameBusinessTables.java` 是人工维护入口，不是服务启动逻辑；仅从仓库外凭据文件读取连接，执行显式 18 表清单。新库直接使用当前业务命名 DDL；旧库先迁移再运行新代码，不能先执行新 DDL 制造第二套空表。现有迁移文件版本名保留以兼容既有显式应用顺序，后续新文件使用业务描述。未接入 Flyway，不声称自动解决其他环境的迁移历史校验。

## 注释与分层要求

业务注释说明：职责、前置条件、状态转换原因、事务边界、幂等与未知结果处理、真实资源释放条件。尤其禁止把禁用、读取结束、引用释放和材料删除写成同一含义。简单 getter 不堆叠无信息注释；变更逻辑时同步更新注释。

业务 SQL 继续放 Mapper.xml；DDL 和一次性维护脚本单独管理。构建检查禁止业务 Mapper/DDL 再出现任务编号表名。连接池容量、空闲数和连接等待超时可在两服务各自连接文件调整；代码中的兼容默认值与模板保持一致。

新增必需的 Spring 配置也有构建检查：代码通过 `getRequiredProperty` 读取的配置键必须能在对应服务的 application.properties 中找到，避免运维只能翻 Java 源码寻找配置入口。

## Nginx 本机工具

已从 https://nginx.org/download/nginx-1.31.10.zip 下载到 `C:/example/tools/nginx-1.31.10.zip`，解压至 `C:/example/tools/nginx-1.31.10`；`nginx -v` 与 `nginx -t -p C:/example/tools/nginx-1.31.10/` 已验证。压缩包 SHA-256：`F1CE5AB677B51BFF3F40BE1A696B7AA8C959897D8148ED824FAEE8F0A3A3A22A`（本地完整性记录，不冒称官方签名验证）。

官方下载及 Windows 使用说明查询日期：2026-11-26。Windows 版本用于本机联调，官方对其性能和可扩展性有限制；本次未注册系统服务、未开放代理端口，也未据配置语法检查宣称平台双 origin 代理联测通过。

## 本次验证结果

- `verify-local.log`：全量本地 Maven verify 261 项通过，零失败/错误/跳过，包含两项新增工程规范检查。
- `table-rename.log`：18 张授权平台表重命名，迁移前后逐表行数一致；重复检查无剩余旧表需要重命名。
- 首轮真实安装/禁用 6 项通过；第二轮真实页面授权 17 项通过；独立 `workbench-external.log` 的真实工作台会话 7 项通过。它们是不同运行的子范围，不合并冒充一次完整集成回归成功。
- 两轮完整内网回归分别遇到数据库建连超时、连接被本机软件中止并影响并发等待；失败记录保留在 `verify.log` / `verify-retry.log`。完整集成 profile 未整体判定通过，未放宽断言或关闭测试。
- `sensitive-scan.txt`：790 个文件、4 个实际环境敏感值、0 匹配。Nginx 版本与默认配置语法检查通过。


## 重验启用的验证索引迁移（2026-11-27）

T08-B 新代码在每次成功发布时写入 `package_validation_inventory`，包括首次安装，因此必须先显式执行包服务 `V013__package_validation_inventory.sql` 再启用新代码；不是仅使用重验按钮时才需要。新表以 operation/attempt 为主键，只有真实成功 attempt 与原资源索引完全关联时才回填，不覆盖原报告和清单。重复执行保留既有历史行；迁移按单维护者串行执行。

本机授权测试环境已由真实集成测试显式执行此文件；应用启动类仍不执行迁移。其他环境先核对 V003～V012 与业务表名整改已完成，停旧版安装写入并处理在途发布/清理，再迁移与切换新制品。不能让旧版本持续发布而遗漏新历史表；回滚应用前须评估已有跨管理员重验数据，不能直接用旧代码接管新周期。

不删除旧目录或新表历史以“回滚”；如迁移遇到既有证据不一致，停止对应写入并核查，不伪造回填。无需新增数据库、桶、Nacos 配置或配置开关。真实验收以本轮 evidence/t08 日志为准，前述工程整改数字是历史结果。
# 2026-11-27：移除协调配置与 V014 前置

本节是 T08-C 增量，不改写前文历史验收事实。新版用途 Mapper 无条件检查移除门：**部署任何本版包服务写入方前都必须显式执行 `V014__package_removal.sql`，即使 `gewu.package-removal.enabled=false`。** 不能把关闭协调开关视为免迁移。先停止/排空旧版本写入进程，再执行平台专用库迁移并部署；不支持仍可绕过移除门的旧版本混部。应用启动不执行 DDL。

迁移只创建业务表 `package_removal_operation`，不移除旧数据、不自动生成历史包清理任务。继续保留 V013 的 per-attempt 验证证据。业务 SQL 均在 Mapper.xml。

Spring 外置模板见 `package-removal.properties.example`。新增项：

|配置|默认值|前置与用途|
|---|---|---|
|`gewu.package-removal.enabled`|false|开启管理 API/持久扫描；需原接纳、安装、预览、生命周期均启用|
|`gewu.package-removal.scan-batch-size`|16|1–256，单轮候选数|
|`gewu.package-removal.scan-delay-millis`|1000|100–60000，扫描间隔|

来源是外置 Spring/Nacos 配置或模板列出的环境变量。模板不是普通 Properties 子文件。数据库、对象存储与身份配置仍读取既有仓库外文件；不新增凭据。

工作台复用已启用的生命周期代理，转发 remove、removal-requests 和 removals；没有新增移除按钮。只可删除持久操作准确记录的对象，不扫描桶/前缀，不按摘要删除其他上传对象。墓碑、历史报告和审计保留。

## 2026-11-27：T09 管理页面与代理验收增量

此处补充当前实现，不将上面的历史记录改写为当时已完成。Vue 工作台现已增加禁用、重验启用、移除、原请求查询和验证历史。管理权限仍由服务端验证；配置仍仅内存暂存。

`CatalogLifecycleNginxIT` 使用已有 Nginx 制品建立专用临时 prefix、日志/PID 和两个回环端口，测试结束仅关闭本轮实例；不是常驻演示部署。必须预先构建 `workbench-ui/dist`，以 `t09.nginx` 指定已有 nginx.exe、`t07.node` 指定 Node、`t02.connections` 指定仓库外连接文件。通过 Maven `-Dit.test=CatalogLifecycleNginxIT,ArtifactsIT,VerifierArtifactIT` 和 `-Dfailsafe.failIfNoSpecifiedTests=false` 选择该真实环境验收。不要将失败日志内的私有配置目录当作永久服务配置。

代理必须保持插件请求的完整 Host（包括端口，示例使用 `proxy_set_header Host $http_host`）；包服务继续独立校验精确 origin，不能通过关闭校验适配错误代理。插件资源入口不转发管理 Authorization/Cookie，不开放 `/api/`。本轮仅验证 HTTP 回环代理，没有完成 TLS 终止及生产部署验收。

原材料缺少 versionId 时，MinIO 适配增加桶版本策略读取：只有 OFF 才允许无版本读取/删除。凭据需要 `GetBucketVersioning` 对应的只读权限。版本策略为 ENABLED/SUSPENDED 或读取失败时，保留待核验责任；不将删除标记当作材料不存在。已有明确 versionId 的材料继续按精确版本访问。不得自行修改共享桶的版本策略来消除错误。详细证据和未覆盖项见 `../docs/WP01-T09-acceptance.md`。

## 规则草稿持久模块补充（2026-11-27）

WP02 首增量新增工作台拥有的 `rule_graph`、`rule_graph_snapshot`、`rule_graph_write`、`rule_graph_audit`。独立迁移位于 `workbench-service/src/main/resources/db/migration/V002__rule_graph_drafts.sql`，本次真实测试已仅在授权的 `gewu_it` 执行；不迁移其他数据库、不更改账号授权。迁移不由启动类执行，未改写既有 V001 历史文件。

目前是内部持久模块及事务测试，没有新增 HTTP 图保存入口或自动装配 Bean，因此没有新增运行开关或隐式环境地址。测试继续通过仓库外 `t02.connections` 指定凭据；不会将凭据写到此文档。GRAPH 引用与配置解析接入后再显式增加对应装配配置，不能现在把任意请求 JSON 当作已准入草稿。详见 `platform/docs/WP02-draft-persistence.md`。

## 图用途包引用补充（2026-11-27）

包服务新增 `gewu.graph-references.enabled`（默认 false），模板为 `package-graph-references.properties.example`。开启前依次显式执行包服务 `V015__package_graph_references.sql`、`V016__graph_reference_operator_type_length.sql`，并配置既有接纳/安装依赖；启动类不执行迁移。V016 保留原数据，将算子类型字段对齐 manifest 的 1024 字符契约；不改写已应用 V015。用途保护仍使用同一 MySQL 与原包材料，不引入其他中间件。

工作台内部保存协调新增 `V003__rule_graph_save_intents.sql`，依赖已有工作台 V002。仅在本平台库显式执行，用于保存意图、引用准备/补偿及审计；未新增公开图保存 API、定时驱动或配置开关，不能仅执行迁移就视为该功能已启用。具体边界见 `platform/docs/WP02-save-coordination.md`。

保存协调的 HTTP 装配使用 `gewu.graph-saves.enabled`（默认 false）和 `gewu.graph-saves.runtime-file`。迁移顺序为工作台 V002、V003 和包服务 V015、V016。隔离环境使用 `t02-isolated-test`，在包服务启用图用途引用，并通过既有 `gewu.t02.proxy-file` 提供服务寻址与委托凭据。图装配文件参照 `graph-saves.properties.example`，数据库连接配置与凭据留在仓库外。开关启用内部 GraphSaveCoordinator 及其存储、HTTP 客户端。

启用图保存后，可用 `gewu.graph-saves.recovery-enabled=true` 开启持久保存意图自动恢复。开关默认 false。每批大小 `gewu.graph-saves.recovery-page-size` 默认 8，允许 1–100。批间延迟 `gewu.graph-saves.recovery-delay-millis` 默认 5000，允许 100–60000。扫描使用图配置的原持有服务身份，可自动重查已发起的引用和执行补偿。缺少授权进入新引用操作时，仍需原用户恢复请求。

新建图引用要求用户 READ＋GRAPH_WRITE、服务 DELEGATE。GRAPH_WRITE 须显式加入授权测试主体，不因已有 MANAGE 而自动取得。`identity.properties.example` 已补齐工作台委托所需 DELEGATE 示例；这不修改任何现有真实账号文件。包服务的新引用 API 不等于工作台已具备保存规则的页面/API，详见 `../docs/WP02-graph-package-references.md`。

## 已安装包的规划读取

包服务 `gewu.package-planning.enabled` 默认 false。启用前显式执行包服务 V017，开启既有接纳和安装，并保留安装宿主私有工作目录及精确摘要信任配置。按 `package-planning.properties.example` 配置 Spring/Nacos 开关。必填的 `gewu.package-planning.runtime-file` 指向仓库外普通 Properties 子文件，格式见 `planning-runtime.properties.example`。规划使用独立 `planning-runtime` 制品，原安装验证继续使用原运行目录。

`gewu.package-planning.read-capacity` 默认 4（1–64），限制同进程持有的原材料读责任。`gewu.package-planning.recovery-delay-millis` 默认 1,000 ms（100–60,000），每轮最多检查 32 项。默认开关关闭时不启动读取恢复线程。开关和限额可以由对应环境变量或外部 Spring/Nacos 配置覆盖。主机恢复依赖本机进程标识与安装工作目录，目录和指纹不得跨主机复制。

规划制品的 contracts/SDK 字节必须与目录中当前成功验证的 SDK 证据一致。SDK 变更时先按既有安装和重验流程重新准入所需包。规划只使用真实安装目录与精确对象，不添加公开图规划地址，也不为已有图或任务换包。

跨服务规划需另外在包服务的 Spring/Nacos 配置中打开 `gewu.package-planning.rpc-enabled`，指定宿主已有的私有 `rpc-workspace`。工作台在已有图保存装配内打开 `gewu.graph-planning.enabled`，复用其包服务定位及独立的委托凭据。两侧默认关闭。内部路径 `/internal/package-planning/spaces/{space}/nodes` 只允许受信工作台网络转发，禁止加入浏览器/Nginx 和插件资源代理。

包服务处理预算默认 20 秒，工作台完整响应时限默认 25 秒。对象驱动阻塞时保留材料责任，返回后复核是否仍有预算。宿主可在原 JVM 存活时重试未知子进程会话的关闭，宿主强停后的临时目录需要按部署运维流程核对进程终止再清理。该范围不改变 V017 的持久原材料读恢复。

### 工作台草稿与计划预览

在启用图保存、包引用和两阶段规划后，可在工作台 Spring/Nacos 配置中额外开启 `gewu.graph-workbench.enabled`。默认关闭。将 `graph-planning-profile.json.example` 复制到仓库外，替换空间、已审核包摘要、规范化配置、连接器描述摘要和实际已准入的能力，路径填入 `gewu.graph-workbench.profile-file`。模板的全零摘要只用于展示格式。清单按精确 `spaceId`、包摘要、规范化配置匹配阶段角色及分区证据。宿主审批者维护清单，配置文件变更随工作台装配刷新，禁止从浏览器或插件代理发布该文件。`fixedRelations` 默认空，`contextRevision` 默认 `0`。没有配置状态、异步或终结能力时，默认无状态格式、`NONE` 及无终结模式，数据变更默认 `APPEND`。

多角色采样图沿用上述清单。每个需要 v2 快照的审批项在 `bindings[]` 内填 `samplingSnapshot`，默认省略或为 `null`。仅引用宿主已核对的机组、修订和内容摘要。输入、静态属性计算、关系分组和集合统计按需配置。空间取自本项 `spaceId`，控制服务按当前用户读取，须在 Nacos 配置 `gewu.graph-workbench.asset-service-id`。浏览器不得指定正文或自行授予可加权限。示例中的零摘要必须替换。

```json
{
  "samplingSnapshot": {
    "groupId": "G1",
    "revision": "1",
    "contentDigest": "sha256:0000000000000000000000000000000000000000000000000000000000000000"
  }
}
```

[采样编译样本](../docs/sampling/compilation/README.md)使用 `time=["sampling"]`、`ordering=["ordered"]`、`keyEncodings=["text"]`、`exchange={"KEY_BY":["ordered"]}`、`publication=["append","EVERY_RESULT"]`、`resourceClasses=["default","standard"]` 和 `stateFormats=[{"kind":"MAP","codecId":"public-value-json","version":"1"}]`。按实际能力审批分区保留、转发和其他发布策略。输出沿用 `gewu.graph-workbench.output-targets`，目录撤权后不复用历史许可。计划读取端需先升级到支持 `execution-plan-storage-sampling-v1` 的版本。旧格式保持原编码，旧版读取端会拒绝新格式。

使用 `stage-exchange-event-time-ms-v1` 时，审批者在清单 `fixedRelations` 中为每个获批空间配置固定关系，条目示例为 `{"spaceId":"sample-space","resourceId":"rel-a","descriptionJson":"{\"groups\":{\"G1\":[\"D1\",\"D2\"]}}"}`。同一空间内固定关系 ID 唯一，每台设备只能归属一个组，每份快照最多 256 台设备。工作台从规范化描述计算内容摘要，只向当前空间的包规划提供读权限，并在新格式计划中保存节点实际引用的快照。关系换版更新 `contextRevision` 后重新规划并另存规则版本，已冻结的运行继续使用原关系。按审批项声明 `FORWARD`、`KEY_BY`、`ordered`、`append`、`complete-upsert`、`APPEND`、`UPSERT`、`device-key`、`group-key`、`DISCARD_AUDITED` 及 VALUE 状态格式 `public-value-json` v1。运行宿主还须支持 `STAGE_EXCHANGE_TIME_V1`。

`gewu.graph-workbench.planning-budget-millis` 默认 30000，范围 500–75000，限制同一次图分析中包侧规划调用的合计等待。单次请求仍受前述规划客户端时限约束。多节点图的冷启动若触及整图时限，可在对应环境的 Nacos 配置中按实际日志调整。代理及客户端的读超时应覆盖整图时限和后续持久保存时间，原例中的 70 秒代理时限需随环境核对。工作台规划客户端 DEBUG 日志可用来核对节点、阶段和耗时，失败日志仅记录请求身份、状态和时限，不含配置、资源内容或凭据。服务实例发现及持久保存补偿遵循各自接口边界。管理入口位于 `/api/workbench/spaces/{space}`，包侧 `/internal/package-planning/` 继续由服务间调用。无新增数据库迁移。

工作台浏览器对图预览、保存、保存接续分别等待 85、110、60 秒。管理 origin 使用独立的工作台 API 路由时，可用以下代理配置覆盖保存的等待范围。客户端在网关超时后持有原保存身份，由用户查询或接续原请求。

```nginx
location ^~ /api/workbench/ {
    proxy_pass http://127.0.0.1:18083;
    proxy_set_header Host $http_host;
    proxy_set_header Cookie "";
    proxy_set_header X-Gewu-Service-Authorization "";
    proxy_cache off;
    proxy_next_upstream off;
    proxy_read_timeout 105s;
}
```

Vue 中“规则编排”与“算子配置”共用管理入口。Nginx 保持管理 origin 转发 `/api/`，插件 origin 只提供既有 `/plugin/t06/` 路径。随包配置仍需要启用预览资源和会话装配。编译 Vue 产物后，`GraphPlanningApplicationsIT` 可用 `-Dwp02.browser=true` 追加真实图页面验证，使用既有 `t09.nginx`、`t07.node`、`t02.connections` 参数。验收实例只使用本轮独立临时目录、回环端口和授权测试空间。

### 运行包引用

包服务 `gewu.run-references.enabled` 默认 `false`，外置环境变量为 `PACKAGE_RUN_REFERENCES_ENABLED`。启用前在包服务数据库显式应用 V018～V020，并启用既有接纳和安装配置。用户在同一空间显式授予 `READ`、`RUN_START`，持有引用的控制服务显式授予 `DELEGATE`、`RUN_CONTROL`。这些权限单独配置。`/internal/package-runs/` 通过受控服务间入口访问，管理页与插件入口继续使用各自已有的路由。

受控测试账户可在私有身份文件中显式授予 `READ,RUN_VIEW`，用于 `GET /api/control/spaces/{space}/sample-starts/observations/{operationId}`。该操作按授权组织空间、控制服务归属和精确操作 ID 查询现有计数与进度。控制服务使用既有委托凭据访问包服务的独立概况授权入口。应先部署支持该入口的包服务，再启用配套控制服务和查看账户配置。概况响应仅返回运行身份、计数、进度及交付摘要。

[均温运行诊断](../docs/run-diagnosis/README.md)复用 `gewu.run-start.enabled`、`READ,RUN_VIEW` 和同源控制服务代理。`GET /api/control/spaces/{space}/runs` 只读取当前控制实例已登记的分区，部署时须路由到实际持有者。未登记的分区不会自动发现。原回执查证使用宿主提供的冻结绑定，无需向浏览器配置目标地址或密钥。

[运行节点限时取样](../docs/run-diagnosis/limited-capture/README.md)默认关闭。启用时在 Nacos 设置 `gewu.run-start.diagnostic-capture-enabled=true`，用户需有 READ、RUN_VIEW 和 SAMPLE_RESULT_READ。外置 `sample.result-fields` 必须包含 entityKey、eventTime 和所有输入角色。只允许已确认分区的授权样本进入本页，转隔离试算另验调试权限。

查看样本结果须在同一组织空间授予 `READ,SAMPLE_RESULT_READ`，并在控制服务的仓库外运行配置中填写 `sample.result-fields`。留空关闭结果读取。字段以逗号分隔，支持具体的 `payload.<字段>`、`trace.<字段>` 以及 `entityKey`、`eventTime`、`quality`、`recordKind`、`change`。载荷只支持逐个投影标量字段，原始业务身份、追踪、事件时间及质量字段分别明确准入。字段策略在当前控制服务部署范围内生效，账户授权仍按精确组织空间校验。

工业模板结果按 `recordKind` 展示。需要在已有白名单中保留 `recordKind,entityKey,eventTime,quality`，并按本环境允许查看的业务字段合并下面各项。缺少授权的字段在页面显示未知。

| 结果类型 | 可按需加入的载荷字段 |
| --- | --- |
| 机组温度告警 | `payload.groupId,payload.episodeId,payload.transition,payload.effectiveTime` |
| 机组对齐指标 | `payload.gridTime,payload.meanTemperature,payload.syntheticMembers,payload.expectedMembers,payload.unavailableReason` |
| 班次用量汇总 | `payload.periodId,payload.start,payload.end,payload.closedThrough,payload.knownQuantity,payload.totalQuantity,payload.unit,payload.unknownMillis` |
| 工况时长汇总 | `payload.periodId,payload.start,payload.end,payload.closedThrough,payload.idleMillis,payload.runningMillis,payload.faultMillis,payload.unknownMillis,payload.validMillis,payload.totalMillis,payload.validRatio,payload.runningRatio` |

结果账户可通过 `GET /api/control/spaces/{space}/sample-starts/results/{operationId}/report/{limit}` 读取本空间报告，也可通过原请求接口读取本人发起的运行。原捕获写入仍由控制权限承担。控制账户的写入回执提供帧状态和输出数量，另有结果读取授权时可获得经过审计的投影。读取捕获、报告或核对数值时，控制服务先持久化实际访问者的审计。核对字段必须在同一白名单内。返回经过过滤的载荷时 `eventDigest` 为 `null`，报告 `COMPLETE` 表示捕获覆盖完整。审计提交失败返回结果未知。此改动复用控制库现有审计表。启用前同时部署配套包服务和控制服务。

#### 事件时间运行观察

控制服务已配置 `gewu.run-start.enabled`、`gewu.time-input.enabled`、`gewu.time-execution.enabled` 时，工作台可按原操作 ID 查询 `/observations/{operationId}/time`，也可经有独立结果授权的 `/results/{operationId}/time/{limit}` 读取捕获结果。接口均接在 `/api/control/spaces/{space}/sample-starts` 下。窗口时间及结果字段沿用仓库外控制服务白名单。概况派生自一致只读快照，超过明细额度时保留计数并显式显示窗口未知。授权继续使用上文空间内的 `RUN_VIEW`、`SAMPLE_RESULT_READ`、`RUN_START`。

`gewu.time-observation.max-frame-details` 由控制服务的 Nacos 配置提供，默认 512，允许 1～512。本地启动可通过 `CONTROL_TIME_OBSERVATION_MAX_FRAME_DETAILS` 设置。该值仅影响运行概况单次读取的逐帧明细，来源保管占用、持续模式待捕获数与外部目标确认保留各自原有口径。

管理 origin 的 Nginx 要把公开控制 API 送到实际控制服务。以下为同主机验证的示例，使用当前部署的控制服务地址修改 `proxy_pass`。

```nginx
location ^~ /api/control/ {
    proxy_pass http://127.0.0.1:18084;
    proxy_set_header Host $http_host;
    proxy_set_header Cookie "";
    proxy_set_header X-Gewu-Service-Authorization "";
    proxy_cache off;
    proxy_next_upstream off;
    proxy_read_timeout 70s;
}
```

插件 origin 继续只开放 `/plugin/t06/`；独立服务身份和内部控制入口不依赖浏览器代理提供。浏览器启动或推进收尾遇到结果未知时，按页面保留的原请求 ID 查询。

原包取材默认关闭，通过包服务 `PACKAGE_RUN_MATERIALS_ENABLED` 和 `PACKAGE_RUN_MATERIALS_WORKSPACE` 启用，使用现有私有快照目录。应用包服务 V017～V020 后启用 RUN 引用和取材。为受控 Worker 服务主体在归属空间分配 `RUN_MATERIAL_READ`。原包取材凭据和控制面 RUN 持有者凭据分开配置。可选 `PACKAGE_RUN_MATERIALS_CAPACITY` 的默认值是 2，范围为 1–8。每次输出携带运行、RunSpec、包摘要、原目录代次、验证尝试及 SDK 摘要。包服务硬停后，原进程确认退出可以恢复持久读责任，私有快照残留按运维策略清理。

### 独立控制服务的样本启动准备

控制服务默认端口 8083，`gewu.run-start.enabled` 默认关闭。启用时使用隔离测试身份 profile `t02-isolated-test`，通过 `CONTROL_RUN_START_FILE` 指向仓库外配置，参照 `control-run-start.properties.example`。在控制服务数据库依次显式执行 `V001__task_run_start.sql` 和 `V002__task_run_scope_history.sql`。MySQL 账户须可读写控制面自有表。四张表的关联由控制面事务和唯一键保证。V002 将逻辑范围改为普通历史索引，允许续跑保留同一 `runScope`。

包声明中的部署必需能力与节点声明一起进入固定计划。安装报告的 `CAPABILITY_DEFERRED` 表示声明已识别，支持性由部署阶段核对。当前有限样本画像缺少计划要求时返回 `SAMPLE_NODE_CAPABILITY_UNSUPPORTED`。Worker 还会在打开插件工厂前核对精确归档，对遗漏包级声明的历史计划返回 `WORKER_PACKAGE_CAPABILITY_UNSUPPORTED`。使用新版能力表的制品要按现有包摘要、验证代次和 SDK 摘要协议一同部署，旧运行与恢复材料继续使用其原绑定。

运行审计索引补投默认关闭。已有控制服务迁移后，先在本平台库显式执行 `V016__task_run_audit_projection.sql`，再用 `CONTROL_RUN_AUDIT_PROJECTION_ENABLED=true` 和外置 `audit.projection.*` 启用。V016 保留原审计字段，只增补投的到期和确认时间。在外置文件填入 `audit.projection.space-id` 时，待投选择、确认与延期均限定到该精确空间。留空沿用全库范围，索引必须获准接收控制库内所有空间的审计元数据。索引根地址使用 HTTPS，独立回环验证允许 `http://127.0.0.1`。目标和令牌由部署方提供，默认配置不会发送任何记录。

有限样本每次派出同一持久帧时，由控制服务签发绑定原工作摘要的单轮提交许可。通过 Spring 配置 `gewu.run-start.sample-commit-permit-millis` 或环境变量 `CONTROL_SAMPLE_COMMIT_PERMIT_MILLIS` 设置其时长，默认 60000，允许 1000–600000 毫秒。签发和条件提交均使用 MySQL 时钟，部署应维持该存储时钟稳定。许可过期返回 `SAMPLE_COMMIT_PERMIT_EXPIRED`，在现有运行门与归属仍允许时可按原帧重试。原工作摘要及 Worker 接口不变，已提交收据仍可查。运行门关闭或已换主的检查继续生效。此期限只约束控制面权威提交，Worker 不直接提交状态或对外派发。

有限样本的持久捕获额度由 Spring 配置 `gewu.run-start.sample-capture-max-effects` 或环境变量 `CONTROL_SAMPLE_CAPTURE_MAX_EFFECTS` 控制，默认 8192，允许 1–8192。额度按当前运行中已持久的效果计数，同一范围原计划续跑带入的捕获前缀也计入。整帧超过剩余额度时返回 429 `SAMPLE_CAPTURE_CAPACITY_EXHAUSTED`，保留恢复确认的原帧，本次捕获和交付写入均不发生。运营人员提高容量后可查回原帧并按同一位置重试。已有捕获及对应回执继续可查。各控制面副本应使用一致配置。报告的读取上限独立计算。

普通样本尝试遥测默认关闭，通过 `CONTROL_SAMPLE_ATTEMPT_TELEMETRY_ENABLED` 启用。队列容量由 `CONTROL_SAMPLE_ATTEMPT_QUEUE_CAPACITY` 配置，默认 128，范围 1–4096。派发间隔由 `CONTROL_SAMPLE_ATTEMPT_DISPATCH_INTERVAL_MILLIS` 配置，默认 1000，范围 100–60000 毫秒。独立线程将标记写向 `io.gewu.platform.control.application.SampleAttemptTelemetry` 日志类别，每轮最多 32 条。可为该类别设置独立的日志输出。标记包含操作身份、随机窗口和尝试类型，载荷与凭据留在原业务边界。最多保留 256 个进程内操作窗口，派发线程清除空闲 15 分钟的窗口。

按原运行授权查询 `GET .../sample-execution/attempt-telemetry`。已启用且本实例拥有窗口时显示 `PROCESS_LOCAL_SAMPLE`，分列显式入口请求和 Worker 轮次请求的观察数、本地日志调用完成数、队列拒绝或出口异常的丢样数。单类标记的观察数减去派发数和丢样数为等待或在途数。重试可多记普通尝试。窗口缺失或遥测关闭时返回 `NO_WINDOW` 或 `DISABLED` 及空计数。窗口随进程重启重建。持久的 `.../sample-execution/progress` 继续独立提供接管、帧、恢复确认、捕获及目标确认，其中 `attemptTelemetry` 描述持久视图自身的统计口径。普通日志调用完成也无法据此判定远程日志持久化。

索引适配需接受 `PUT /audit-events/{eventId}` 的 JSON 元数据，对同一事件身份和内容原子接收，收到重复请求时返回同一结论。只在持久接收后返回空的 HTTP 204，带唯一的 `X-Gewu-Audit-Event-Id` 头并回显对应身份。正文为 eventId、operationId、tenantId、orgId、spaceId、actorId、serviceActor、eventType、UTC ISO-8601 createdAt。投影确认失败或应答未知时以原事件重试，索引不可用不影响同事务写入的审计事实和原运行操作。已确认记录属于同一逻辑索引，更换索引应单独重建历史，凭据轮换不改变索引责任。

在已启用图保存的工作台启用 `WORKBENCH_RUN_PREPARATION_ENABLED`，配置独立的 `WORKBENCH_RUN_PREPARATION_CONTROL_TOKEN`。控制服务通过该部署凭据和原用户身份读取固定图计划，并另外使用包服务配置的持有者凭据取得 RUN 引用。控制服务自己的样本准入文件按 `control-sample-admission.json.example` 设置，替换示例摘要为获准连接器的真实描述摘要。服务间地址使用受控网络上的固定根地址，部署配置凭据留在仓库外。

受控验收可通过 Maven `-Pcontrol-external -Dit.test=RunStartExternalIT,GraphPlanningApplicationsIT,ArtifactsIT,VerifierArtifactIT,PlanningArtifactIT -Dwp03.control=true`，同时设置仓库外 `t02.connections`。见工程进度中的证据记录。

### Worker 被动实例准备

控制服务升级时继续执行 `V003__task_worker_preparation.sql`。原启动查询、准备和取消仍使用原请求身份。启用 `CONTROL_WORKER_PREPARATION_ENABLED` 后，`POST /api/control/spaces/{space}/sample-starts/{requestId}/worker-preparation` 向固定内网 Worker 下发持久命令。控制面配置 Worker 地址和内部凭据。

Worker 在工厂构造和算子回调期间绑定当前包的上下文加载器，退出调用后恢复宿主线程。关闭加载器前，仍使用该加载器或其子加载器的活动线程会使原命令保持 `CLOSING`，内部关闭接口返回 `WORKER_PLUGIN_THREADS_ACTIVE`。加载器、相关 JAR 和包材料随原关闭责任保留。线程退出后重试同一关闭命令，已成功的算子关闭回调会保留其完成状态。此检查的证据范围是可通过线程上下文识别的资源归属。脱离该上下文的线程、原生句柄和无关联连接仍需相应的托管或进程隔离。

控制服务随后执行 `V004__task_initial_unit_authority.sql`。同一启动操作已收到业务实例就绪回执后，`POST /api/control/spaces/{space}/sample-starts/{requestId}/unit-authority` 登记当前 Worker 会话内的初始 Unit 和直连通道，并在同一事务记录运行门、Unit 归属、ownerEpoch 和提交分支身份。GET 同路径查询原决定。运行门保持 `PREPARING`，等后续入口和捕获端准备。取消先将运行门及 Unit 预授权一起关闭，再确认 Worker 释放和包用途结算。本增量沿用现有控制面开关和 Worker 内部凭据。

控制服务执行 `V005__task_sample_source.sql` 后，启动操作原调用方可在预授权后的 `PREPARING` 期间调用 `POST /api/control/spaces/{space}/sample-starts/{requestId}/sample-input`。请求包含 `manifestId`、`sourceNodeId`、`sourcePortId` 和按顺序排列的 `records`。首批按一个来源输出端口固定 1～256 条 APPEND 事件，请求与规范编码均限 512 KiB。记录使用公共值编码，大整数、小数和 epoch 秒按十进制字符串传输。

样本清单、来源位置、事件摘要及审计一起提交。回执为 `STAGED`，包含固定 RunSpec、来源 Unit 和位置证明。运行门仍保持 `PREPARING`，UnitInbox 接管由后续运行入口另行确认。提交结果未知后使用原路径 GET。准备期间可用相同内容重试，换清单、换顺序或换内容会触发冲突。取消后保留原 GET 证据，关闭样本写入。

升级当前控制服务前继续执行 `V006__task_sample_ingress_inbox.sql`，取消流程也使用该迁移提供的记录。原启动路径下 `POST /{requestId}/sample-ingress` 使用已登记的样本清单及 Unit 授权决定创建来源 Lane 和目的 UnitInbox，GET 同路径查询持久登记与进度。回执 `READY` 表示来源路由和入箱登记已保存，初始接收位置为 0，查询取消后的记录仍可解释原登记。

`POST /{requestId}/sample-ingress/positions/{position}` 只接收原清单连续位置，GET 同路径读取已提交接收证明。来源位置、每条 Lane 序号、入箱代次与入箱合并序号在共址事务中一并更新，入箱保留原载荷引用和摘要。缺口返回 `SAMPLE_INGRESS_GAP`，客户端可查询原进度得知下一位置。运行门尚未放行或已经关闭时，投递请求返回 `SAMPLE_RUN_GATE_CLOSED`。

启用执行前应用 `V007__task_sample_execution.sql`。迁移在原运行门约束中加入 `RUNNING`，并创建提交帧与隔离捕获记录。保持现有隔离测试 profile 和权限，可通过原启动路径下 `POST /{requestId}/sample-execution/activate` 重新核对原 Worker 会话并放行。原无状态适配支持一个来源、一个线性融合阶段和一个同库捕获目标。执行使用固定 RunSpec。在现有 512 KiB 清单限额内，每个输入及每轮输出内容最多 32 KiB，每轮输出不超过 32 条。

放行后，`POST /{requestId}/sample-execution/positions/{position}` 按位置接管和执行，GET 查原帧。成功的 `COMMITTED` 只说明帧已提交。原位置的 `POST .../confirm` 在单独事务回查完整帧、入箱源材料及前驱前缀，达到 `RECOVERY_CONFIRMED` 后才允许 `POST .../capture`。捕获以固定隔离目标和效果身份写入，并与 `CAPTURED` 原子提交。GET 捕获可在取消后读回，前一位置未捕获时拒绝后继位置交付。有未结算的已接管位置时保留原包用途。当前故障域为 Worker/控制服务进程故障且同一 MySQL 数据仍可访问。

升级正常终止协议前应用 `V008__task_sample_termination.sql`。V008 扩展运行门和启动行的持久状态。当前控制服务按 V001～V014 的顺序执行缺失的版本。V009 区分无状态与有状态样本，V010 承接确认前沿及 Worker 接管，V011 增加同次运行暂停继续，V012 固定停止检查点与恢复用途，V013 记录跨运行续跑声明，V014 保存外部交付绑定、待交付责任和目标确认。已完成迁移的库只补应用后续版本。升级 V010 前停止旧版控制服务写入，以原确认帧为既有运行回填恢复前沿，完成后使用新版控制与 Worker 制品。

- `POST /{requestId}/sample-execution/end` 在清单 DATA 均可靠接管后登记有序 `INPUT_END`，占用 Lane 和入箱的下一序号。提前结束返回 `SAMPLE_END_BEFORE_INPUT_ACCEPTED`。
- `POST /{requestId}/sample-execution/stop` 固定当前已接管位置，关闭新来源接管。独立保留终止理由和切点，因此停止可只完成清单的一部分。
- 同一理由重复提交返回原 `terminationId`。另一理由或取消不能覆盖已登记的终止。GET `.../termination` 查询，POST `.../termination/advance` 每次最多驱动一条已接管输入。未知结果按原操作继续。全部已接管输出恢复确认并捕获后才关门撤权，再确认本次运行的 Worker 实例关闭和包用途释放。回执 `workerClosed` 对应这个运行实例的关闭证明。自然结束为 `COMPLETED`，主动停止为 `STOPPED`。
- GET `.../report/{limit}` 按来源位置和输出次序返回已持久捕获的证据。上限 1～256 条，返回的事件载荷另限 512 KiB。限额截断、尚未全部完成或主动提前停止的报告为 `INCONCLUSIVE`，仍可查询实际捕获记录。自然完成且证据全量才显示 `COMPLETE`。
- POST `.../report/{limit}/check` 可在全量证据下比较一个数值字段。JSON 参数 `sourcePosition`、`outputPosition`、`field`、`expected` 都用字符串传输，例如字段 `temperature` 和预期 `"26.85"`。比较保留原十进制精度。结果为 `PASS`、`FAIL` 或 `INCONCLUSIVE`。

`V009__task_sample_key_state.sql` 增加样本分键路由和每键状态头。首批有状态适配为单来源 `KEY_BY` 到一个独立有状态阶段，再由 `REBALANCE` 送往无排序约束的同库隔离捕获目标。入口按固定清单中的设备键登记 Unit 和入箱，同一阶段副本可处理多个设备 Unit。每轮算子只读取本键已提交的 `ValueState`；状态以 `public-value-json` 编码，当前支持版本 `1`、默认命名空间和无 TTL 的描述。状态快照与输出进入同一提交帧，状态头在同一事务推进。恢复确认同时校验全局样本顺序与每键状态前驱，确认完成后才允许捕获输出。

使用 `-Dwp03.worker=true -Dwp05.state=true` 运行 `GraphPlanningApplicationsIT` 的分键样本。该验收部署在 Planner profile 中显式声明 `keyEncodings`、`stateFormats` 和交换顺序能力。普通无状态示例继续使用自身的 profile，不自动获得新能力。

分键样本支持按接管切点主动停止。样本驱动按来源位置串行推进，各设备分别维护入箱顺序；跨 Unit 并行属于后续调度验收。多入箱 `INPUT_END`、跨运行的原计划续跑仍待后续任务。异步、定时器、MAP/LIST 状态及生产连接器未在本样本 profile 准入。

### 同一运行的 Worker 接管

`V010__task_sample_worker_recovery.sql` 保存确认前沿、接管决定与原未确认帧。受控有限样本的 Worker 替换使用预配置可信 `worker.origin` 返回的新会话身份和原 SDK 摘要。集成环境由本轮拥有的两个真实进程依次使用该入口；产品通过持久运行门和授权隔离旧提交，进程不可达、出现新会话或发现旧目录仍存在均不能作为旧资源已释放的证据。

- `POST /{requestId}/sample-recovery/{recoveryId}` 用原启动调用方及 `{"expectedGateRevision":"2"}` 形式固定原门代次。接纳后原门为 `RECOVERING`，旧归属撤销，重新核对的 R 保留，未确认帧归档，已接管输入和包用途保留。相同请求可重查，修改期望代次返回冲突。缺确认帧、前缀不符或必要输入缺失会阻止接管。
- `GET .../sample-recovery/{recoveryId}` 查原决定。`POST .../sample-recovery/{recoveryId}/advance` 查询或重试同一候选准备命令。通过被动就绪和材料核对后授予新副本、ownerEpoch、许可和分支。原门为 `RUNNING` 时恢复准入。原门为 `DRAINING` 时恢复排空，用原终止身份和切点结算已接管输入，来源准入仍关闭。原门为 `PAUSING` 或 `PAUSED` 时恢复同一暂停阶段，沿用原 `pauseId`、接管与已发边界。固定 RunSpec、runId、runScope、业务 Unit 和隔离捕获身份沿用原值。
- 恢复核对来源游标、可靠投递、Lane 与 UnitInbox 的序号和入箱代次。缺失或不一致时分别返回 `SAMPLE_RECOVERY_INPUT_CURSOR_MISSING` 或 `SAMPLE_RECOVERY_INPUT_CURSOR_CHANGED`。发布新授权前按冻结快照核对完整旧归属及其预期撤权修订，缺少证明时返回 `SAMPLE_RECOVERY_REVOCATION_PROOF_MISSING`。可信包服务明确拒绝原包读取时，Worker 返回 `WORKER_PACKAGE_NOT_AVAILABLE`，保持同一候选命令可继续查询。网络超时仍按结果未知处理。围栏后的这些阻塞保留原决定、RUN 引用和状态前沿，补齐原材料后续办原请求。
- 门为 `RECOVERING` 且候选会话失效时，部署方先让可信入口指向新的会话，再由原授权调用方提交新 `recoveryId` 和当前的门代次。同一事务将前一候选记为 `SUPERSEDED`，保留其命令和原归档，关闭门代次加一。新候选继续使用原 RunSpec、R、来源和暂停或终止切点。旧候选的成功回执即使迟到也只读出历史结果。`SUPERSEDED` 不作为其进程目录、句柄或连接已释放的证据。
- 新分支上的 `POST .../positions/{position}/confirm` 提供 `X-Gewu-Expected-Work-Digest`，值来自当前提交帧的 `workDigest`。旧分支回执与遗漏摘要的确认请求不会推进新 R。已确认旧前缀继续可查；待捕获结果可从有效旧帧执行原幂等捕获。新处理保留被归档轮次的原输入和观测时间。

终止接口在接管期间返回原决定及 `gateMode=RECOVERING`，保持切点和包用途，等待替代 Worker 就绪。新版控制制品部署前应用 `V015__task_sample_recovery_candidate.sql`，保留 V010 的记录、原快照、主键和索引。新旧制品切换前先结算在途候选接替，旧制品无法推进这种接管。当前接管覆盖有限样本、可达的 MySQL/MinIO 和同库捕获，多 Worker 并行恢复留待后续。真实分键回归用 `-Dwp06.takeover=true` 验证未确认尾部重放。追加 `-Dwp07.drainTakeover=true` 验证 STOP 排空期间接管，或用 `-Dwp06.confirmedTail=true` 验证已确认待捕获尾部的继承。在 `-Dwp07.pauseTakeover=PAUSING` 的用例上追加 `-Dwp06.candidateRetarget=true`，验证候选实际就绪后失效、旧就绪回执迟到和第三进程接管。

分键正常门用例可追加 `-Dwp06.materialFaults=true`，验证入口游标缺失或改变、精确取包不可用、撤权修订缺失。故障注入仅作用于本轮独立运行的 MySQL 证据和取包代理，使用真实 Worker 和包服务，保持底层 MinIO 对象及包用途。

### Kafka 来源与时间入箱

Worker 独立原始备份使用 `gewu.raw-backup`，默认关闭，不依赖控制服务的运行开关。先阅读[原文表 DDL、独立组授权和恢复步骤](../docs/raw-backup/README.md)，按来源配置[仓库外凭据](raw-backup-credentials.properties.example)。备份组没有正式运行的位点或交付权限。

仅需配置来源、预览原始设备报文和登记采集点时，按[采集目录配置](../docs/acquisition/README.md)启用 `gewu.acquisition.enabled`。资产模块使用[独立数据库配置](acquisition-database.properties.example)和资产库迁移。预览不要求开启正式消费。

控制库先应用 V040 并启用时间执行。持续 Kafka 来源还需应用 V041。Nacos 中的 control-service 配置可开启 `gewu.kafka-source.enabled`。配置受控的 broker、Topic、空间、原启动请求、RunSpec 指纹和每个分区的初始 offset。对持续时间 profile 同时启用分段保管策略。有限 profile 按计划或显式分析范围处理 INPUT_END。

升级 control-service 前先应用 V043。该加法迁移为持续输入记录段末摘要，无须回填已有运行。回收时，如果所选段末已有持久摘要，只核查待释放的来源前缀。旧段缺少摘要时继续核查完整保留链，恢复时仍核查所有未释放的来源材料。恢复确认和目标确认条件照常执行。

持续 Kafka 来源可配置 `gewu.kafka-source.max-source-keys`，范围 1～10000，默认 128。首次登记固定本运行累计接管过的不同设备键上限，已有登记沿用原值。达到上限时，已有键仍可在其他额度允许的情况下继续接管。分区遇到超额的新键时停在其原生位点，已接管责任可以继续结算。来源段回收释放的是位置额度，累计键额度保持原值。这个配置描述数据保管上限，实际端到端容量单独测量。

`gewu.kafka-source.data-batch-size` 默认 1，可配置 2～8。启用前升级 control-service 和 worker-service。当前批量路径适用于单 Lane 点时间执行及同一初始 Worker，会在重复 Unit、控制信封和需要特殊处置的位置前收住批次。批内按原 Lane 顺序执行，每条仍单独提交、恢复确认和捕获。批回执缺失或请求超限时，控制面重新核对原队首并按单条推进。

`gewu.kafka-source.auto-compact-input` 默认关闭，适用于显式启用的持续 Kafka 来源。运行门开放且位置额度拒绝后，接入线程等待 500 毫秒再尝试回收，期间执行和交付线程继续推进。每次最多回收一个 Lane 的四个连续完整段。回收需要可证明的恢复基点，使用外部目标时还须完成所有已捕获效果的持久确认。捕获结果、回执、源键和 Kafka 位点都继续保留。若所有 Lane 的可结算前缀都短于一段，位置额度无法自动释放。部署时结合活跃 Lane 和段长设置额度。

`gewu.kafka-source.auto-release-delivered-results` 默认关闭。启用后只在持续 Kafka 运行有外部回执目标且捕获满额时释放旧结果。控制面需要已经持久化的恢复基点和与捕获逐条匹配的目标确认。确认未知或基点不可用时继续等待，原待发责任保留。释放后工作台只可读取尚保留的结果明细，累计捕获和目标确认计数可继续核对，已交付正文从目标侧查询。平台捕获模式继续由显式运维操作释放。单帧效果数仍须在捕获额度内。

启用时间结果外部交付前，控制库应用 V023，并在容量联验和生产部署前应用 V042 的队首索引。V042 是加法迁移，原队列状态和入队序号可直接保留。缺少索引时队首查询仍可按原顺序执行，但会继续扫描已确认的历史前缀。索引表达式已在本机 MySQL 8.0.46 验证，部署时按实际 MySQL 补丁版本核对 DDL 和查询计划。

调用者使用有权操作该运行的凭据。主机以 `CONTROL_KAFKA_SOURCE_CREDENTIALS_FILE` 提供仓库外凭据文件，格式见 [Kafka 凭据模板](kafka-source-credentials.properties.example)。启用后控制服务在 PREPARING 门下登记来源，在 RUNNING 门下消费。Kafka 采用 `read_committed`，关闭自动位点提交。实际位点在持久接纳后提交，异常不越过原位置。

测试消息使用 UTF-8 JSON 对象，字段为 `kind`、`watermark` 和 `eventPayload`。DATA 使用已有事件契约的规范 JSON 文本。WATERMARK 使用毫秒对齐的时间值，INPUT_IDLE、INPUT_RESUME、INPUT_END 沿用时间入箱控制语义。当前一个控制服务实例通过本配置管理一项明确绑定的来源运行。诊断和确认边界见 [WP17 实施记录](../../docs/implementation/S7首期综合验收与运行保障.md)。

### 指定有状态阶段扩容与局部迁移

- 控制库先应用 V037～V039。由 Nacos 的 control-service 配置显式开启 `gewu.stage-placement.enabled`，并通过 `gewu.stage-placement.worker-origins` 登记允许作为迁移目标的 Worker 标识和受控根地址。各 Worker 使用独立的标识、端口、会话和私有目录。固定会话命令沿登记地址寻址，并逐次核对会话凭据。
- 指定阶段副本就绪后，仍由原 Worker 处理已归属的设备或机组。显式提交 Unit 迁移请求，先预复制，再执行最终切换。请求超时按原操作标识查询并续接。缩容先排空，迁出已归属 Unit 后关闭副本。
- 本能力默认关闭。运行仍有阶段副本和迁移责任时保留该能力配置、目标寻址和引用，直到据实完成关闭。相关接口和受控验证证据见 [WP16 实施记录](../../docs/implementation/S6有状态阶段扩缩容与局部迁移实施.md)。

### 同一次运行的暂停与继续

`V011__task_sample_pause.sql` 增加暂停记录、代次和运行门约束。控制服务启动前完成迁移，控制与 Worker 配置沿用原有限样本环境。运行资源 `phase=PREPARED` 仍表示运行实例可用，实际暂停进度查 `unit-authority` 中的 `gate.mode` 和暂停接口。

- `POST /{requestId}/sample-pause/{pauseId}` 提交当前 `expectedGateRevision` 的十进制字符串。接纳后 `PAUSING` 停止新输入准入和新轮次。响应中的 `acceptedPosition` 是已经可靠接管的边界，`issuedPosition` 是暂停前已经开始处理的边界，`confirmedPosition` 及 `confirmedPrefix` 描述恢复确认。相同 `pauseId` 和代次可重试，改变代次返回冲突。
- `GET .../sample-pause/{pauseId}` 读取原操作。`POST .../advance` 每次最多结算一个已开始的轮次，结果未知时按同一轮次查询或重试，恢复前沿覆盖全部已开始轮次后进入 `PAUSED`。暂停期间已确认的输出可以继续通过捕获接口交付。已接管但未处理的输入保留在原入箱。
- `POST .../resume` 复核当前授权的 Worker 会话、准备命令、拓扑和已确认前缀。未发生接管时沿用原会话、授权和算子实例。发生接管后复用新 Worker 的有效授权与实例，原入箱待处理数据仍须等本次显式继续。`RESUMED` 是该次暂停操作的历史结果，迟到的重试不会打开下一次暂停的运行门。
- `STOP` 可从 `PAUSING` 或 `PAUSED` 进入正常排空，原暂停记录为 `SUPERSEDED`。停止要结算全部已经接管的位置。自然结束仍从 `RUNNING` 发起。暂停继续和停止后跨运行的 `RESUME` 分别验收。

暂停期间 Worker 失联时可使用同一运行的接管接口。原 `PAUSING` 接管后，只能重放原已发边界内有归档证明的未确认轮次。归档缺失或暂停证明改变时拒绝授予新执行权。原 `PAUSED` 接管后维持冻结，既有确认前缀可继续捕获。旧门代次和旧帧不能推进新分支。此变更沿用 V010/V011 的表与既有回执结构，接管快照增加可选的原暂停记录。旧制品无法处理该类在途接管，回退前须结算在途暂停接管及其暂停操作。

真实分键回归使用 `-Dwp03.worker=true -Dwp05.state=true -Dwp07.pause=true`。追加 `-Dwp07.stopWhilePausing=true` 验证 STOP 接替暂停时仍排空接管边界以内的未发轮次。暂停故障用例使用 `-Dwp03.worker=true -Dwp05.state=true -Dwp06.takeover=true -Dwp07.pauseTakeover=PAUSING` 或 `PAUSED`，分别验证排完原已发轮次后再冻结，以及直接继承冻结。该暂停接管 profile 验证受控有限样本和同库捕获。

### 停止检查点与恢复包引用

包服务先应用 `V019__package_recovery_references.sql`，控制服务应用 `V012__task_sample_stop_checkpoint.sql`，再启用新版停止流程。现有 `PACKAGE_RUN_REFERENCES_ENABLED` 开关同时控制内部恢复接口。切换前用原制品结算已进入 `STOPPING` 的旧操作，尤其是已经部分释放 RUN 用途的操作。旧版本已经停止的运行只保留已有结果，查询检查点返回 `SAMPLE_CHECKPOINT_NOT_FOUND`。

STOP 排空后，控制面在原运行事务内固定检查点、完整来源清单、接管位置、恢复确认前缀、每键状态头、当时的 Unit 归属与 SDK 摘要，并撤销计算授权。旧 RUN 用途保留，直到精确绑定的所有 RECOVERY 用途得到证明。包服务从仍有效的父 RUN 派生恢复引用，即使目录已等待移除也有连续材料保护。恢复用途独立计入移除排空，包样例运行的取材接口依然要求有效 RUN。

- `GET /{requestId}/sample-checkpoint` 查询历史停止检查点和每包保护状态。`PREPARING` 可包含远端已写入而回执未知的引用。STOP 续办只查询或重试原引用身份。检查点 `READY` 证明材料已保护，运行是否 `STOPPED` 仍由终止接口证明。
- `POST /{requestId}/sample-checkpoint/discard` 只处理已 `STOPPED` 的运行。按原身份续办从 `DISCARDING` 到 `DISCARDED`，释放 RECOVERY 用途，保留原结果和检查点履历。该接口会放弃使用本检查点跨运行续跑的资格，操作完成后不自动重新申请旧用途。

### 停止后显式启动模式

控制服务和包服务分别应用 `V013__task_sample_resume_claim.sql`、`V020__package_run_recovery_origin.sql` 后切换制品。已就绪的 V012 检查点可继续使用。回退旧制品前结算新版续跑声明与运行门，旧控制制品不识别尚有效的声明。接口前缀为 `/api/control/spaces/{space}/sample-starts`。

- `POST /{requestId}/resume` 请求体包含新的 `requestId`、原 `checkpointId` 和原 `runSpecFingerprint`。查询新请求后，依次调用其 `/prepare`、`/worker-preparation`、`/unit-authority`、`/sample-execution/activate`。续跑自动带入原样本清单和来源进度。`PREPARING` 表示接纳，`RUNNING` 表示原状态投影经核验且新执行门已打开。
- `POST /fresh` 接收同首次启动的任务、图修订和有效计划指纹。新范围需要提交选定的输入清单。任务已经停止或完成后，无模式的新请求返回 `START_MODE_REQUIRED`。
- 续跑准备期保留原 RECOVERY 用途；准备期取消须先结算新的运行用途，检查点才能接受另一声明。已打开后续运行的检查点仍可显示 `READY`，表示材料用途有效。再次申请续跑会返回 `SAMPLE_RESUME_CHECKPOINT_ALREADY_USED`。原检查点可单独放弃，新的 RUN 引用继续保护精确包代次。这里的续跑材料限于同库有界样本、确认状态和原样本捕获回执。

### 受控外部交付和 DeliveryPending

新版控制服务启动前显式应用 `V014__task_sample_delivery.sql`。现有 `sample-out` 配置继续用于同库捕获。外部交付默认关闭。对确实支持效果原子登记及确定查询的受控目标，部署方可启用 `CONTROL_SAMPLE_DELIVERY_ENABLED`，并在仓库外运行配置设置 `delivery.origin`、`delivery.target-id` 和独立 `delivery.token`。有效计划须明确选用 `sample-receipt-out`，并在控制面样本准入表的 `captureSinks` 中准入该 profile 及精确连接器描述摘要。固定目标范围与 RunSpec 一同在启用样本时持久绑定。更改目标地址或身份会阻止旧效果派发，轮换凭据可沿原绑定查询。

受控目标契约使用 `PUT /effects/{effectId}` 和 `GET /effects/{effectId}`。PUT 请求体是原事件 JSON，附带 `X-Gewu-Target-Id`、`X-Gewu-Effect-Digest`、`X-Gewu-Attempt-Id` 以及独立 Bearer。目标须原子登记 effectId 和效果，拒绝相同键不同载荷，并用成功 JSON 返回 `targetId`、`effectId`、`payloadDigest`、`receiptId`。查询确认为不存在时返回 HTTP 404 和匹配的 `targetId`、`effectId`、`status: ABSENT`。目标去重记录的保留须覆盖平台重放期。

- `GET /{requestId}/sample-delivery` 查待交付数量和最早待交付效果。GET 追加 `/{effectId}` 可查 `PENDING`、`UNKNOWN`、`ACKNOWLEDGED` 及尝试和目标回执身份。
- 运行门允许时，具备启动权限的控制面调用方可 POST `/{requestId}/sample-delivery/{effectId}/advance`。只有捕获后实际持久的最早待交付效果才可获取新尝试。状态 `UNKNOWN` 时先查询目标。HTTP 202 表示保留责任，200 表示已保存目标确认。Worker 不调用目标。
- 主动 STOP 接纳后关闭新派发，排空仍结算已接管输入。停止报告同时给出 `STOPPED`、`deliveryPending` 和 `pendingDeliveries`。需要接续时显式 POST 同一效果的 `/reconcile`，继续使用原绑定和效果身份。已经接纳的在途回执只更新交付确认。自然 END 等待外部确认再完成。
- 停止后的交付、包用途释放和检查点放弃分别结算。原范围续跑激活后共享原目标绑定及待交付记录，旧 STOP 仅查询和接续本次切点。FRESH 使用独立范围。当前路径是受控样本单目标协议，独立验收目标验证进程重启后的原子效果和查询。生产网关、设备动作和通用外部连接器仍分别验收。
- 真实自然 END 用例使用 `-Dwp03.worker=true -Dwp07.delivery=true -Dwp04.termination=END`，检查单 Lane 终结后继续等候全部外部确认。跨运行用例使用 `-Dwp03.worker=true -Dwp05.state=true -Dwp07.checkpoint=true -Dwp07.resume=true -Dwp07.delivery=true`，检查停止后待交付、续跑与旧回执并发查询、FRESH 隔离。
- `GraphPlanningApplicationsIT` 的两组外部交付故障验收都启用 `-Dwp03.worker=true -Dwp07.delivery=true -Dwp06.diagnostics=true`。追加 `-Dwp05.state=true -Dwp06.takeover=true -Dwp06.confirmedTail=true` 验证 MySQL 已持久确认随 Worker 接管保留。单独追加 `-Dwp06.deliveryUnqueryable=true` 使用无查询、无去重的反例目标，验证结果未知、STOP 和检查点放弃后仍保留投递责任。该反例仅由验收夹具启用。
- 四服务联验在本次证据目录写入各启动 JAR 的 `*-artifact.sha256`。同一用例重启服务时，启动前须比对原摘要。跨用例的 WP08 验收另需对照统一的候选制品清单。
- 输入缺口与出站围栏验收在 `GraphPlanningApplicationsIT` 追加 `-Dwp03.worker=true -Dwp07.delivery=true -Dwp08.ingressGap=true`。单 Lane 使用 c1/c2/c3，检查第 3 条越过第 2 条被拒，控制面重启后可查询原接管回执，每条帧确认前无新出站效果。追加 `-Dwp05.state=true -Dwp06.takeover=true` 使用 E-STAT 分键样本，检查缺口修复后路由保持、Worker 接管后原接管回执仍可查，以及独立目标按原效果身份确认。上述参数只作用于验收夹具。
- 控制面提交后丢失响应的测试增加 `-Dwp08.commitReceiptLoss=true`。单 Lane 的材料取回组合同时启用输入缺口、独立交付目标及 `-Dwp06.takeover=true -Dwp08.sourceMaterialRecovery=true`，先撤下旧 Worker 工作目录再核对持久化输入。分键被动接管组合启用 `-Dwp05.state=true -Dwp06.takeover=true -Dwp06.confirmedTail=true -Dwp07.delivery=true`，以已确认的第 4 条为接管边界。这些开关只供真实联验使用。
- `WorkerCleanupApplicationsIT` 启动正式 Worker，在本机回环提供样本包材料，验证插件关闭失败和目录残留时保留原关闭命令。运行引用的真实联验使用 `GraphPlanningApplicationsIT`，在原单 Lane END 参数 `-Dwp03.worker=true -Dwp04.termination=END` 上追加 `-Dwp08.partialCleanup=true`，以实际工作目录残留触发失败，检查控制面重启前后引用保持及实际释放。该开关只用于夹具。

Worker 使用独立 Java 17 制品和默认端口 8084。通过 `WORKER_PREPARATION_ENABLED` 和 `WORKER_PREPARATION_FILE` 显式启用，使用隔离测试身份 profile `t02-isolated-test`。参照 `worker-preparation.properties.example` 提供配置。Worker 取包服务的同空间 `RUN_MATERIAL_READ` 权限，按本机实际加载的契约、SDK 与验证尝试核对字节。配置独立私有目录及与控制面一致的已准入样本能力。控制面与 Worker 之间的访问使用专用凭据。

### 隔离调试工作台

在已有运行准备、Worker 执行及图规划配置上，工作台数据库按顺序应用 V004、V005、V006，控制服务数据库应用 V035、V036。V006 将迁移前的会话视为可能已派发，防止尚有执行责任的旧会话因本地超时被清理。

| 设置位置 | 部署要求 |
|---|---|
| Nacos 的 workbench-service | `gewu.debug-sessions.enabled=true`，发现名 `control-service-id=control-service`。本机验收可改用固定的 `control-origin`，两种寻址方式择一。其余默认值为每空间 32 个活动会话、未派发会话 3600 秒有效、内部查询超时 30000 毫秒。 |
| Nacos 的 control-service | `gewu.debug-run.enabled=true`。物理生存期 `session-ttl-millis` 默认 3600000，相同部署域使用稳定的 `retirement-group`；样本中的业务时钟单独推进。 |
| 仓库外凭据 | 工作台的 `WORKBENCH_DEBUG_SERVICE_TOKEN` 与控制端的 `GEWU_DEBUG_RUN_SERVICE_TOKEN` 提供同一个专用委托凭据。控制端回调工作台读取冻结计划使用既有运行准备内部凭据。两类凭据分别管理。 |
| 账户权限 | 组织空间内按账户核验 READ 与 DEBUG_RUN。读取固定输入和报告还需要 SAMPLE_RESULT_READ；正式启动按既有 RUN_START 独立授权。 |

先打开图的已保存修订和契约报告，再创建调试会话。会话保留固定输入和调试计划，控制服务只在独立范围内运行；关闭浏览器后可按原请求查回。空间额度不足时先依据权威状态核对释放情况。使用 `platform/build-support/verify-debug-workbench.ps1` 可以在专用测试库、桶前缀和本机代理上分别复跑模板、严格异步和单节点用例。

`OPERATORS_PREPARED` 表示当前会话持有业务算子实例。后续连接器、Unit 和执行门使用各自的就绪证据。会话更换时保留原命令及包保护，旧会话的资源结算需独立的退出证明。验收选项 `-Dwp03.worker=true` 在上述真实配置下启动四个独立制品。


## 机组均温计划准入

[预览与准入复跑](../docs/point-admission/README.md)使用现有图保存、包规划、运行准备、资产目录及固定 Worker 会话。按环境替换 [四节点规划清单](graph-temperature-profile.json.example) 的空间、来源、快照、包摘要和连接器描述摘要，审批后交给工作台已有的 `gewu.graph-workbench.profile-file`。样例的连接器摘要仅用于离线测试。包服务需启用图引用和运行引用，操作身份需具有图规划、资产读取及启动权限。控制服务 `request.timeout-millis` 要覆盖工作台整图重查，默认 10000 毫秒，冷启动可在受控运行文件中按实际预算设置为 60000 毫秒。代理与客户端超时也应留足余量。

下列非敏感配置由各服务 Nacos 下发，三个新增授权或能力项均默认为空。未完成授权时无法通过均温启动检查。

| 服务 | 配置项 | 内容 |
| --- | --- | --- |
| 工作台 | gewu.graph-workbench.asset-service-id | 启用资产复核时指定 control-service |
| 工作台 | gewu.graph-workbench.result-target-grants | 逗号分隔的空间/目标/绑定修订，如 `plant-a/A/7`，仅授予对应空间中通过规划授权的输出 |
| 控制 | gewu.run-start.point-worker-grant | 单个固定宿主的空间/Worker 标识/已审批 SDK 摘要，摘要带 sha256 前缀，需与当前 Worker 实测值完全相同 |
| Worker | gewu.worker-preparation.point-capabilities | 逗号分隔的已验证能力，关联包要求 `KEYED_STATE_V1`，只声明已部署并符合计划要求的能力 |

启动前启用 `gewu.assets.enabled`、`gewu.run-start.worker-enabled` 和 `gewu.worker-preparation.enabled`。固定会话继续使用受控 `worker.origin` 和内部凭据，内部证据接口不代理到公网。更改授权后确认对应服务配置已生效，再按原修订复查。检查通过不授予目标调用凭据。

### 单机均温发布与启停

**通用采样规则的发布和启动**。在隔离环境停写备份后，控制库顺序升级至 V045，资产库升级至 V009。Nacos 显式配置 `gewu.run-start.point-execution-owner=worker` 和 `gewu.run-start.point-lifecycle-enabled=true` 才启用[采样准入](../docs/sampling/admission/README.md)。需要运行控制、资产、工作台运行准备、固定 Worker 准备及相应的包、快照和输出授权。关闭生命周期不清除决定，回退前须先停止实例、核对待结算命令和持有引用，保留新表。不能跨宿主续接旧日志。

**正式采样分区与换版**。控制服务从 Nacos 读取 `gewu.run-start.sampling-partitions`，每阶段默认 1，范围 1～128。仅在启动新实例时固定。原实例和未写此字段的历史记录保持原分区数，暂停恢复不重分桶。使用多分区前同步升级控制、Worker 及工作台，为每个阶段的每个逻辑分区独立绑定日志并登记许可。缺少任一日志或候选容量时不切换。回退服务二进制前须停止新实例并保留原日志、控制头与未结责任，旧服务不能直接读取新增的控制头格式。见[交接与联调](../docs/sampling/transfer/README.md)。

**升级前确认均温执行归属**。控制服务从 Nacos 读取 `gewu.run-start.point-execution-owner`，默认 `worker`。缺失、未知值和 Worker 不可用均不会启动旧会话、驱动或命令入口。此键不签发 Worker 许可。沿用旧单机部署须在升级前显式设为 `control`，同时保留 `gewu.run-start.point-lifecycle-enabled=true`（默认 `false`）。切换前先停领、核清原提交与回执、停止所有旧实例并隔离原授权，修改配置后重启验证。禁止热切换、自动回落或将旧单帧日志当作新分区日志续跑。

在隔离联调环境启用旧单机模式前，先对控制库按序执行到 [V044](../control-service/src/main/resources/db/migration/V044__point_rule_lifecycle.sql)，确认包服务的运行引用、工作台的运行准备和上述均温准入依赖可用。使用已配置的 `gewu.kafka-source.bootstrap-servers`、`topic`、`space-id` 与 `credentials-file`，资产和 Kafka 必须同空间。指定的单个主题从位置 0 读取，须保留本轮所需输入。当前仅支持单个控制实例驱动，禁止多个副本共同接管同一控制库。

控制服务在启用均温生命周期时从 Nacos 读取可选项 `gewu.run-start.point-batch-size`，默认 16，允许 1～32，越界拒绝启动，重启生效。每轮每个 Kafka 分区取数仍受单批 128 KiB 限制。同一配置限制每个交付任务连续处理的笔数。取数与交付独立调度，每笔单独授权、预留和确认。同一规则同一目标跨版本串行。回执未知后同一进程至少间隔一秒查证原尝试。

下列控制服务 Nacos 配置均可选，重启生效，越界拒绝启动。已有配置无需迁移。启用均温生命周期且绑定目标时生效，升级时请核对下游并发容量。

| 配置 | 默认值 | 范围 | 用途 |
| --- | ---: | --- | --- |
| `gewu.run-start.point-delivery-concurrency` | 4 | 1～32 | 单实例交付线程数，也是同时在途的目标请求上限。设为 1 时跨键也串行 |
| `gewu.run-start.point-delivery-queue-capacity` | 32 | 1～1024 | 最多排队的规则与目标组合数。满载后下一轮从未入队的键继续 |
| `gewu.run-start.point-delivery-backlog-limit` | 128 | 32～65536 | 每规则每目标跨段未结清笔数上限，含未知和挂起。任一目标余量不足一批时暂停该规则取数，交付继续。已有超限日志保留至结清 |

见[交付调度对照](../docs/point-load/scheduling/README.md)及[历史回执故障实测](../docs/point-load/README.md)。

浏览器沿用工作台同源 `/api/control/` 路由。发布与启动分别确认，等待超时按原请求查询。控制进程重启丢弃用户委托，原运行暂停，需重新授权并显式恢复。该入口提交分区帧及逐目标交付责任，默认不启用外部目标发送。详见[运行边界与复跑](../docs/point-lifecycle/README.md)。

### 单机均温换版和固定回执目标

沿用上述单机生命周期及 V044。控制服务从 Nacos 读取以下两项。服务启动时装配，不在运行中把同一修订改指另一个地址。

- `gewu.run-start.point-targets` 默认空，只登记交付责任。做双端交接前，按 `标识/绑定修订/源站` 配置，例如 `A/7/http://127.0.0.1:18081,B/1/http://127.0.0.1:18082`。地址只用于说明格式。启用后，启动和交接的全部目标必须命中配置。工作台 Nacos 的 `gewu.graph-workbench.result-target-grants` 也须分别授权空间、目标、修订，编译配置须获原包精确批准。
- `gewu.run-start.point-transfer-wait-millis` 默认 30000，范围 100 至 240000 毫秒。覆盖准备和争用控制行的时间。到期不能强行激活，浏览器超时只查原请求。

每个目标的令牌在仓库外 `gewu.run-start.runtime-file` 指向的普通 Properties 文件中按 `point.target.<标识>.<修订>.token` 提供。无默认值，直接填写原始令牌，不解析 Spring 占位符。启用前核实原有积压责任，保留原目标、原绑定与查证地址。改变接收端时另发绑定修订。独占环境的复跑步骤见[均温交接](../docs/point-transfer/README.md)。

## 正式画布的结果输出目标

在算子目录上架 `gewu-result-output` 1.0.0（`gewu.result.publish`）。在工作台服务的 Nacos 配置中设置
`gewu.graph-workbench.output-targets`，值为一个 **JSON 数组字符串**，默认 `[]`。以下仅演示格式，实际部署请按空间授权，不要直接导入示例。

```yaml
gewu:
  graph-workbench:
    output-targets: >-
      [{"spaceId":"plant-a","objectId":"P001","id":"receipt","kind":"HTTP","bindingRevision":"9","fields":{"dp":{"type":"DECIMAL:8:2","unit":"MPa"}}},
       {"spaceId":"plant-a","objectId":"P001","id":"pressurePoint","kind":"POINT","bindingRevision":"2","fields":{"delta":{"type":"DECIMAL:8:2","unit":"MPa"}}}]
```

- `spaceId` 对应工作空间，`objectId` 须匹配上游业务对象键，`id` 在空间内唯一。目标、对象、字段或权限变化时更新 `bindingRevision`，不要复用旧修订。删除授权后重新预览。这里不配置地址、令牌和连接凭据。
- 多泵共用一个目标时，可选填 `"memberIds":["P101","P102"]`。此时 `objectId` 用于在表单中选组，仅清单内的资产可逐项输出，组本身不额外获权。缺省保持原单对象语义。清单必须包含 1 至 1000 个不同的资产 ID。POINT 清单须与 `pointScope.members` 的资产一致，实际写权仍取决于发布决定。变更成员需升绑定修订并重新编译。见[两泵样本](../docs/sampling/release/targets.json)。
- 使用清单前先升级工作台、Worker 和结果算子包，按新摘要重新校验和授权。保留原版包供旧运行使用。采样运行的 `ruleVersion` 须与分区版本一致，例如保存修订 1 使用 `V1`。未升级的单对象算子无法处理组成员。
- `fields` 是目标必填字段。按上游实际类型填写，例如浮点数用 `FLOAT64`，定点数用 `DECIMAL:8:2`。虚拟点只允许一个标量。HTTP 集合目标需要 `MEMBERS` 类型和按列名升序的 `columns`（每列包含 `name` 与 `type`），并设置 `acceptsMembers: true`、`maxMembers`、`maxBytes` 和 `minIntervalMillis`。
- 在规则编排中将上游输出接到 `result`，点击结果节点的“配置”，选择对象、填写规则版本、选择授权目标，核对字段和策略，点击“应用到草稿”后保存。每个目标使用一个节点。同一结果流可按上游连接上限分发。规则版本由业务指定，与编辑器草稿修订、目标绑定修订分别维护。
- 工作台通过 `GET /api/workbench/spaces/{space}/output-targets` 返回当前空间可见的目标声明。规划时由服务端重新查验目标和修订，实际包校验类型及单位。旧均温包 `gewu.result.output` 继续读取 `result-target-grants`。新目录只供编辑及规划，不代替执行计划准入、建点、HTTP 发送或回执确认。

### 虚拟点的写入范围

沿用工作台服务 Nacos 的 `gewu.graph-workbench.output-targets`，默认空数组。旧目标仍可编辑和预览。需要实际点预检时，在对应 POINT 项中声明 `pointScope`，使用资产目录支持的单值类型和单位。缺少范围时无法放行该点的预检。以下是单泵入口触发、出口参与计算的声明示例。

```json
{
  "spaceId":"plant","objectId":"P101","id":"point","bindingRevision":"7","kind":"POINT",
  "fields":{"value":{"type":"FLOAT64","unit":"MPa"}},
  "pointScope":{"pointCode":"dp","members":[{
    "assetId":"P101","businessPointId":"P101.dp",
    "inputs":[
      {"kind":"TRIGGER","role":"inlet","point":{"assetId":"P101","businessPointId":"P101.inlet"}},
      {"kind":"VALUE","role":"outlet","point":{"assetId":"P101","businessPointId":"P101.outlet"}}
    ]
  }]}
}
```

配置来自已批准的对象和影响关系。每个目标最多 1000 个对象，按实际点选择 VALUE、TRIGGER、STATE、MEMBER、VALIDITY 或 REQUIRED。调整范围或触发语义后推进绑定修订，并重新预览和保存。范围参与冻结摘要，资产目录的扩展许可、占用状态和修订仍需在线复核。缺点只在允许扩展的实例上预览。部署前先完成[资产库升级与验证](../docs/point-impact/README.md)。
