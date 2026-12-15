# WP01-T03 实施台账

2026-11-25；仅静态检查，沿用 T01 工程与公共契约。历史设计不修改。

## 执行顺序

1. 真实 ZIP/JAR/class/Schema 材料生成器及失败用例，记录 RED。
2. 只读材料快照、额度与路径/归档检查；严格 manifest、Schema 与能力检查。
3. Java 元数据检查、报告编排与未验证范围；补故障及清理测试。
4. 独立只读审查、回归、全量 Maven verify、证据及 T02/T04 交接。

## 实施裁定

- 原文 D14 §5.2、D09 §9.3 与 T01 delivery §6 为检查边界；Java17 以用户确认和 T01 实现为准，旧文 Java21/25 示例不生效。
- 不完整材料没有完整摘要：内部结果允许没有 InstallReport，返回材料身份及结构化诊断；不修改公共 InstallReport 必需 digest 的语义。
- 材料只打开一次，复制到校验器拥有的随机私有目录并计算原字节摘要；此后只检查该快照。条目内容使用宿主生成文件名，永不使用包路径作为宿主提取路径。
- SPI 未闭合、定义完整业务语义、页面执行/授权、状态恢复不在本阶段证明范围，显式 NOT_VERIFIED。
- profile 为首批受限实现，不是 SDK 全面冻结；不能把静态无错误等同于安装完成。
- 本工作区无 Git 仓库，不创建工作树或提交；不覆盖 T01 原证据。

## 过程记录

- 已读取 T01 实现、D14 §4–5 和 D09 §9，确认六模块工程及严格公共编解码器可复用。
- 真实材料测试先行，01-red 记录缺少实现类型的失败；02-implementation 发现测试生成器把反斜杠改成斜杠，保留 Unix raw name 后正确覆盖该反例。
- 实现快照/归档、Schema/能力及字节码检查，03-boundaries 和04-first-verify 通过。
- 按 executing-plans/requesting-code-review 完成一次独立只读全量审查；修正6项问题，复现日志05/06，回归07。报告规模另补回归08。
- 受限 Schema 的累计 bytes/tokens 预算包含 default/enum/examples；不将任意 JSON 数据排除在资源责任之外。路径索引改为父前缀集合，压缩流核 inflater 的实际消费。
- 最终全量命令和交付统计写入 platform/evidence/t03；不覆盖 T01 原证据。
- 最后核对引用策略，11-pointer-red 复现底层 JSON Pointer 对 ~2 的宽松解释；复用 T01 Pointer 约束拒绝，合法 ~02 正例保留。12-final-verify 为最终全量证据；10 是命令参数错误而非测试结果。
