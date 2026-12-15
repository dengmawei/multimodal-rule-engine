# WP01-T04：可信插件入口验证实施说明

2026-11-26。本文记录实际内部接口与验证边界，不冻结全部 SDK，不替代安装协调或目录状态。

## 1. 用户确认与入口范围

用户已确认 [T04-D1/D2](WP01-T04-entry-decisions.md)：仅内部审核可信插件；管理员按精确 `(spaceId, packageDigest)` 许可；独立 Java 17 进程隔离故障。相同 OS 账户不是恶意代码安全沙箱，不能保证阻止读取宿主文件或联网。

验证器只链接真实 SDK 类型、检查方法与无参构造器、初始化并构造 Planner/Factory。**不调用** `validateConfig`、`resolve`、`create`、Operator 回调，也不反射调用未声明的 Planner/Factory.close。构造器不得创建业务线程、连接、子进程或需生命周期释放的责任。

## 2. 实际模块与调用链

```mermaid
flowchart LR
  CO[包服务调用方\n持久 attempt/权限/原材料引用] --> MP[MaterialPreparer\n同摘要快照与原 T03 静态检查]
  MP --> TP[TrustedPluginPolicy\n空间与精确摘要许可]
  TP --> CE[ControlledEntryValidator\n宿主生成 JAR 文件名与大小/摘要]
  CE --> PS[ProcessSupervisor\n本地进程凭据/查询/取消]
  PS --> JVM[独立 plugin-verifier JVM\n仅 SDK/公共契约类路径]
  JVM --> CR[类型来源/构造/加载器关闭报告]
  CR --> PS
  PS --> CO
```

图中调用方的持久安装 attempt、目录和审计协调由 **T05** 承接，尚未在本次内部适配器中冒充实现。T02 的真实原材料接纳保持原有语义，T03 原报告仍保留静态阶段的 `NOT_VERIFIED`。

| 模块 | 已实现责任 | 不具有的责任 |
|---|---|---|
| contracts / operator-sdk | 公共事件/端口、规划结果、状态声明与真实入口 SPI 类型闭包 | Worker、托管状态实现、Planner 业务调用、完整 SDK 冻结 |
| package-service/loading | 静态快照、许可检查、受控 JAR 准备、验证会话及本地材料占用 | 身份系统替代、安装 AVAILABLE、取消原上传、直接改目录 |
| plugin-verifier | 纯 JDK＋contracts＋operator-sdk；子进程入口、内部 IPC、宿主进程适配器 | Spring/Cloud、MyBatis、MinIO、数据库账号或业务 RPC |
| build-verification | 双服务制品检查及独立验证器运行目录的真实启动测试 | 生产部署或中间件安装 |

`ProcessSupervisor` 是宿主内部适配器，不是插件公共 API。`ControlledEntryValidator` 不暴露 HTTP 接口；调用方必须先验证身份、空间权限，并持有原材料的持久用途引用。

## 3. 新增公共类型的准确范围

| 类型 | 实际表达及限制 |
|---|---|
| EventRecord / OutputRecord | 输入事件身份与输出意图区分；输出不自造传输 eventId |
| RecordChange / Quality | append、upsert、删除墓碑、add/retract 的显式身份；删除接收能力单独声明；未知质量不变为有效质量 |
| EventContract / PortContract | 字段类型/单位/空值、键编码、时间精度、变化语义、端口方向/基数/派生条件；不替代全图组合校验 |
| ValidationResult / PortShape / InputContracts | 成功由诊断导出；稳定端口、不同来源边与基数信息保留；不丢弃同端口多个输入 |
| ResourceSnapshot / ResolveContext | 固定字典、关系、日历和外部资源描述的内容摘要；仅公共值和逻辑权限描述，无连接和密钥 |
| ResolvedNode / NodeRequirements | 固定节点/包/配置、输出契约、状态声明、分区/时间/顺序/异步/发布/预算需求；宿主仍须复核所有 profile 与能力 |
| StateDescriptor / StateAccess | 节点和键语义、公共值编码引用、业务 TTL 与上界；句柄访问必须由未来宿主执行轮次检查；本次没有托管状态实现 |
| OperatorContext | 固定身份/配置/声明句柄；动态 current() 仅在合法业务回调可访问；本次不提供假的运行时上下文 |
| OperatorPlanner / OperatorFactory / Operator | 保留原候选签名和真正返回类型；没有空壳替代 ResolvedNode 或删减 create/resolve 来过编译 |

采用 SDK 专题 §5.2–5.3、§6.2–6.3、§7.1；配置与事件值复用 T01 实现。基础状态编码仅声明平台公共值编码引用；随包 Codec、定时器、严格异步执行器、coverage 联合事件等可选能力没有因这些类型出现就获准执行。

本次新增节点/事件类型用于 **Java SPI 类型闭包**；没有同时扩展它们的全部远程 JSON 编码、规划缓存或语义解析。`NodeRequirements` 中的 profile 身份属于声明，未知或尚未支持的 profile 必须由对应阶段拒绝，不能从名称推断已实现。`StateAccess` 的返回句柄也不证明运行时已有此能力。

## 4. 许可、材料与准备

`TrustedPluginPolicy.read(InputStream)` 读取管理员控制的 UTF-8 清单，每行 `精确空间ID sha256:64位小写摘要`；允许空行及整行注释，拒绝通配符、重复项、无效行和超过 64 KiB 的内容。一次解析失败不部分采用。流由调用方关闭，默认 `denyAll()`。

许可文件应置于仓库外；不能由上传请求、自定义页面、actorId 字段或包 manifest 提供。已确认许可机制不等于任何现有包均获准；测试只许可本轮明确编写的真实夹具摘要。未创建面向任意包的宽泛许可。

`MaterialPreparer` 只打开原材料一次，计算真实原 ZIP 摘要，基于私有快照调用既有 T03；失败及取消清理材料。`PreparedMaterial` 的读流阻止快照提前销毁，关闭成功后幂等。

材料同时保存实际 `ValidationProfile`；进入加载前要求完全一致，不能将默认 class/Schema 限额下通过的结果复用于更严格 profile。请求、子进程结果和进程凭据均绑定 `wp01-entry-1 + wp01-static-1 + 全部实际限额` 的摘要；内部 Wire 当前修订为 2，拒绝旧修订，不猜测缺失字段。

`ControlledEntryValidator.start` 要求调用方独占的空目录。它验证许可，重新读取同摘要快照，以宿主生成的 `library-N.jar` 写入有限材料，再构造带每个 JAR 摘要/大小的请求。包内路径不会成为系统目标路径。它持有本地快照占用直到进程终结已证明且本地清理完成。

**本地快照占用不是 T02 数据库用途引用。** T05 启动前必须另外建立稳定 holder/useId 的持久引用并保留至终结；T02 流读取时的临时引用不能代替整个验证 attempt 的占用。

## 5. 进程协议与终结证据

```mermaid
sequenceDiagram
  participant C as 包服务协调者
  participant S as 本地进程监督器
  participant J as 独立验证 JVM
  C->>S: 固定 attempt/space/digest、SDK摘要、JAR清单
  S->>S: 有界 request.bin＋launch.intent
  S->>J: 固定Java程序；清空业务环境变量
  J->>J: child.hello，等待执行门；宿主截止保护
  S->>S: 持久 PID＋startInstant
  S->>J: execute.gate
  J->>J: 校验SDK/JAR，检查类型，初始化/构造
  J->>J: 关闭加载器，记录新增存活线程
  J-->>S: 独立 result.bin
  S->>S: 验证绑定＋实际进程终结/退出码
  S-->>C: 报告事实与终结事实分别返回
  C->>C: T05负责持久裁决和释放原材料用途
```

- 内部消息使用有界、带修订的二进制文件，不使用 Java 对象序列化，不解析插件 stdout。stdout/stderr 当前直接丢弃，防止无限输出积压；错误返回受控分类，不搬运插件异常中的潜在敏感数据。
- JAR 数量最多 64、单 JAR 32 MiB、合计 256 MiB；与 T03 的原包/展开预算共同约束。这是验证 profile，不是吞吐承诺。
- 子进程仅继承必要 Windows 系统路径变量；不传 DB、S3、认证凭据或 JVM 注入选项。`-Xmx96m` 和 1 秒至 5 分钟可配置截止是当前验证器限制，不声称是完整 OS 资源配额。
- 父进程持久 PID 和启动时间后才打开执行门。进程身份缺失时返回 UNKNOWN，不仅凭 PID 或心跳杀进程。子进程自身的截止线程能终止无限构造或关闭阻塞。
- 同目录/同请求重试查询原进程；内容不一致拒绝。不因查询超时自动启动第二份。
- 构造失败、类型不符、链接失败、材料变化、SDK 不符、观测到构造线程泄漏均不能产生合格结果。终止违规进程不把 FAIL 改为 PASS。
- 构造时 TCCL 切换到插件加载器，结束后恢复，允许合法私有资源/provider 的发现；这仍不构成安全沙箱。
- 本地协调者重建后可查原进程或取消。已退出但丢失实际退出码证据时保守返回 `TERMINATED_UNCONFIRMED`，即使 result.bin 写了 PASS 也不判验证成功。

| 状态 | 验证成功 | 可否据此证明该 JVM 终结 |
|---|---|---|
| RUNNING / UNKNOWN | 否 | 否；保留材料 |
| COMPLETED＋匹配 PASS＋符合退出码 | 仅入口检查范围内是 | 是 |
| COMPLETED＋FAIL | 否 | 是 |
| CANCELLED / TIMED_OUT | 否 | 只有实际确认原 JVM 不再存活后才返回终结为真 |
| LAUNCH_FAILED | 否 | 仅 OS 创建进程确实失败且记录成功；不等于任意启动异常 |
| TERMINATED_UNCONFIRMED | 否 | 原 JVM 已结束，但成功退出事实不足 |

本地 receipt 只适用于指定宿主故障域。宿主不可达、磁盘丢失、记录损坏或进程身份无法核实不等同于已释放。它不是安装数据库、全局租约或安全审计存储。进程观测不能证明构造器从未执行外部 I/O；连接副作用仍列为 NOT_VERIFIED，可信审核必须约束此行为。

## 6. 构建制品与部署交接

`mvn verify` 生成 `plugin-verifier/target/runtime/`：

```text
runtime/
  plugin-verifier-0.1.0-SNAPSHOT.jar
  lib/contracts-0.1.0-SNAPSHOT.jar
  lib/operator-sdk-0.1.0-SNAPSHOT.jar
```

包服务通过 `RuntimeLayout` 显式指定 Java 和以上三个路径；子进程类路径只含这些制品。不能使用包服务全部依赖，也不能把 Boot 嵌套 JAR URL 当作普通文件路径。开发模式默认推导只接受展开目录或普通 JAR，部署必须配置独立运行目录。SDK摘要覆盖实际 contracts 与 SDK 字节，子进程再次核对。

本次不安装中间件、不创建部署配置、不增加第三个业务微服务。实际运行目录中的 JAR 已纳入独立进程制品测试。

## 7. T05 必须承接的责任与未覆盖项

1. 静态检查前持久建立 VALIDATING/attempt，安装幂等、目录前置代次及审计仍归包服务数据库。
2. 从认证身份得到空间；从管理员外部配置得到许可。绑定本次政策修订，不能让包输入决定许可。
3. 先获得 T02 原材料持久用途引用和稳定本地目录定位，再调用 T04；按精确 attempt、摘要、SDK/profile 及目录代次裁决报告。
4. 报告和终结证据持久保存成功后才关闭本地 Session；原材料 DB use 独立、幂等释放。结果未知时继续原操作。
5. T04 已验证本地进程与材料适配。两服务＋MySQL＋MinIO 的安装协调故障验证属于 T05/B1，当前不标通过。
6. 不可信插件、跨主机强隔离、生产认证、页面执行、业务计算、状态恢复、完整变化时间 profile 和任意构造副作用证明均未交付。

K5 页面隔离、K3b 墓碑重装等仍保留原决策状态，不因 T04 类型或构造验证而自动获批。
