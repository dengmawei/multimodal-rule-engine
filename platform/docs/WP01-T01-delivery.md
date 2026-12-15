# WP01-T01 实施交付与验收记录

日期：2026-11-25。结论：**T01 最小公共契约与工程基线的本轮退出条件满足**。这是局部工程交付，不是包安装闭环、完整 SDK 或整个 WP01 已完成。

## 1. 实际交付

| 交付 | 实现内容与边界 |
|---|---|
| Maven 工程 | 6 个模块：contracts、operator-sdk、contract-json、package-service、workbench-service、build-verification；Java17、UTF-8、版本管理和工程检查 |
| 公共类型 | 不可变 PublicValue/ValueType、缺失与 null、精确数值与时间、摘要/身份/修订、manifest、诊断、操作/引用/预览 DTO |
| SDK 公共面 | ConfigView；列出入口 SPI 未闭合依赖，没有编造 OperatorContext/Operator 或替代 Planner/Factory |
| JSON 适配 | 显式类型驱动、重复键/未知字段/尾随输入拒绝、结构化 Pointer 错误、有限载荷与 decimal 转换前预算、严格可空约定 |
| 两个服务制品 | 两个独立 Boot 可执行 JAR，独立启动类与应用名；无上传/目录/认证/预览业务接口 |
| 检查与证据 | 公共依赖/字节码边界、AST SQL 约束及拒绝反例、依赖解析/类链接、本地 Schema 校验、服务装配和制品检查 |

入口：[工程 README](../README.md)、[公共契约字段与补充](public-contracts.md)、[依赖版本及官方依据](dependencies.md)、[实施清单与过程记录](../../docs/implementation/WP01-T01-plan.md)。

## 2. 实际验证结果

最终命令为 README 所列 Maven `verify`，使用项目级 Central settings、Java17 和本地 Maven3.9.10。未关闭 Cloud 兼容检查，未跳过测试。

**BUILD SUCCESS；34 项测试，0 失败、0 错误、0 跳过。** 最终运行耗时约 40 秒，仅描述本次运行，不是性能目标。

| 范围 | 测试数 | 已观察结果 |
|---|---:|---|
| contracts | 9 | 原字节 SHA-256、身份/修订、不可变值、精确数值/时间、manifest 描述约束、能力比较、引用期限、预览上下文、长 Pointer |
| operator-sdk | 1 | ConfigView 不填默认值，缺失与 null 分开 |
| contract-json | 15 | manifest/公共值/DTO 往返及反例；显式 null、预览 null 必填、长字段错误路径、超长 decimal 在转换前拒绝 |
| 两服务装配 | 2 | 进程内无端口 Boot 上下文创建和关闭；Cloud 兼容校验器存在，无 DataSource |
| 工程/依赖验证 | 6 | 架构和运行依赖边界、SQL AST/反例、客户端类链接、固定本地 Schema 与 Jackson3 组合 |
| 制品验证 | 1 | 两个可执行 JAR 的入口/Manifest、Java17 class major61；不含另一服务、持久化或 Nacos/MinIO 客户端运行依赖 |

证据：

- 最终完整构建日志〔本地归档〕。
- 测试统计、制品路径及 SHA-256〔本地归档〕。
- 主要依赖实际坐标、作用域与 SHA-256〔本地归档〕。
- 各模块依赖快照：公共契约〔本地归档〕、SDK〔本地归档〕、JSON〔本地归档〕、包服务〔本地归档〕、工作台服务〔本地归档〕、验证消费者〔本地归档〕。

构建保留一条 `JAR will be empty` 提示，来自**只有测试的 build-verification 模块**；它不是产品服务或部署制品，不作为应用能力交付。产品 JAR 均有实际入口或公共代码。没有将该提示包装成业务成功证据。

## 3. 依赖核定与修正

| 层次 | 实际结果 |
|---|---|
| 编译环境 | Temurin17.0.19+10、Maven3.9.10；未安装新 JDK，Maven 的 Java8 继承问题仅在构建进程中改 JAVA_HOME |
| 核心框架 | Boot4.0.10、Cloud2025.1.5（commons5.0.5）、Alibaba2025.1.0.0 均实际解析；Boot＋Cloud 服务装配通过 |
| JSON/Schema | Jackson3.1.8、networknt3.0.9；实际值测试与固定本地 Schema 校验通过；未验证完整 Schema 安全 profile |
| 后续适配依赖 | Nacos3.1.1、MyBatis starter4.0.0/core3.5.19/Spring4.0.0、Connector/J9.7.0、MinIO Java9.0.4 在验证消费者解析/链接 |
| JDBC 例外 | 根 POM 明确锁定9.7.0，保持 MySQL8.0；不沿用 Boot 默认26.10。没有 MySQL8.0 连接/事务证据 |
| 构建源问题 | 本机全局镜像下载 Plexus 依赖超时；改为工程级 Central 设置，原始 失败日志〔本地归档〕 保留，全局配置未修改 |

不能把 Boot/Cloud 装配通过扩展为 Alibaba/Nacos 服务端、MyBatis 自动装配与数据库事务、MinIO S3 API 的集成通过。测试消费者引入相关依赖，是对下一任务依赖可解析性的验证，不提前在生产应用中接入它们。

## 4. 独立审查与回归

独立只读代码审查提出三项 Important 问题，均已评估并修正：

| 问题 | 复现与处理 |
|---|---|
| 显式 null 与省略混同；预览 null 字段未要求出现 | 增加可选字段/嵌套字段/预览上下文反例；除明确允许的 persistedGraphRevision 外拒绝显式 null，预览必须显式声明 null |
| JSON Pointer 正则可能耗尽栈 | 长合法 Pointer 的回归实际复现 StackOverflowError；改为线性扫描，非法转义仍拒绝，长未知字段返回结构化诊断 |
| decimal 在预算检查前构造 BigDecimal | 先检查声明长度、有效数字和 scale；超预算返回 WIRE_LIMIT；保留 0.001、0.000 等合法值 |

回归红色证据：Pointer 失败〔本地归档〕、wire 失败〔本地归档〕；最终绿色证据见 `11-final-verify.log`。初始 TDD 阶段也保留缺少类型/适配器的编译失败日志；没有将这些失败描述为通过。

审查没有要求扩展 T02+；原包安全解压、认证、实际状态迁移、浏览器和服务端协议明确不在本次实现范围。未遗留已知 Important/Critical 审查项；最终修复以作者全量回归验证，没有宣称审查者再次运行测试。

## 5. 原验收与证据映射

保留原编号。PARTIAL 表示只完成 T01 对应子范围，**父项未整体通过**。

| 原验收 / V | 状态 | 本轮证据 | 未覆盖责任 |
|---|---|---|---|
| A01-S12-01-WP01-04 | PARTIAL | E01/E12：摘要/路径词法、公共 API/依赖边界测试 | T03 真 ZIP、字节码、类重复、路径索引与受控展开 |
| A01-S12-01-WP01-05 | PARTIAL | E01：manifest 类型/协议、未知语义字段、必需能力比较与可选回退 | T03 必需能力实际准入/Schema profile；T04 构造与加载 |
| A01-S12-01-WP01-05-MS01 | PARTIAL | E01：依赖树、Java17、驱动覆盖、无内嵌 SQL 检查 | T02 真实 MySQL8.0/TLS/认证/XML事务；未生成 E03 真实持久接纳证据 |
| A02-S12-01-WP01-04 | PARTIAL | E01/E02 的本地编码范围：大整数/decimal/缺失/null/修订往返 | T06/T07 浏览器、页面桥接、同修订冲突和迟到响应 |
| A20-S12-01-WP01-02 | PARTIAL | E12 描述约束：持久引用不能自动到期，预览身份明确 | T04/T06/T08 真实 holder、到期撤权、使用终结/释放 |
| V01 | PARTIAL | Java/JSON 无损与反例通过 | Vue3/浏览器跨端往返未运行 |
| V05 | PARTIAL | 实际依赖、类链接、Cloud 校验、两个应用边界通过 | 真实鉴权、数据库/审计及服务端集成未运行 |
| V02/V03/V04 | NOT_RUN | 没有伪造加载/持久化/浏览器证据 | 分别在 T04、T02/T05/T08、T06 处理 |
| 其他 A 项、E03/E11 | NOT_RUN | 没有安装/原操作/事务审计事实 | 按原 T02～T09 分工接续 |

本轮没有运行任何安装算子业务样例，没有把 Fixture manifest、HTTP 成功、接口存在或截图当作真实安装/状态/释放证据。

## 6. 下一任务交接

### T02：实际身份、持久接纳、审计和对象材料

- 可直接消费 RequestIdentity、UploadRequest、UploadAccepted、OperationQuery/Snapshot、Diagnostic、PackageReference。
- 服务端必须从真实认证上下文取得 actor/space，并执行授权；DTO 校验不能替代鉴权。K2a 仍需用户决定，不自动选择或开放默认管理员。
- HTTP 接口应显式采用本轮严格编解码器，另落实 UTF-8 字节解码/请求大小与内容类型；不能以默认 Jackson 自动绑定绕过字段/修订/精度约束。
- 按包服务权威记录实现原请求幂等与结果未知查询、MySQL 本地事务/最小审计、MinIO 材料保护，业务 SQL 放 Mapper.xml；服务之间不共享写表。
- MySQL8.0/MinIO 真实环境、制品和维护责任仍待落实；本轮未安装任何环境。

### T03：实际静态包检查

- 可直接消费 PackageDigest、PackagePath、Manifest、CapabilityNegotiator、Diagnostic/CheckResult。
- 必须核原 ZIP 与材料身份，执行索引/路径/字节码/SDK重复打包/普通JAR限制；词法路径对象不证明安全解压。
- required/provided/requested/optional 不混合；确定阶段能力集合，拒绝未知必需，未检查项明确 NOT_VERIFIED。
- 当前 networknt 只是固定本地 Schema 组合验证；T03 要实现受限 vocabulary/format/regex/ref、离线资源与额度，禁止网络解析。
- 入口 SPI 闭包仍按 README 清单在 T04 前收敛；不删方法、不生成同名空壳来通过反射。

T02/T03 需要用户下一轮明确授权才能开始。本轮不自动推进。页面 K5 和墓碑 K3b 不阻无关的静态包检查；Vue3 留待 T06/T07。

## 7. 退出判断

已完成 T01 需要的代码、模块、依赖解析、必要测试、实际双制品、契约说明与交接。剩余事项均已明确落在后续任务或受限 profile，不包装成已实现能力。

历史设计文档没有改写；已有 15 份历史哈希基线逐一核对无变化。当前工作区原先不是 Git 仓库，因此没有伪造提交、分支或 worktree，也未自行推送/发布。
