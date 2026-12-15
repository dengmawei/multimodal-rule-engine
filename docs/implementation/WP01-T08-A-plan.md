# WP01-T08-A：目录禁用与已有页面只读 Implementation Plan

> **For agentic workers:** 使用 superpowers:executing-plans 在当前会话实施；用户已授权持续推进 S1–S2，无需再次请求开工。此清单裁剪既有 T08 首个可验收增量，不替换 V0.3 的 T08/T09 范围。

**Goal:** 管理员可靠禁用精确空间/摘要的可用包，阻止新增预览，已有合法页面在查询后转只读，原材料和实际用途不被删除。

**Architecture:** 包服务拥有目录状态、禁用操作与本地审计；工作台只转发和查询包服务权威结果；浏览器复用当前 session/readOnly 桥接。目录状态和操作意图同事务提交，仍按材料→目录→引用锁序；Nacos 只用于已有寻址。

**Tech Stack:** 既有 Java17、Boot4、MySQL8/InnoDB、Mapper.xml、Vue3；无新增中间件或 SDK 模型。

**Spec:** WP01开工准备 V0.3 §5.9、§6；WP01实施准入 V0.1 的 I01 禁用/重验启用和用途条款；用户已确认 K3b 墓碑保留；现有 T05 安装、T06/T07 页面实现及审查证据。

## Global Constraints

- 本增量只实现禁用。重验启用、REMOVING/精确材料清理、墓碑及故障回归仍是 T08 后续必需增量，不能标整体完成。
- 管理操作需要验证的 MANAGE 权限与真实 scope，不信任 body 的 actor；原请求查询仍验证空间与主体。
- 禁用不等于撤权、关闭、清理或材料删除；已有 PAGE_PREVIEW/RESOURCE_READ 保留其真实责任，未知结果不强行释放。
- 禁用后的重复上传/安装不能恢复 AVAILABLE；旧请求重试返回原操作，不能再次增长代次。
- readOnly 是服务端权威约束。前端 CONFIG_CHANGED 在只读上下文下拒绝，Schema 查询仍是纯查询；不新增规则保存。
- 工作台不写包表；业务 SQL 在 Mapper.xml；DDL 独立新迁移，不修改已应用历史脚本。
- 本仓库无 Git/AGENTS；保留历史设计文档与用户文件，不创建空服务。不安装 Nginx，不修改无关资源。

## Review Focus

1. 同请求成功提交后丢应答、重复点击和并发 disable：只有一份操作与一次实际状态变更，查询不重新执行。
2. 禁用与获得页面交错：同一材料/目录锁边界裁决，新用途不能在禁用已经提交后被接纳。
3. 禁用时旧资源读取未结束：只读与释放分开，不能为更新页面状态清除实际引用。
4. 工作台查询晚到：旧可写响应不能覆盖更高修订的只读上下文，旧配置回调继续按 T07 规则作废。
5. 审计写入失败、过期 expectedGeneration、跨空间请求：无半提交，失败不能误报成功或修改其他包。

## 1. 持久禁用用例

预计文件（实施时检查是否已存在，禁止覆盖其他工作）：

- `platform/package-service/src/main/java/io/gewu/platform/packages/lifecycle/domain/CatalogAction.java`：内部操作记录，含 operationId、scope、actor/service、requestId、digest、action、expected/acceptedGeneration、reason、状态；不复制 SDK Identity/Digest。
- `.../lifecycle/domain/CatalogLifecycleStore.java`：`disable(Scope, AuditActor, String requestId, PackageDigest, long expectedGeneration, String reason)` 与按原主体/请求查询；返回 `CatalogAction`。
- `.../lifecycle/persistence/MyBatisCatalogLifecycleStore.java`、`CatalogLifecycleMapper.java` 和 `resources/mapper/CatalogLifecycleMapper.xml`：操作、目录更新及审计同事务；复用现有材料/目录锁，不另建目录。
- `resources/db/migration/V012__wp01_t08_catalog_action.sql`：新增操作记录和唯一约束；应用不自动执行 DDL。
- `.../lifecycle/application/CatalogLifecycleService.java`：真实鉴权、输入与结果语义；SQL 不进入 Java。

- [x] 写正常禁用、相同请求回放、异载荷冲突、无权限、代次过期、同事务审计失败的反例。
- [x] 运行对应单元及真实事务测试，先观察原能力缺失/行为失败；环境失败不充当红测。
- [x] 最小实现：先按原请求查回执；首次操作验证 AVAILABLE 和 expectedGeneration，材料→目录锁，写 DISABLED/新代次及操作审计；重复请求核对原载荷，不拿当前代次误拒原回执。
- [x] 真实安装包夹具通过正式 T02/T03/T04/T05 后调用禁用，核对数据库状态/审计/用途，不伪造 AVAILABLE。预期同一请求只有一次裁决；失败事务目录与操作均不改变。

## 2. 包 API 与工作台转发

预计文件：`.../lifecycle/api/CatalogLifecycleController.java`、必要装配；工作台现有安装代理模式下新增对应路由/客户端方法。

- [x] 红测请求身份、权限、严格 JSON/UTF-8、有限 reason、expectedGeneration、公用错误及原操作查询；未知结果仍可查。
- [x] 提供管理侧禁用请求和查询，独立业务职责不拆新微服务。路径在实际实现中沿现有 `/api/t08/spaces/{space}/...` 组织，不能暴露数据库字段/凭据。
- [x] 工作台只透传经过验证的用户凭据并使用服务身份；不持久化用户 Bearer。包服务重新独立授权，跨空间拒绝。
- [x] 测试提交后应答未知时同一 requestId 可查；代理不能用自动重发新 requestId 伪造成功。

## 3. 既有页面只读与并发边界

修改包服务 `PreviewGrantMapper`、`PreviewGrantService` 及工作台观察投影中真正需要的部分；复用现有 Vue `PreviewBridge.setReadOnly` 与上下文修订。

- [x] 真实事务反例：禁用与 `open` 竞争，禁用赢则无新 grant/use；open 赢则是已有合法用途，禁用后保留且只读。
- [x] 原 ACTIVE grant 只读状态与目录禁用在同一包服务事务内生效；无需伪造会话关闭。读取授权仍接受合法 DISABLED 旧绑定，实际 reading 保护不变。
- [x] 工作台查询获得只读后产生正确会话修订，Vue CONTEXT_CHANGED 生效；旧编辑/晚返回不能恢复可写。
- [x] 浏览器与 HTTP 验证只读不可暂存新配置，Schema 查询可读；旧页面关闭仍经持久待办释放。无自动刷新旧包实例或业务调用。

## 4. 验证与交接

- [x] Maven 全量 verify、实际 MySQL/MinIO 必要场景、前端类型/构建/协议与浏览器测试；按变更范围回归 B1/B2，不把单测当外部责任证据。
- [x] 映射 A20-S12-01-WP01-03-T08-DISABLE、A01-S12-01-WP01-02-T08-DISABLE 及 A23/A25 适用子项；E01/E02/E03/E11/E12 各按实际证据列出，不标父项整体通过。
- [x] 与 T08 后续衔接：重验启用必须走真实 T03/T04 并保留旧只读使用边界；移除必须持久冻结新用途、移交 CATALOG 清理责任、按精确 key/version 续删并保留墓碑。不能以本增量的 DISABLED 实现声称这些能力存在。

执行命令沿当前工程 `mvn ... verify` 与 Vue `npm test`/`npm run build`/Playwright；凭据仍由仓库外既有文件提供，完整命令与证据随实际执行写入 T08 ledger。首项实际编码工作为上述持久禁用反例及内部操作记录，不再展开 WP02 评审。

验收终态与增量边界见同目录 WP01-T08-progress.md：11 全量 289 项通过；08 真实浏览器通过。未变动 UI 产品沿用 100/101，未重复无关构建。无 Git，保留计划及证据，不执行分支合并或删除。
