# WP01-T06 预览责任与当前接口

状态：整段审查修复中。T06-A/B、Vue 页面、T07 桥接与真实 B2 已有测试证据；Nginx 尚未实测，审查修复后仍需最终回归。K5a/K5b 依据用户于 2026-11-26 的确认，不扩展为生产认证或不可信插件准入。

## 1. 所有权与身份

包服务拥有目录、原材料、预览授权、读取用途和关闭门；工作台只写自身 `wp01_t06_workbench_session/audit`。数据库账号目前仍是获授权的平台测试账号，没有声称数据库账户层的服务隔离已完成。

工作台通过包服务的内部授权投影验证当前测试用户及服务主体；请求体中的 actor、tenant、org 等不被用来建立权限。空间沿用一组织一空间，不在工作台复制派生规则。组织内目录按账户权限共享，而预览会话属于创建账户和持有服务；其他账户不能接管该会话。

工作台 caller requestId 保留原请求身份；下游包授权的 requestId 使用稳定 sessionId。session、grant、pageInstance、临时 node 身份先在工作台事务中接纳，再调用包服务。未获得回复时不换新身份。没有 graphId、没有规则持久修订，也不保存配置草稿。

## 2. 工作台接口

全部路径前缀为 `/api/workbench/spaces/{space}`。用户 Bearer 由宿主请求传入内存；工作台服务凭据只从仓库外读取，不接收浏览器自报的服务身份。

| 方法与路径 | 输入 | 成功含义 |
|---|---|---|
| POST `/preview-sessions` | requestId、packageDigest、expectedGeneration，均为字符串 | 接纳原会话并尝试获取精确目录代次的预览授权；200 可预览，202 仍准备/关闭中 |
| GET `/preview-session-requests/{requestId}` | 原工作台请求身份 | 查询自己的原会话；PREPARING 时只查下游原责任，不隐式创建新授权 |
| GET `/preview-sessions/{sessionId}` | 原会话 | 查询并核对当前包授权；到期会记录关闭意图 |
| POST `/preview-sessions/{sessionId}/prepare` | 原会话 | 显式接续 PREPARING 的同一授权请求 |
| POST `/preview-sessions/{sessionId}/close` | 原会话 | 持久接纳关闭意图；202 CLOSING 不等于包引用已释放，200 CLOSED 才表示已取得关闭证明 |

请求体拒绝未知字段、重复字段和不合法类型，最多 64 KiB；不接受 query 参数。目录代次内部限定非负 long，线格式使用无前导零十进制字符串；未改变公共 Revision 的通用范围。

响应包含 sessionId/requestId/spaceId/pageInstanceId/nodeId/packageDigest、catalogGeneration、deadlineMillis、sessionRevision、phase、readOnly、contextKind、persistedGraphRevision、resourceAccess、resourceBase、pendingCode、closeReason。代次、截止时间及修订均为字符串。`contextKind=PACKAGE_PREVIEW`、`persistedGraphRevision=null`；sessionRevision 是服务端生命周期修订，不是页面 editRevision/contextRevision。

只有 ACTIVE 且本次包服务确认 READY，才返回 resourceBase；未知结果或关闭中不返回凭据，并投影为只读。只读资格合并本地记录和当前包服务权限，不能用旧的可写记录覆盖新只读权限。resourceBase 是窄资源能力 URL，不是管理凭据或 MinIO 地址，禁止写入普通访问日志；响应 no-store/no-referrer/nosniff，记录的 toString 不包含该值。

接口拒绝用结构化 Diagnostic 返回；未知内部异常只给 `PREVIEW_RESULT_UNKNOWN`，不回显连接信息。5xx/请求超时后按原 requestId/sessionId 查询，不能直接解释为未接纳。HTTP 客户端不跟随重定向、不做隐式写重试，并限制响应大小和完整响应等待时间。

## 3. 持久关闭与故障责任

PREPARING → ACTIVE → CLOSING → CLOSED；PREPARING 可以直接关闭。每次状态变更与最小工作台审计同事务。CLOSING 行本身是持久关闭待办，调度线程和游标可丢失，不影响责任身份。

后台仅持工作台服务身份，扫描自己的关闭中/过期会话，先持久关闭再请求包服务闭门、撤权、释放。包服务确认 RELEASED 或持久闭门后的 CLOSED_BEFORE_OPEN，且无在途源材料读取，才记录 CLOSED。REVOKED/读取未结束或响应未知继续保留责任。用户凭据过期不要求保存用户 Bearer 才能释放服务自己持有的用途。

关闭与迟到 open 竞争由包服务关闭门裁决；晚到 READY 不得把工作台 CLOSING/CLOSED 改回 ACTIVE。慢调用跨过本地截止时间后不再返回可用凭据。TTL 仅限制新使用资格，不能证明源材料流或进程已结束。

包读取残留恢复只支持同宿主、未复制 workspace 且可证明原 PID/startInstant 已结束的场景；外宿主、存活或无法查证的读取保留。私钥不一致查询拒绝，不静默换发凭据；首批没有透明私钥轮换协议。

## 4. 显式装配

不自动建表；部署者先应用平台专用迁移。包服务 V010/V011，工作台独立 V001；版本号属于各自服务。

包服务启用 `gewu.t06.enabled=true`，同时要求已启用隔离身份 T02 与目录 T05。仓库外 `gewu.t06.runtime-file` 指定 resource.key-file（32 字节原始二进制）、resource.temp-directory、management.origin、plugin.origin；可选 preview.lifetime-seconds/resource.max-bytes/resource.concurrent-reads 是受界 profile。

工作台启用 `gewu.t06.workbench-enabled=true` 和 `t02-isolated-test` profile，指定仓库外 `gewu.t06.workbench-file`：

```properties
# 示意，路径由受控环境提供；不包含任何真实凭据。
connections.file=/private/platform/connections.properties
service.actor=verified-workbench-service
management.origin=http://management.example.test
plugin.origin=http://plugins.example.test
preview.lifetime-seconds=600
request.timeout-millis=5000
reconcile.delay-millis=1000
reconcile.batch=16
```

连接文件沿用 jdbc.url/username/password；`gewu.t02.proxy-file` 沿用 service-bearer 和固定/发现寻址设置。Nacos 覆盖仅作用于已声明的包服务寻址属性，不发布用户凭据、服务私密凭据、私钥或状态责任。配置在启动时绑定，不承诺热更新。

两个 origin 必须为不同的精确 HTTP(S) origin。当前资源服务直接核对 Host 和实际请求 scheme，不根据任意 Forwarded 头取得可信来源。后续 Nginx/TLS 终止配置必须验证该边界，不能只改配置字符串就宣称代理可用。

## 5. 当前证据与下一步

逐次红绿测试、真实事务记录、构建结果见仓库 `docs/implementation/WP01-T06-progress.md` 和 `platform/evidence/t06/`。HTTP MockMvc、协议服务夹具、Repository 重建、真实 JVM 退出、浏览器和 Nginx 是不同证据等级，不能互相代替。

直接双服务故障验证已在 33 定向构建中通过；V04 本机浏览器来源验证也已通过。Vue 宿主与完整受控桥接已在 83 的真实 B2 中通过，审查后回归另行记录。页面重载必须取得新页面实例/会话并使旧桥接失效，宿主内存暂存可以作为新页基线。服务重启查询原会话是责任恢复，不等于允许浏览器重载复用旧 pageInstanceId。本批配置暂存不得显示为规则保存，正式图保存仍属 WP02。

### 5.1 T06-B/V04 验收映射（只标子范围）

| 原编号＋独立后缀 | 实际检查与证据 | 未覆盖的父项 |
|---|---|---|
| A20-S12-01-WP01-02-T06-B01 | PreviewApplicationsIT 两次真实工作台强制退出；原会话与 CLOSING 接续；E03/E11/E12，apps-c8eec896…/facts.json 和 persistent-audit.json | T08 移除竞争、完整前端页面 |
| A02-S12-01-WP01-02-MS01-T06-B01 | PreviewSessionServiceTest：未知结果、关闭赢过迟到成功、慢调用越过期限；E01，32 日志工作台单元部分 | 浏览器重载/新配置防旧覆盖、网络中断下完整 B2 |
| A23-S12-02-WP01-01-T06-B01 | PreviewSessionExternalIT：真实 MySQL 最小审计回滚、期限、关闭证明要求；E03/E11，32 会话记录。仓储边界输入不充当外部释放 ACK | 审计投影恢复、所有操作类目 |
| A25-S12-01-WP01-01-MS01-T06-B01 | 授权投影与持有者校验、真实仓储跨范围拒绝、严格 HTTP 输入；E01/E03/E12 | 生产身份、数据库账号权限隔离 |
| A25-S12-01-WP01-02-T06-V04 | 本机真实 Chrome 跨主机来源、sandbox/CSP、Cookie/DOM/来源过滤和停止监听；E02/E12，37 日志与 browser/v04-facts.json | Nginx、真实安装包的浏览器 B2、完整 SDK 消息协议 |

这些后缀不替换或重编号原 A/E/V，不能据此把父项整体标记通过。完整 T06/T07 退出仍需要真实页面操作链、Nginx 范围明确后的对应验证、Nacos/B1 回归和整段审查。
# T06/T07 增量状态（2026-11-26）

Vue 最小宿主、内存桥接及 Schema 内部执行已加入工程。新增证据：`../evidence/t06/68-full-schema-external.log` 全量 verify 266 项通过；`70-ui-unit.log` 22 项；`71-ui-build.log` 类型/构建通过；`72-browser-final-increment.log` 两项真实 Chrome 场景通过。浏览器场景使用明确的协议夹具，不能当作 B2/Nginx 证明。

配置校验复用 T03 的受限 Schema 文档检查，通过受保护原包及实际 RESOURCE_READ 完成；合法、非法、重复 JSON 和关闭后拒绝已在真实 MySQL/MinIO 验证。HTTP、工作台转发与 UI 能力已接入，`83-full-b2-browser.log` 的真实 B2 已通过（本轮 Maven 273 项，零失败/错误/跳过）。默认值不会应用，format 仍为注解，校验超限不会报告通过。详细进度与原 A/E 映射延续 `../../docs/implementation/WP01-T06-progress.md`。

## T07 配置校验接口增量

| 调用方→提供方 | 路径 | 责任 |
|---|---|---|
| Vue→工作台 | `POST /api/workbench/spaces/{space}/preview-sessions/{session}/configuration-checks` | 已验证测试用户、持有会话、node/page/digest、ACTIVE/截止检查；返回前再次确认会话 |
| 工作台→包服务 | `POST /api/t07/spaces/{space}/previews/{grant}/configuration-checks` | 用户+持有服务双重认证、授权精确绑定、关闭门、材料引用与 Schema 事实 |

宿主请求字段为字符串：`requestId`、`pageInstanceId`、`nodeId`、`packageDigest`、`editRevision`、`contextRevision`、`configJson`。`configJson` 是已暂存配置的严格 JSON 文本，数值声明仍遵守既有公共值线格式；不从字段样本猜测类型。跨服务请求以真实 `sessionId` 替换 `nodeId`，包服务不负责解释节点身份。请求整体受 64 KiB HTTP 边界限制，内部配置额外受 64 KiB/10000 token 限制；JSON 转义占用整体额度，不承诺任意接近边界的配置都可传入。

返回精确关联字段，加 `configDigest`、`profile=wp01-preview-schema-1`、`status=VALID|INVALID`、`keyword`、`instancePointer`、`schemaPointer`。VALID 的三个错误字段为空字符串；INVALID 为首个错误（根位置也可为空指针）。摘要是传入 configJson 的 UTF-8 原字节 SHA-256，工作台重算并验证。响应不含配置内容、资源凭据、规范化结果、图保存修订或 Worker 能力。

此调用是纯 Schema 查询，可重复计算；请求身份不等于持久控制操作。编辑/上下文修订由服务端回显，浏览器根据当前修订丢弃迟到响应；服务端未创建另一套编辑状态机。调用开始前的关闭门原子检查仍由真实读取准入承担；校验返回后工作台已进入 CLOSING/CLOSED 时不交付旧结果。客户端取消不等于服务端已经停止读取，服务端只在真实流/工作结束后释放用途。

`CONFIG_JSON_INVALID` 为请求错误，`CONFIG_SIZE_LIMIT` 为额度拒绝，`CONFIG_EVALUATION_LIMIT` 为未完成，不能用 INVALID 或 VALID 掩盖。权限/绑定/会话错误不进入材料检查。配置错误位置仅作为 Schema 证据，不替代 Planner 全图语义。只读主体可查询 Schema，但不能借校验修改会话配置、图或运行状态。

新增验收沿原父项增加独立后缀：A02-S12-01-WP01-02-T07-CONFIG（页面配置快照/迟到结果）、A20-S12-01-WP01-02-T07-READ（校验材料用途/关闭）、A25-S12-01-WP01-01-T07-BIND（授权/空间/会话绑定）。对应 E02 请求/响应、E03 实际责任记录、E11 原引用审计、E12 真实读取与释放证据。`75`/`77` 是 HTTP/服务/传输定向测试；`82` 为协议夹具浏览器测试；完整业务证据以 `PreviewBrowserIT` 的数据库事实为准，不能由前两者替代。

真实 B2 的脱敏事实位于 `../evidence/t06/b2-ref-8ea0a10483ac/`。Chrome 执行 INVALID→VALID、重载后 VALID、关闭两页；两个独立 session/page 的数据库记录均 CLOSED、grant 均 RELEASED，原包仅保留合法 CATALOG 用途。未记录浏览器截图或 trace，私有凭据交接材料在确认子进程退出和引用释放后清理。B2 使用测试静态/代理入口，真实 Nginx 仍未验收。

`84`/`85` 发现非法 UTF-8 被替换后接受；两服务 HTTP 解码现采用 REPORT 策略，`86-config-utf8.log` 的 19 项 HTTP 测试通过。格式拒绝不代替内容校验，也不更改 SDK 公共值语义。整段审查与 Nacos/B1 回归继续进行，未据此将整个 WP01 标记完成。

## 后续证据更新（2026-11-26）

上述进行中状态按后续终态更新：唯一整段审查的 5 项 Important 已有对应反例和修复；`98-review-external-green.log` 276 项、`104-final-applications-browser.log` 255 项分别通过，不能累加为独立场景数。后者含真实工作台进程退出/重启与真实 B2，证据详情见 T06 ledger。Nacos 配置与服务发现/B1 已由 `87-nacos-b1-regression.log` 验证；真实 Nginx 仍未验收。

T08 的 `08-disable-browser.log` 补齐真实禁用→旧页只读→Schema 查询→关闭释放链路，证据为 `../evidence/t08/b2-ref-9ac5411fc48e/facts.json`。这不代表移除或墓碑已经实现。暂缓小项仍为成功上游响应的严格 UTF-8 解码；浏览器夹具的一次点击间歇失败未确定根因，随后重复验证通过，保留风险记录。

