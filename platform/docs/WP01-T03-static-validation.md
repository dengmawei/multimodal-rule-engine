# WP01-T03 静态校验接口、profile 与交接

日期：2026-11-25。实现位于包服务内部，不增加微服务，也不修改 T01 公共模型。来源：D14《WP01 实施准入》§4.1–4.4、§5.1–5.2；D09《SDK》§9.1–9.3；V0.3 开工清单 T03；[T01 交付](WP01-T01-delivery.md) §6。

## 1. 实际边界

本用例读取真实 ZIP/JAR/class/JSON 字节，返回静态事实。没有上传接口、持久接纳、目录写入、鉴权、审计事务、类加载、构造或业务执行。`staticChecksPassed()` 仅表示本 profile 的静态检查未发现错误且临时材料已清理，**不表示所有 checks 都为 PASS，更不是 AVAILABLE 或安装成功**。

Planner/Factory 的公共签名闭包尚未收敛，始终报告 `java.spi-closure=NOT_VERIFIED`，不得据此准入 T04 的完整入口调用。定义文件仅核单对象和 operatorType 一致性，完整字段、端口及配置相关语义明确保留给 Planner；它没有被包装成完整 Definition 校验通过。

K2 身份/信任、K5 页面隔离、K3b 墓碑重装仍待决。本实现不改变这些决定。

## 2. 分层与调用

```mermaid
flowchart LR
  Caller[未来 T05 调用方] --> UseCase[StaticPackageValidator 用例]
  Source[T02 只读材料适配 / 本地测试材料] --> UseCase
  UseCase --> Snapshot[ArchiveReader 原包快照及流式摘要]
  Snapshot --> Workspace[宿主私有临时目录]
  UseCase --> Structure[结构与 Definition 身份检查]
  UseCase --> Manifest[T01 ManifestJsonCodec]
  UseCase --> Schema[受限 SchemaChecker]
  UseCase --> Capability[CapabilityChecker 阶段注册]
  UseCase --> Java[JavaMetadataChecker]
  Java --> ASM[ASM 元数据解析]
  Snapshot --> ZIP[Commons Compress ZIP 适配]
  UseCase --> Result[既有 InstallReport + 内部材料/清理结果]
```

| 类型 | 职责与前置条件 |
|---|---|
| `PackageMaterial` | `sourceIdentity` 为调用方提供的来源关联，不是 uploadId/授权证明；`source.open()` 只调用一次，返回流由校验器关闭；可带 expectedDigest |
| `ValidationContext` | 调用方提供真实本次 reportId、宿主控制的已存在私有 tempParent、取消信号；reportId 不冒充持久安装 operationId |
| `ValidationProfile` | 集中配置限额；默认 ID 为 wp01-static-1；实际数值写入 validationEnvironment，不能只比较 profile 名而忽略限额 |
| `StaticPackageValidator` | 同步用例，无 Spring/数据库依赖；可在未来协调器内调用，单次工作数据均为局部变量 |
| `ArchiveReader / Workspace` | 原包快照、归档索引、数值化临时文件、CRC/大小核验和清理；包路径永不作为本地提取目标 |
| `StructureChecker` | 必需引用、前后端资源边界、声明 JAR 集合、单一定义类型一致性 |
| `SchemaChecker` | 本地元 Schema 校验、受限关键字/vocabulary/format/regex/ref、引用闭包与预算 |
| `CapabilityChecker` | 固定宿主阶段注册；未知 required 拒绝；已知后续能力 NOT_VERIFIED；不授予权限 |
| `JavaMetadataChecker` | JAR 和 class 元数据；不使用类加载器、反射构造或插件代码 |
| `StaticValidationResult` | sourceIdentity、可空 InstallReport、聚合 Diagnostic、ClassFact、resourcesReleased；属于管理服务内部结果，不扩展插件 SDK |

调用轮廓是 `new StaticPackageValidator(profile).validate(material, context)`。本轮没有对未经鉴权的 HTTP 暴露该用例。

## 3. 摘要、材料一致性及资源责任

1. 调用方确保来源只读/固定；T02 后续必须提供受保护、不可替换的对象版本，不能只给一个可被覆盖的路径。
2. 打开来源一次，流式复制到校验器创建的随机私有目录，计算原始 ZIP 字节 SHA-256。没有重新压缩、JSON 规范化或解压排序摘要。
3. 只有完整读到 EOF 且源流/输出流成功关闭后才获得完整快照。所有后续检查只读此快照，不再次打开来源。
4. 原字节读取失败、超限或中途取消时 `report=null`，返回关联来源和错误诊断；不将部分字节摘要伪装成 packageDigest。
5. 完整读取后的摘要不匹配、ZIP 损坏或后续取消仍可以返回精确 digest 的失败报告。
6. ZIP/JAR 条目流、随机访问句柄、文件输出均使用结构化关闭；成功/失败/取消最后删除本次自建目录，遍历不跟随符号链接。
7. 清理异常形成 `CLEANUP_FAILED`、`resourcesReleased=false`；不能宣称资源已释放。调用方负责私有父目录的故障清理和进程崩溃后的遗留材料收敛，T03 不创建后台清理服务。

取消是协作式：在读循环、条目及 Schema 遍历边界检查取消和线程中断；不能抢占阻塞的远程 `InputStream.read()`。T02 适配器必须设置读取超时并能关闭/中断实际来源。校验进程崩溃、磁盘损坏、任意不可信宿主写入不是本地 finally 能证明的保证。

## 4. 首批静态 profile

### 4.1 默认资源上界

| 项目 | 默认值 | 执行位置 |
|---|---:|---|
| 原始包 | 64 MiB | 实际流式读取；不信任调用方 size |
| 累计展开字节 | 256 MiB | 外层包和全部 JAR 共用预算 |
| 单条目 | 32 MiB | 声明先筛选，实际读取逐块再核 |
| 总条目 | 8192 | 外层 ZIP/JAR 合计；解析库建立索引前先核中央目录 |
| 路径长度/层级 | 240 字符 / 16 段 | 外层、JAR 和包内 Schema 相对路径 |
| 单 JSON | 1 MiB | 读取前检查；严格 UTF-8、重复键/尾随值拒绝 |
| JSON 深度/数字字面量 | 64 / 256 字符 | generic Definition/Schema parser；manifest 仍用 T01 严格 codec |
| 单 class | 2 MiB | 交 ASM 前检查 |
| JAR 数 | 64 | 含入口 JAR |
| Schema 节点/引用与子 Schema 深度 | 10000 / 32 | 访问闭包预算；循环明确拒绝 |
| Schema 累计原文/JSON token | 默认 8 MiB / 160000 | 分别由 min(expandedBytes, 8×jsonBytes)、16×schemaNodes 得出；包含 default/enum/examples 数据，在 DOM 分配前扫描 |
| 能力声明总数 | 256 | required/provided/optional/requested 合计；报告生成前拒绝超限 |

这是资源准入 profile，不是性能承诺或安全沙箱。展开量是实际消耗量；没有以声明大小或压缩比作为唯一判据。条目可压缩程度不单独决定拒绝，实际展开预算才是硬边界。

### 4.2 ZIP/路径限制

- 只接受单卷 ZIP32 的 stored/deflate；ZIP64、加密、其它压缩法、可执行前缀、尾随材料及无法解释的间隙明确拒绝。
- 中央目录记录数量/范围和磁盘号先核，再核本地头与中央头名称、flags、方法、位置、数据描述符、实际 CRC/展开大小；还核 inflater 确实消费了整个压缩范围，不接受夹带未消费字节。
- 允许的 extra field 限于扩展时间 `0x5455`、NTFS 时间 `0x000a`、Unix UID/GID `0x7875`；其它扩展包括链接/Unicode 重命名/ZIP64 暂不准入。
- UTF-8、NFC 路径；拒绝绝对路径、盘符、UNC、反斜杠、百分号歧义、空段、`.`/`..`、Windows 保留名、冒号/通配符/控制字符、尾部点或空白。
- 同名、大小写折叠冲突、文件与目录冲突、文件作为父目录均拒绝。索引使用父路径集合，单次检查工作量随路径层级增长，不扫描全部历史名称；不依赖 Windows 或 Linux 的实际文件名行为。
- 只接受普通文件/目录；Unix symlink、设备等类型拒绝。所有解包内容写宿主随机数值文件名，不在宿主创建包路径树。

### 4.3 布局、入口与页面

- `manifest.json` 必需；manifest.definition/configSchema 指向实际文件。
- 入口普通 JAR 位于 `backend/`，私有依赖只能为已声明 `backend/lib` 直接子级的 `.jar` 文件；不下载依赖。
- 页面入口为 `frontend/` 内实际 `.html` 文件；包内资源均通过相同路径索引和大小检查。
- 不执行 install/build/npm/页面脚本。不宣称扫描了 HTML/JS 的全部动态资源闭包、远程请求或桥接权限；这些明确 NOT_VERIFIED 并交 T06/T07 的隔离宿主。

## 5. Schema 与能力边界

### 5.1 受限 Draft 2020-12

包内 Schema 文档必须位于 `schemas/` 且以 `.json` 结尾，每个文档根显式声明 `$schema=https://json-schema.org/draft/2020-12/schema`。不按旧 draft 猜测解释。

支持的声明关键字：`$schema/$ref/$defs/$vocabulary`、`title/description/default/examples`、`type/enum/const`、`properties/required/additionalProperties`、`items/prefixItems/minItems/maxItems/uniqueItems`、`minProperties/maxProperties`、数值上下界与 multipleOf、字符串长度/pattern/format、`allOf/anyOf/oneOf/not/if/then/else/dependentRequired`。先对全部 Schema 原文执行累计字节/token 预算，再检查受限声明和引用闭包；通过后每个文档只进行一次 networknt bundled metaschema 校验，启用 fail-fast，避免在预算前重复递归并收集无界错误。

未列出的关键字（含 `$id/$anchor/$dynamicRef/patternProperties/unevaluated*` 等）明确拒绝，不静默忽略语义。支持 vocabulary 为 core、applicator、validation、meta-data、format-annotation；未知 vocabulary 即便声明可选也拒绝，属于本 profile 的保守限制。

- `$ref` 只允许当前文档 JSON Pointer、同目录/向下包内相对路径，或精确固定 URN `urn:gewu:wp01:schema:nonempty-string:1`（宿主内置 `{type:string,minLength:1}`）。该 URN 不是公共值完整 Schema，不允许包覆盖。
- 上级 `..`、绝对路径、网络 URI、file/classpath URI、百分号编码、命名 anchor、缺失目标、循环引用均拒绝。相对路径不直接映射宿主文件系统。
- networknt 只负责本地元 Schema 校验；其资源加载器明确禁用远程访问且只放行确切的官方 bundled metaschema 标识。包的 `$ref` 由受控索引检查器解释，不交给通用 URL 加载器。
- format 只作注解，允许 date-time/date/time/uuid/email/hostname/ipv4/ipv6/uri/uri-reference；不宣称配置已按 format 断言校验。
- pattern 限 128 字符、首尾锚定、单 ASCII 字符或简单字符组，可带一个简单/有限量词；拒绝分组、分支、回溯引用和复杂表达式。完整正则能力未准入。
- `default/examples` 保持注解，不写回配置、不执行 Planner、不转换单位或数值。

### 5.2 能力登记

| 声明 | 静态行为 | 后续拥有者 |
|---|---|---|
| required，未知 | FAIL / UNKNOWN_REQUIRED_CAPABILITY | 不允许继续据此准入 |
| KEYED_STATE_V1、WATERMARK_AWARE_V1、BUSINESS_COVERAGE_V1、BOUNDED_FINALIZE_BEFORE_TERMINAL | 已识别声明；NOT_VERIFIED，不声称已提供 | 部署/Worker 与相关业务契约 |
| PORT_DISCOVERY_V1 | 已识别声明；NOT_VERIFIED | Planner |
| provided | 包的声明，不作为宿主支持集；已知/未知均明确 NOT_VERIFIED | 对应能力验收/加载；未知声明不能用于启用 |
| requested：catalog.read/config.validate/sample.preview | 页面请求，NOT_VERIFIED；其它请求拒绝 | 页面宿主授权/能力实现 |
| optionalCapabilities | 复用 T01 的显式 OMIT_FEATURE；本静态用例不启用任何可选运行/页面能力，报告实际省略 | 后续消费者若选择启用须重新按所属阶段验证 |

格式、SDK/bridge 修订、Java17 等安装期声明由 T01 Manifest 构造约束和真实字节检查共同核定。这里的注册表是最小阶段识别，不是整个 SDK 能力冻结。

## 6. Java 静态事实与不能证明的结论

- JAR 使用同一受限 ZIP reader，共用展开预算；拒绝 BOOT-INF/WEB-INF、多版本目录、嵌套 JAR、native 文件、native 方法、module-info、agent/Class-Path/Multi-Release 等未准入声明。
- 类版本范围 major45–61，拒绝 preview minor；类路径与内部名称一致；全入口/私有依赖集合不得有重复类。
- 禁止 java/javax/jdk/sun 以及 `io/gewu/platform/` 宿主/SDK 保留命名空间副本。
- 显式 Planner/Factory 必须位于入口 JAR；检查 public、具体类、public 无参构造的元数据。
- JAR manifest 必须使用规范大小写 `META-INF/MANIFEST.MF`，拒绝其它大小写变体，防止 JVM 的兼容查找绕过静态声明检查；class 内部名称保留原始斜杠形式核对，不先替换点号再比较。
- ClassFact 记录类名、父类、接口、major/access、public 方法描述和无参构造事实。**不将这些事实解释为 SPI 匹配**。
- ASM 不读取执行代码去执行/验证业务；不链接依赖，不证明 JVM verification、构造安全、方法行为、资源可释放、公共返回类型闭包或状态恢复。

Java 元数据扫描通过后 `java.spi-closure` 和 `controlled-load` 仍为 NOT_VERIFIED。T04 必须先补齐原 SDK 入口签名，不得引入同名假接口绕过。

## 7. 报告与失败传播

顺序：原字节完整性 → ZIP/路径 → manifest → 引用布局 → Definition 身份、Schema、能力、Java 元数据 → 清理。前置检查失败时，依赖项记 NOT_VERIFIED/BLOCKED；独立的内容检查可继续汇集事实。每个失败检查保留根错误，避免缺 manifest 派生大量“字段缺失”。

| 情况 | 表达 |
|---|---|
| 未读完原包 | 无 InstallReport；结构化 MATERIAL_IO/RAW_LIMIT/CANCELLED，保留来源关联 |
| 摘要不符 | 实际摘要的报告，integrity FAIL；后续 BLOCKED |
| manifest 字段错误 | 复用 WireException 的 code、JSON Pointer，补实际 manifest 路径 |
| 非法路径 | 不回显不可信原始路径，不把它硬塞进合法 PackagePath；以 UNSAFE_PATH 定位归档阶段 |
| Schema/能力错误 | 包内文件/Pointer、明确错误码；不静默退为旧语义 |
| 中断/资源不足/解析异常 | FAIL；没有 AVAILABLE、SUCCEEDED、目录代次或假 operationId |
| 未实现/后续阶段 | NOT_VERIFIED，有具体原因；不折算为 PASS |
| 清理失败 | cleanup FAIL、resourcesReleased=false，交宿主补偿处理 |

报告用既有 `TransportJsonCodec` 输出；样例由真实测试执行生成，见 `evidence/t03/fixtures/`。内部 ClassFact 和来源身份由 T05 在自身持久记录中关联，未扩大公共 InstallReport 字段，也没有把匿名本地材料包装成持久接纳。

## 8. T02 / T04 / T05 交接

| 接收方 | 必须补齐 | 可以复用 |
|---|---|---|
| T02 | 真实鉴权/空间/用途引用、可靠材料身份和不可变对象版本、读取超时、对象保留；没有授权时不能开放默认管理员 | PackageMaterial 一次只读流和 expectedDigest |
| T04 | 原 SPI 类型闭包、信任政策与隔离进程、实际链接/构造/资源释放；重新绑定同一精确摘要 | 静态 InstallReport、类事实；不得把 NOT_VERIFIED 作为准入证据 |
| T05 | 持久 operation/attempt/授权和报告关联、结果未知查询、取消/故障接续、失败材料策略 | 同步静态用例；只能在正确持久状态下调用 |
| T06/T07 | 页面来源隔离、完整静态资源服务、桥接、权限和动态请求限制 | 精确摘要绑定的前端入口声明及路径检查事实 |

T03 调用结束即释放私有快照，不向 T04 转交已删除的临时路径。后续消费方必须从受保护的原材料重新取得同摘要内容，或者在未来明确的用途租用协议内管理材料；不能偷偷延长本次临时材料责任。

## 9. 依赖核对

仅包服务新增 Commons Compress 1.28.0（Apache-2.0）、ASM 9.11.1（BSD-3-Clause）、networknt 3.0.9（Apache-2.0）；公共契约/SDK 没有新增第三方依赖。Schema 与 Jackson3.1.8 沿用 T01 组合；实际树中的 commons-io 为2.20.0。未接入数据库、对象存储或注册中心。

2026-11-25 核对：[Commons Compress ZIP/API](https://commons.apache.org/proper/commons-compress/apidocs/org/apache/commons/compress/archivers/zip/ZipFile.html)、[安全公告](https://commons.apache.org/proper/commons-compress/security.html)、[ASM 官方版本记录](https://asm.ow2.io/versions.html)、[networknt Schema retrieval](https://github.com/networknt/json-schema-validator/blob/master/doc/schema-retrieval.md)。具体 networknt3.0.9 的离线默认和 allow/fetchRemoteResources API 同时核对了本地 sources.jar；不是只按 master 文档推断版本行为。官方版本资料和本次构建/测试分别证明来源与实际集成，不承诺无所有未知漏洞。
