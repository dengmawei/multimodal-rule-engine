# WP01-T08：目录生命周期实现记录

## 1. 当前边界

本稿随代码维护，不修改历史设计。第一批 T08-A 实现 **AVAILABLE → DISABLED**、原请求查询、已有页面只读。2026-11-27 的 T08-B 增量及实际证据见 §6，补充重验启用；REMOVING、精确删除接续及 REMOVED 墓碑仍未交付，不能据此宣称 T08 或 WP01 完成。

依据：开工清单 V0.3 §5.9/§6、T05 安装协议、T06 grant/会话协议。K5a/K5b/K3b 已获用户确认；本批不改变这些政策。生产身份接入、实际 Nginx 仍未验收。

## 2. 接口与权限

包管理服务与工作台分别启用 `gewu.t08.enabled=true`、`gewu.t08.proxy-enabled=true`；默认关闭，依赖相应 T02/T05 装配。工作台复用既有经过验证的用户/服务转发边界，不写包服务表。

| 方法及路径 | 请求/成功事实 | 权限 |
|---|---|---|
| POST `/api/t08/spaces/{spaceId}/catalog/{digest}/disable` | JSON 仅含字符串 `requestId`、`expectedGeneration`、`reason`；200 为已提交收据 | MANAGE |
| GET `/api/t08/spaces/{spaceId}/action-requests/{requestId}` | 查询该用户、动作及服务持有者原请求，不重新执行 | READ |

无查询参数。`expectedGeneration` 使用无前导零的十进制字符串，不能由 JavaScript number 隐式舍入。`reason` 非空、最多 512 个 Java 字符、禁止控制字符。请求体最多 64 KiB，严格 UTF-8、重复/未知字段拒绝；actorId 只能来自身份上下文。

收据字段均为字符串：`operationId, spaceId, requestId, packageDigest, action, status, expectedGeneration, acceptedGeneration`。当前动作 `DISABLE`、状态 `SUCCEEDED`；动作 operationId 与安装 catalogOperationId 分离。没有异步“已接纳”伪成功，也没有中间安装状态转换。

| 情况 | 行为 |
|---|---|
| 相同原请求/载荷重试 | 返回原收据，不再次增长代次 |
| 相同请求、不同摘要/预期代次/原因 | 409 REQUEST_CONFLICT |
| 过时代次、非 AVAILABLE | 409，原状态保持 |
| 服务持有者变化、无权限、跨空间 | 拒绝，不借查询泄漏其他空间 |
| 数据库/应答未知 | 503 CATALOG_ACTION_RESULT_UNKNOWN；查询原请求、必要时原键重试 |
| 查询暂未找到 | 404 仅说明查询时无可见已提交收据，不能证明并发原请求永不会提交 |

## 3. 持久责任与清理边界

V012 对应平台专用 `package_catalog_action`（2026-11-26 工程整改已将原任务前缀表做保数据重命名；文件名为兼容保留）；与目录、页面授权、最小审计共用包服务事务。需显式执行迁移，应用不自动建表。即使暂未开放页面功能，该路径也要求已部署 V010/V011 的 grant 结构。

锁序仍为原材料 → 目录 → 页面授权。首次请求按目录代次裁决；目录 DISABLED、代次 +1、已有 ACTIVE grant 只读、动作收据及 `CATALOG_DISABLED` 审计同事务提交。审计无法持久化则全部回滚；普通审计投影不可用不改变权威结果。

禁用阻止新增预览。它不撤销已有资源授权、不结束读取、不释放 PAGE_PREVIEW/RESOURCE_READ/CATALOG、不删除原包或历史报告。实际安装资源清理责任也不能因目录变为 DISABLED 消失。移除与清理另按后续 T08 协议执行。

## 4. 已有页面的收紧

工作台下一次查询看到包服务只读 grant 后，将 ACTIVE 会话持久收紧：`readOnly = old OR observed`、`expiresAt = min(old, observed)`，只有变化时增长 sessionRevision 并写 `SESSION_ACCESS_RESTRICTED` 审计。旧可写响应不能反向放宽。查询与页面更新存在传播时间，不宣称禁用提交瞬间浏览器已完成展示。

Vue 宿主复用既有修订检查和只读桥接，拒绝后续配置修改；已有内存草稿保留，纯 Schema 校验仍可执行。关闭页面继续走持久关闭/释放协议，不能为了隐藏页面就删除真实用途。

## 5. 验证与限制

详细逐次证据见 `docs/implementation/WP01-T08-progress.md`。真实安装夹具经过原 T02/T03/T04/T05，不直接插入 AVAILABLE。数据库只读核验属于测试证据；产品业务 SQL 全部在 Mapper.xml。

当前回归范围包括禁用幂等/并发、审计回滚、用途保护、跨空间/主体拒绝、工作台只读修订和迟到可写响应。新增真实浏览器与清理故障窗口测试分别记录实际终态，不提前标通过。浏览器验收代理仅为本地测试工具，不构成 Nginx 部署验收。

| 保留原编号的新增子范围 | 测试/事实 | 证据 |
|---|---|---|
| A01-S12-01-WP01-02-T08-DISABLE | CatalogLifecycleHttpTest、真实禁用/重试/原请求查询，安装重复请求不重新启用 | E01/E03/E11，07/08/11 |
| A20-S12-01-WP01-03-T08-DISABLE | 旧 page/read 仍保护材料，新 open 与禁用原子裁决 | E03/E12，CatalogLifecycleExternalIT |
| A23-S12-02-WP01-01-T08-DISABLE | 审计失败回滚目录/动作/只读；提交后异常仍读回原收据 | E03/E11，真实事务场景 |
| A25-S12-01-WP01-01-T08-DISABLE | 未认证/只读/跨空间拒绝，服务持有者不匹配拒绝 | E01/E03/E12，HTTP/存储测试 |
| A02-S12-01-WP01-02-T08-READONLY | 真实浏览器旧页只读、草稿不丢、Schema 可读、两页关闭 | E02/E03/E11/E12，08 的 B2 facts |
| A20-S12-01-WP01-03-T08-CLEANUP | 发布后立即禁用仍调度并完成原安装清理，不重新验证插件 | E03/E12，09/10 RED → 11 对应真实测试 GREEN |

`11` 的最终汇总以日志与 ledger 为准；每个子范围都不意味着原父场景已整体通过。后续重验启用需沿实际 T03/T04 验证而非直接修改 AVAILABLE；移除需单独验证实际持有者、精确对象版本、删除结果未知及墓碑，保留历史动作和已移除绑定拒绝策略。

最终结果：`11-final-external.log` 全量 Maven verify **289 项通过、零失败/错误/跳过**。09/10 的清理反例已转绿，独立审查唯一 Important 已修复；08 的实际浏览器链路通过（该轮 260 项，单独统计）。`12-sensitive-scan.txt` 为 779 文件、4 个实际敏感值、0 匹配。T08-A 禁用增量退出；本稿后续能力继续按任务推进，不声明整个 T08 完成。

## 6. T08-B：重验启用与验证代次（2026-11-27）

这是对 §1 旧“尚未交付重验”边界及失败安装重验的定向增量；前文 T08-A 的历史数字不改写。最小实施依据见 `docs/implementation/WP01-T08-B-plan.md`，本轮实际证据与退出结论见 `WP01-T08-B-delivery.md`。

### 6.1 请求与状态

复用 `/api/t05/spaces/{space}/installations/{operation}/revalidate`，JSON 字符串字段为 `requestId,previousAttemptId,expectedGeneration,reason`。MANAGE＋READ、空间与精确摘要的可信插件许可仍必须满足。202 的 `REVALIDATION_ACCEPTED` 只证明持久接纳，不证明重新可用。服务端选择并固定当前校验 profile、SDK 摘要与可信许可文档摘要；客户端不能指定验证结果。

| 状态/条件 | 重验行为及可见事实 |
|---|---|
| DISABLED，上一 attempt 已清理且目录用途真实存在 | 原 operation 内建立新 INSTALL 周期；UPLOADED，代次 +1 |
| UPLOADED / VALIDATING | 等待执行 / 真正校验；不开放新用途 |
| 验证成功且发布事务成功 | AVAILABLE；新 attempt 的报告、索引头、审计已持久；实际清理单独查询 |
| 验证失败或持久取消结算 | REJECTED；保留原目录引用、原 manifest 和成功历史，新用途仍禁用 |
| 曾发布包的 REJECTED，失败 attempt 清理完成 | 可以再次显式重验；仍必须通过当前真实静态与入口校验 |
| 从未发布的 REJECTED | 保留既有可重试错误集合，不扩大失败安装策略 |
| 旧尝试尚未清理、代次过期、REMOVING / REMOVED | 拒绝；不借重验绕开清理或墓碑 |

原请求幂等范围沿用空间＋验证账户＋重验请求 id；服务身份写入最小审计，不新增与禁用 action 相同的服务持有者绑定语义。重验发起者可与最初安装者不同，但原 CATALOG 引用不可转移。相同请求的前置代次/attempt/原因不同为 REQUEST_CONFLICT；旧请求重放不再裁决当前目录代次，也不新开进程。

`expectedGeneration` 在材料与目录锁下裁决，attempt claim 与结果发布仍分别推进现有目录代次，不能用接纳收据的代次去新开最终页面。必须查询当前 AVAILABLE 的准确代次。

### 6.2 原报告、资源索引与持有者

- 原 `package_validation_attempt` 的报告、manifest、绑定和结果不覆盖；目录行的 report 是当前周期投影，UPLOADED 时为空。
- 原 `package_resource_index` / `package_resource_entry` 是首次成功验证下的不可变包内容清单。每次新成功都用真实重算的条目与 manifest 做一致性比较；不同内容直接拒绝发布，不能覆盖成新事实。
- 新 `package_validation_inventory` 以 operation＋attempt 保存每次成功的 profile 描述、摘要、条目数。复用的是字节清单，不是旧环境的验证结论。`InstallationStore.attemptInventory` 验证历史头与 attempt 摘要后重构该次清单；HTTP 历史报告入口保持原有协议。
- CATALOG 持有者根据原材料用途及与原索引匹配的真实成功 attempt 证明；新管理员持有新 INSTALL 用途。每次结束只释放本次 INSTALL。
- 发布、索引证据、目录投影和最小审计同一 MySQL 事务。审计失败全部回滚。发布成功并不代表子进程文件或引用已清理。

### 6.3 旧页与新页

禁用时已收紧的 grant 永远不因重验成功变为可写。重验 UPLOADED / VALIDATING / REJECTED 时，只有保有原成功目录用途、原描述且已只读的旧 grant 可以继续读取。读取仍校验授权、过期、关闭门、用途和真实字节；不开放新的 grant。关闭、读取完成与引用释放继续各自结算，迟到释放不影响新页。

曾发布包在目录中保留展示，显示等待重验、验证中或验证未通过；卡片只有 AVAILABLE 可打开。新页使用最终当前代次，旧代次不能自动升级。重验操作本轮交付管理 API，尚无按钮，不声称完整管理交互已完成。

### 6.4 失败恢复与查询

- GET `/revalidation-requests/{request}`：查原接纳收据；响应未知先查原键。
- GET `/installations/{operation}`：当前状态及目录代次；不是单次历史 attempt 的成功证明。
- GET `/installations/{operation}/attempts` 与 `/attempts/{attempt}/report`：保留新旧验证事实。
- GET `/installations/{operation}/resources`：区分终结与实际资源释放。
- POST `/installations/{operation}/cancel`：复用现有持久取消；取消被接纳不等于进程已终止或目录已清理。

当前宿主许可/SDK/profile 不匹配时不启动或继续新验证；已有责任保留，可依现有取消协议结算。许可文件是已绑定的配置快照，沿用既有装配/更新机制，不宣称新增实时中央吊销系统。

材料不可达或读出摘要不符且缺少完整验证报告时，保持受保护的待处理责任，不伪造 REJECTED/PASS；可恢复读取或显式取消。启动/终止未知保持原 attempt；重启只依据持久 attempt、工作目录实例、真实进程回执和清理授权接续，不根据 Nacos 或普通日志推断结束。

### 6.5 迁移及下一增量

先停止旧版本写入、确认部署边界，再显式执行 V013；说明见 config-examples/README。无需新增 Spring 配置项。本轮没有修改既有接口路径和旧配置键。

移除增量必须同时保护：原 CATALOG、各 attempt INSTALL、页面/读取用途、全部历史报告与验证索引。目录状态 REJECTED 不代表没有历史发布责任；必须检查 catalogUseId 与真实用途。不能按当前 actor 释放原 CATALOG，也不能只删当前 attempt 证据。墓碑政策继续保留，不能通过重复安装/重验恢复已移除绑定。
