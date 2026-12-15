# 格物平台 WP01 工程

当前状态（2026-11-26）：已有 T01 公共契约、T03 静态检查及 T02 受控测试身份/空间隔离/真实持久接纳。T02 使用独立包服务和工作台代理，业务SQL在Mapper.xml；生产身份、安装协调、目录、页面和Worker尚未交付。见 [T02交付](docs/WP01-T02-delivery.md) 和 [配置/接口说明](docs/WP01-T02-admission.md)。

T04 本轮增量：已补真实入口 SPI、可信摘要许可、独立验证 JVM 和本地进程监督适配。见 [实施范围与交接](docs/WP01-T04-entry-validation.md) 和 [T04交付证据](docs/WP01-T04-delivery.md)。新增 `plugin-verifier` 模块只有公共 SDK/JDK 依赖；普通 `verify` 会执行受控本地插件子进程和验证器制品测试，不调用业务算子或外部中间件。T05安装协调和目录仍未交付。

普通 `verify` 不连接外部存储；显式 `t02-external` profile 才连接授权测试环境。包服务现已携带 MyBatis/MySQL/MinIO 运行依赖；工作台不携带这些存储依赖，公共SDK仍框架无关。默认T02关闭，没有配置时不降级为内存接纳。

以下保留 T01 交付语境及后续增量说明；其中“尚未实现”描述应按对应日期理解。

## T01 基线记录

本工程实现最小公共契约和应用装配边界，不提供上传、安装、目录、身份认证、页面预览或 Worker 业务接口。Vue 3 是已确认前端方向，本任务没有创建前端工程。

## 构建

需要 **JDK 17** 和 Maven 3.9.x。当前机器 `java` 指向 Java 17，但 Maven 原 `JAVA_HOME` 指向 Java 8，必须显式核对 `mvn -version`。不要修改全局环境以解决单个项目的问题。

从工作区根目录，在 PowerShell 中执行（环境变量仅作用于当前进程）：

```powershell
$env:JAVA_HOME = 'C:/example/tools/jdk-17.0.19.10-hotspot'
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
& 'C:/example/tools/apache-maven-3.9.10/bin/mvn.cmd' -B -ntp `
  -gs platform/build-support/maven-central.settings.xml `
  -s platform/build-support/maven-central.settings.xml `
  '-Dmaven.repo.local=C:/example/maven-cache' -f platform/pom.xml verify
```

这里的 Java/Maven/本地仓库路径是本机示例，可替换。项目级 settings 仅指定官方 Central，不包含凭据，不改机器配置；若组织镜像可用，可按组织要求省略两个 settings 参数。此设置用于绕开本机全局镜像超时，不代表更改产品技术选型。

`verify` 包含全部单元测试、工程边界检查和两个应用 JAR 的结构检查。测试会在进程内创建并关闭不监听端口的 Boot 上下文，保留 Spring Cloud 兼容校验；不会启动数据库、中间件或连接其服务端。

## 模块与依赖

| 模块 | 职责 | 生产依赖 |
|---|---|---|
| contracts | PublicValue、声明类型、摘要/身份/修订、manifest、诊断、安装/引用/预览 DTO | JDK；无第三方运行依赖 |
| operator-sdk | ConfigView 最小只读公共面 | contracts |
| contract-json | 严格、声明驱动的 JSON 适配 | contracts、Jackson 3 |
| package-service | 包服务独立 Boot 装配入口 | contracts、contract-json、Boot WebMVC、Cloud starter |
| workbench-service | 工作台服务独立 Boot 装配入口 | 同上；不依赖 package-service 制品 |
| build-verification | 仅测试：架构、SQL AST、依赖链接、Schema 组合及制品检查 | SDK/JSON 及待接入库的 test-scope 依赖 |

两份独立可执行制品位于各服务 `target/*-0.1.0-SNAPSHOT.jar`。原始公共 JAR 不是 Boot fat-JAR；插件包要求的普通 JAR 限制与管理服务可执行 JAR 是不同边界。

框架 BOM 只管理版本，不向公共模块引入依赖。Nacos、MyBatis、JDBC、MinIO、networknt 当前仅在验证消费者的测试类路径解析，未加入应用运行类路径。实际接入放到对应任务；不通过禁用框架兼容检查绕过冲突。

后续服务内层次为 api → application → domain/ports，infrastructure 实现 ports，bootstrap 装配。当前仅实现 bootstrap，不创建空业务层文件。公共模块禁止反向依赖应用、Jackson、Spring、MyBatis 或存储实现。

## 已实现契约及受限范围

- `PublicValue` 是不可变封闭值树；不存在可携带任意 Java 对象的分支。`FieldValue` 的缺失与 `NullValue` 分开。
- `ValueType` 是声明驱动传输的类型描述，不替代已有 EventContract/PortContract 或完整 JSON Schema。int64 用规范十进制字符串；decimal 使用显式 precision/scale，要求精确 scale，不自动舍入；timestamp 使用 epochSeconds 字符串和纳秒字段。
- JSON 输入上限 1,048,576 个 Java 字符，深度 64，数值词法长度 10,000；不是包上传字节限额或性能承诺。配置解码拒绝重复键、未知字段、尾随 JSON、未声明 null 与隐式数值转换。
- `Manifest` 采用已有 `1.1-candidate` / `wp01-candidate-1` 名称，javaRelease=17。`optionalCapabilities` 是最小补充：声明缺失时为空，已声明条目必须使用显式 `OMIT_FEATURE`；不允许通过它忽略业务错误。required/provided/requested 不等于宿主支持或权限授予。
- `CapabilityNegotiator` 只比较调用方给定阶段的能力集合。`ManifestJsonCodec.read` 解析声明，不执行宿主准入。T03 必须调用阶段对应能力校验并记录未验证项；不能因 manifest 可解析就安装成功。
- `PackagePath` 只作相对路径的词法校验，不是 ZIP 安全解压器；符号链接、保留名、冲突类、fat-JAR、字节码和文件索引检查留 T03。
- DTO 的 scope/actor 都是描述，服务端认证授权与持久幂等尚未实现；不能信任客户端填入值。短期引用授权到期不是资源释放证据，持久引用不允许自动到期字段。
- `PreviewContext` 仅描述候选 `PACKAGE_PREVIEW`，临时节点、字符串修订及 null persistedGraphRevision；未启用页面能力，未批准 K5。
- `RecordWire` 仅允许列举的公共 DTO，拒绝未知根类型、语义字段和任意插件多态。DTO int64（例如 expectedSize）同样使用字符串；可选字段缺失映射为 Java null，输出省略；输入显式 null 拒绝，唯一明确可空项为预览 persistedGraphRevision，且必须出现为 null。
- 传输适配器与 Spring HTTP 消息转换尚未接线；T02 必须显式使用它们，不能直接用默认 Jackson 对公共 DTO 的任意映射代替受限格式。

## 入口 SPI 闭包交接

本轮已有 `PublicValue`、`ConfigView`、`Diagnostic`，没有新增 WP01 专用 OperatorPlanner/OperatorFactory 假接口。

| 前稿入口 | 仍需在实际入口准入前收敛的类型/签名 | 处理 |
|---|---|---|
| OperatorPlanner.validateConfig(ConfigView) | 校验返回结构与 normalize/两步端口解析的准确衔接 | 沿 D09 §5.2；T03 只静态核声明，T04 真加载前明确 |
| OperatorPlanner.resolve(ResolveContext, ConfigView, InputContracts) | ResolveContext 固定资源、InputContracts/ResolvedNode 完整公共类型闭包 | 不用空 record 或 Object 代替，不实现 Planner |
| OperatorFactory.create(ResolvedNode, OperatorContext) → Operator | OperatorContext/Operator 及能力接口的闭包 | 不为反射成功建立空壳；对应入口暂不可准入 |

这是 T01 的真实依赖清单和局部准入限制，不是整个 SDK 已冻结。未明确类型不阻止上传/操作/诊断的公共格式实现，但阻止未来 T04 宣称入口签名验证通过。

## SQL 和工程检查

业务 SQL 只能位于 Mapper.xml；禁止 SQL 注解/Provider、Java 内嵌 SQL 和直接 JDBC statement/JdbcTemplate。验证模块使用 Java AST 检查源代码并测试拒绝反例，ArchUnit 检查公共类型依赖，依赖树检查无未使用框架运行依赖。

检查是有限防线，不证明任意混淆字符串都不含 SQL；代码评审仍需核对。DDL/升级使用独立版本化 SQL 文件。当前无持久化用例，因此没有虚构 Mapper、表或升级脚本。

## 后续任务

T02 接入真实身份、MySQL/MinIO 与本地事务责任；K2a 仍待确认。T03 实现实际包结构、路径/字节码/Schema/能力静态检查。T04 前处理上表 SPI 闭包和 K2b 信任政策。K5 和墓碑政策只阻各自关联任务，不作为已批准内容。

执行证据与验收映射见 [T01 交付报告](docs/WP01-T01-delivery.md)。历史设计文档保持原样。

## T03 增量状态（2026-11-25）

上述 T01 边界说明保留其交付语境。当前已在包服务中完成真实 ZIP/JAR 静态检查用例，入口为 `StaticPackageValidator`，包含原包摘要、路径和预算、受限 Schema/能力及 Java 元数据检查。没有新增安装 HTTP 接口或目录状态操作。

[T03 交付报告](docs/WP01-T03-delivery.md)记录本轮 97 项全量测试和原验收子项映射；[静态接口/profile](docs/WP01-T03-static-validation.md)列出限额、未验证范围与 T02/T04 交接；证据〔本地归档〕含真实材料和结构化报告。T01 公共模型和原证据保持不变。

静态检查无错误不等于安装成功；Planner/Factory 的完整 SPI 仍未闭合，T04 入口准入仍受阻。下一项建议是具备实际身份/材料前提后的 T02，而不是绕过其持久责任搭建演示安装器。
