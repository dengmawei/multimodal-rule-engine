# WP01-T03 静态包校验交付与验收记录

日期：2026-11-25。结论：**满足本轮 T03 静态检查范围的退出条件**。这不是安装闭环完成；完整入口 SPI、类加载、目录登记和业务执行仍未验证。

## 1. 实际实现

| 范围 | 已实现 | 保留边界 |
|---|---|---|
| 原材料 | 单次只读流、有界快照、原始 SHA-256、期望摘要核对、来源关联 | 不伪造 uploadId、持久接纳、认证或审计 |
| ZIP/JAR | 真实中央/本地头、CRC、展开大小、数据描述符、实际压缩消费、路径与条目类型、共享预算 | 受限 ZIP32/stored/deflate；无任意格式解包 |
| 包内容 | 严格 T01 manifest、引用文件、前端/后端范围、Definition 类型一致性 | 完整 Definition/页面动态资源与语义 NOT_VERIFIED |
| Schema | Draft2020-12 本地元 Schema、受限关键字/vocab/format/regex/ref、循环/预算拒绝 | 无配置默认赋值、规范化或业务 Schema 推断 |
| 能力 | required/provided/requested 分开；未知必需拒绝、可选显式省略、后续能力按阶段记未验证 | 不是能力授权或 Worker 已支持证明 |
| Java | Java17 元数据、类名/路径、普通 JAR、重复/保留类、入口存在与形状、方法事实 | 不加载/初始化；SPI 签名闭包、JVM 链接/验证和资源释放 NOT_VERIFIED |
| 报告 | 复用 Diagnostic/CheckResult/InstallReport；缺前置标 BLOCKED；清理状态单列 | 无 AVAILABLE、安装成功或持久状态变化 |

代码入口：[StaticPackageValidator](../package-service/src/main/java/io/gewu/platform/packages/validation/StaticPackageValidator.java)。接口、资源上界、受限能力与交接详见 [静态校验规范](WP01-T03-static-validation.md)。共在现有包服务中新增用例、检查器和解析适配；没有创建其它应用、数据库表或产品 HTTP 端点。

## 2. 构建与验证

最终实际执行全 reactor Maven `verify`，Java17、本地 Maven3.9.10、项目级 Central settings；未关闭 Cloud 兼容检查、未跳过失败测试。

**BUILD SUCCESS；97 项测试，0 失败、0 错误、0 跳过。** 本次约65秒，仅为执行记录，不是性能目标。

| 测试集 | 数量 | 内容 |
|---|---:|---|
| T01 公共契约/SDK/JSON | 25 | 原有精度、缺失/null、严格 manifest/传输、公共类型仍通过 |
| 两服务装配 | 2 | 原有独立 Boot 装配与兼容校验仍通过 |
| StaticPackageValidatorTest | 35 | 合法包、摘要、路径/类型/Schema/JAR 反例、取消、能力、SPI 未验证 |
| ValidationBoundariesTest | 11 | 包内/宿主固定引用、预算、源关闭、完整/部分摘要、错误定位、报告往返 |
| ArchiveAdversarialTest | 7 | 前缀/尾随、加密标志、局部头/extra/CRC/中央目录篡改 |
| ReviewRegressionTest | 9 | 审查回归、累计 Schema/报告预算、7000 条目及 stored ZIP |
| 工程/依赖/制品检查 | 8 | 原 AST SQL/公共依赖/双应用制品检查；新增静态校验器禁加载/进程启动检查 |

证据：

- 最终构建日志〔本地归档〕。
- 测试汇总、制品及材料 SHA-256〔本地归档〕。
- 依赖坐标与 SHA-256〔本地归档〕、包服务依赖树〔本地归档〕。
- 合法静态材料 ZIP〔本地归档〕 / 真实检查报告〔本地归档〕。
- 未知能力反例 ZIP〔本地归档〕 / 失败报告〔本地归档〕。
- 测试材料生成方法、红色过程及审查记录〔本地归档〕。

示例 ZIP 的摘要已逐一重新计算，与报告 packageDigest 一致。合法静态材料没有实现尚未收敛的 Planner/Factory SPI；报告保留 NOT_VERIFIED，不能作为 T04 可调用插件。

独立审查提出六项意见，已修正并回归；没有声称审查者执行了测试或再次审查修复。测试专用 build-verification 空 JAR 提示沿用 T01，不是产品制品失败。没有安装或启动数据库、中间件、独立验证进程或页面。

## 3. 原验收映射

新增子项使用 T03 后缀；保留原 A/E/V 编号。下表 PASS 仅适用于对应 T03 子项，父项全部仍为 PARTIAL。

| 验收子项 | 前置/输入及控制步骤 | 判定与证据 | 本轮 |
|---|---|---|---|
| A01-S12-01-WP01-04-T03-01 | 有效 ZIP；核实际 digest；另传错误期望摘要 | 合法原字节摘要相同；错误摘要 FAIL 且后续 BLOCKED；E01 报告/材料 | PASS |
| A01-S12-01-WP01-04-T03-02 | 缺文件、重复/大小写冲突、穿越/盘符/UNC/反斜杠、文件目录冲突、symlink | 明确拒绝，无宿主越界文件；E01/E12 真实归档与空临时根断言 | PASS |
| A01-S12-01-WP01-04-T03-03 | 截断、CRC/局部头/目录篡改、假展开大小、夹带压缩字节、预算超限 | FAIL，不依赖 ZIP 头声明大小；E01/E12 | PASS |
| A01-S12-01-WP01-04-T03-04 | 新字节码、重复类/SDK、错误入口、fat/nested/multi-release/native/agent | 对应静态检查 FAIL；入口静态初始化未执行；E01/E12 | PASS |
| A01-S12-01-WP01-04-T03-05 | 一次打开的故障流；读取中取消；EOF 后取消；关闭后检查临时根 | 原字节未完整读取无报告摘要；完整快照保留实际摘要；源关闭、材料移除；E12 | PASS |
| A01-S12-01-WP01-04-T03-06 | 7000 个实际条目、stored ZIP、原路径冲突反例 | 额度内合法归档支持，冲突仍拒绝，清理完成；不作吞吐承诺；E01/E12 | PASS |
| A01-S12-01-WP01-05-T03-01 | 未知 required、声明 optional OMIT_FEATURE、已知 KEYED_STATE 声明 | 未知必需拒绝；可选明确省略；后续阶段 NOT_VERIFIED；E01 | PASS |
| A01-S12-01-WP01-05-T03-02 | 未知 manifest 字段/修订、Definition operatorType 冲突、非法 Schema 形状/语义 | 不放宽 T01；失败位置/阶段明确；E01 | PASS |
| A01-S12-01-WP01-05-T03-03 | 入口类字节存在但 SPI 闭包未确认 | java.spi-closure 始终 NOT_VERIFIED；无加载/构造成功声明；E01 | PASS |
| A01-S12-01-WP01-05-T03-04 | 注解树超 token、跨文档字节超限、能力声明过多 | 预算前置并拒绝，报告不无限放大；E01/E12 | PASS |
| A25-S12-01-WP01-02-T03-01 | 包内/固定宿主合法 ref；网络/file/classpath/越界/循环/缺失目标 | 合法受控引用通过，禁止引用拒绝，无网络解析器执行；E01/E12 | PASS |
| A01-S12-01-WP01-05-MS01 | 全量构建、依赖解析、源码边界、两服务制品 | Java17＋新增静态解析依赖实际运行，原公共模块未污染；E01 | PARTIAL |
| V01/V05 | JSON 报告往返、本地 Schema/字节码组合、双制品回归 | 仅 T03 适用范围；无浏览器/MySQL/Nacos/MinIO 集成事实 | PARTIAL |
| V02/V03/V04、E03/E11 | 类加载/数据库/页面/原操作/事务审计 | 按本轮授权未执行，不以静态报告代替 | NOT_RUN |

失败判定不依赖 HTTP 成功、页面颜色或 mock 检查器。检查输出的 FAIL/NOT_VERIFIED、真实摘要、资源关闭及原回归测试结果才是本轮证据。

## 4. 限制与待接续

1. 完整 Definition 业务字段/端口、Planner/Factory SPI、类链接/构造、页面运行、状态兼容仍未验证；完整 SPI 闭包是 T04 的实际前提。
2. 采用受限 ZIP32、Schema vocabulary/ref/regex 等 profile；合法但超出这些能力的包也会明确拒绝。限制已记录，不暗称支持任意 JAR 或完整 JSON Schema。
3. 协作取消不能抢占无限阻塞的来源 read；T02 适配必须落实超时和不可变材料。进程崩溃/磁盘不可用后的清理需要协调器处理。
4. 本轮没有制造删除失败/断电环境，也没有验证不可信插件执行隔离；清理失败分支保守报告失败，不能将正常清理测试扩大为任意故障资源终结证明。
5. 源码 AST 检查和样例静态初始化断言是有限防线；不宣称证明任意混淆程序安全。

## 5. 下一任务

推荐回到 **T02：真实身份、持久接纳与材料责任**，落实 K2a 身份/空间接入以及可用 MySQL8.0/MinIO 验证环境后，复用本轮 PackageMaterial/报告接口。现有授权不包含本轮启动或安装这些环境。

T04 可在 T03 基础上接续，但必须先解决原 Planner/Factory 的公共类型闭包和 K2b 信任/隔离政策；当前不能用假接口或把静态 PASS 当构造通过。T05 等待 T02/T04 后负责将报告绑定到持久 operation/attempt、精确材料和状态，再推动安装。

具体交接见 [静态校验规范 §8](WP01-T03-static-validation.md#8-t02--t04--t05-交接)。K2/K5/K3b 继续保留，不因本轮完成而自动批准。没有改写历史设计文档、扩展 WP02 或执行 T02–T09 的业务功能。
