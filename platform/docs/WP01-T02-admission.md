# WP01-T02 身份、空间与持久接纳接口

2026-11-26。本文描述本次实际实现；公共 SDK、历史设计文档不作重新冻结。

## 1. 已确认边界及工程结构

- 用户确认：受控隔离测试账户；一组织一空间；组织内按账户权限共享；Java 17、MySQL 8.0/InnoDB、MinIO、微服务和 Mapper.xml。
- 包服务拥有接纳、材料占用及审计权威记录。工作台只是受限 HTTP 适配，不连接包服务数据库，不生成可信 actor。
- 当前是原包接纳；没有安装协调、目录登记、AVAILABLE、插件加载、页面、Planner 或 Worker。
- 未批准的 K2b、K5、K3b 保持原状态。测试身份不代表生产身份接入已验收。

| 路径（package-service 下） | 职责及依赖 |
|---|---|
| admission/api | 有界请求读取、严格公共 DTO 编解码、认证调用、错误映射 |
| admission/application | 接纳/核验/只读材料用例；依赖领域端口，不调用厂商 API |
| admission/domain | 接纳快照、存储端口、审计主体；不是插件 SDK |
| admission/security | 受控测试凭据验证、账户权限、tenant/org→space 映射 |
| admission/persistence | MyBatis、同库事务和父记录锁；SQL 在 mapper/AdmissionMapper.xml |
| admission/storage | 显式桶/前缀的 MinIO 适配 |
| admission/config | 显式启用和仓库外配置装配；启动不执行 DDL |

工作台实现位于 `workbench-service/.../admission/AdmissionProxy`。六个既有 Maven 模块不变；公共契约、SDK 不依赖框架或数据库。当前未接入 Nacos、Redis、Kafka、ClickHouse。

## 2. 身份与空间

### 2.1 测试身份

仅在显式 `t02-isolated-test` profile、`gewu.t02.enabled=true` 且外部配置完整时启用。默认没有 T02 HTTP 接口、DataSource 或管理员。

账户采用随机高熵 opaque bearer；服务端只保存 SHA-256 凭据摘要、到期时间和明确授权。哈希不是针对人类口令设计的密码存储方案。缺失、错误、过期凭据返回 401；无动作权限、跨租户/组织和冒用 actor 返回 403。

直接调用包服务需要已验证用户凭据。工作台保留用户 `Authorization`，另外添加配置中的服务凭据 `X-Gewu-Service-Authorization`，覆盖浏览器同名头。包服务分别验证 USER/SERVICE 类型及目标组织 DELEGATE 授权；所有修改审计保留发起用户和可选服务主体。

首批授权表由仓库外配置权威维护，无账号中心、SSO、动态组织管理。配置在启动时载入；凭据每次调用及材料流读取检查到期。变更成员/撤销凭据需要替换配置并重启服务，不声称已实现在线撤销。

### 2.2 一组织一空间

`tenantId` 和 `orgId` 都参与边界；同名 org 在不同 tenant 不共享数据。

`spaceId = "space-" + SHA256(长度前缀 tenantId + 长度前缀 orgId)`，长度按 Java 字符串计；Identity 只允许既有 ASCII token。该映射稳定且无拼接歧义，不产生独立空间管理产品，也不提供权限。调用方提交 spaceId 后仍须匹配已验证账户的组织授权。

| 权限 | 含义 |
|---|---|
| UPLOAD | 建立自身上传请求并提交原内容 |
| READ | 同组织操作查询、已接纳材料读取；不要求是创建者 |
| MANAGE | 核验未知写入、取消尚未开始对象写入的请求、限定清理、查询未释放材料占用 |
| DELEGATE | 服务可转发该组织内用户调用；不能独立变成用户或越过用户权限 |

上传重传仍属于原发起账户，防止另一个账户改写他人的请求责任。对象不做跨空间物理去重；同摘要不自动授予访问权。

## 3. 接纳接口及成功含义

接口前缀 `/api/t02`；工作台只代理这些固定路径，不接收任意上游 URL、不跟随重定向。原请求身份由调用方保留，超时后重试相同 begin 或查询已知 operationId。

| 方法/相对路径 | 输入与权限 | 成功含义 |
|---|---|---|
| POST /uploads | UploadRequest；UPLOAD；action=PACKAGE_UPLOAD | 202 UploadAccepted：接纳责任和审计已提交；尚无完整原包 |
| PUT /spaces/{space}/operations/{op}/content | 原始字节流；UPLOAD＋原账户 | 200 OperationSnapshot；可能 RUNNING 或 SUCCEEDED，必须读 status |
| GET /spaces/{space}/operations/{op} | READ | 查询该接纳操作的持久事实 |
| POST .../{op}/reconcile | MANAGE | 核验原对象后完成，或保留 RUNNING；不是重新上传 |
| GET .../{op}/material | READ | 校验摘要/大小后的原字节；流关闭释放占用 |
| GET .../{op}/uses | MANAGE | 最多100个未释放占用及 truncated 标志；内部运维描述，不扩展插件 API |
| POST .../{op}/cancel | MANAGE | 只允许 AWAITING_BYTES→FAILED；已有写责任不能被取消丢弃 |
| POST .../{op}/cleanup | MANAGE | 只清理 FAILED/已进入清理的无占用责任；不删除已接纳原包或审计 |

所有公共 DTO 通过既有 `TransportJsonCodec`。未知字段、显式非法 null 和错误类型拒绝；`expectedSize` 是十进制**字符串**，沿用 T01 的 int64 传输表达。例如：

```json
{
  "identity": {
    "spaceId": "由可信组织授权得出的空间ID",
    "actorId": "已验证账户ID",
    "action": "PACKAGE_UPLOAD",
    "requestId": "客户端生成并保留的请求ID"
  },
  "expectedSize": "1024"
}
```

可选 expectedDigest/expectedSize 不提供时省略，不能发送显式 null。示例身份文字用于解释，实际必须符合 Identity token。

JSON 请求最多64 KiB；原包最多64 MiB，读取实际字节计算 SHA-256，不只信 Content-Length。限额是首批 profile，不是吞吐承诺。T02 不解包、不执行代码；空包或不合法 ZIP 也可能完成原材料接纳，格式/入口问题由 T03/T04 负责。

接纳内部 READY 映射为该操作 SUCCEEDED，返回的 packageState/catalogGeneration 均缺省；绝不是安装成功或目录可用。没有发布或自动换包。

## 4. 持久责任与故障窗口

### 4.1 记录和事务

| 记录 | 权威数据 | 修改条件 |
|---|---|---|
| wp01_t02_admission | tenant/org/space、原账户/请求、期望/实际摘要、大小、attempt、对象键/版本、状态、revision | 同一父记录 FOR UPDATE＋revision条件更新 |
| wp01_t02_material_use | useId、actor、holderId、purpose、released | 锁定父责任后取得/释放；取得身份在调用前生成 |
| wp01_t02_audit | 事件ID、作用域、operationId、用户/服务、动作/阶段、投影状态 | 与对应业务变更同库事务提交 |

数据库唯一键为 `(spaceId, actorId, action, requestId)`；读写还绑定 tenantId、orgId、spaceId。二进制排序规则避免身份大小写被数据库折叠。账户没有 REFERENCES 权限，采用应用事务维护父子关联；禁止绕过包服务写权威表，没有删除父记录接口。

DDL 位于 `db/migration/V001__wp01_t02.sql`；V002只为本次早期试验表补充 holder/purpose，执行前检查列元数据。脚本不建数据库、不改其它表、不自动在应用启动执行。新表直接使用 V001；不能在已有 holder 列时再次执行 V002。

### 4.2 状态与中断行为

```mermaid
stateDiagram-v2
  [*] --> AWAITING_BYTES: 请求+审计提交
  AWAITING_BYTES --> STORING: 内容校验+唯一写意图提交
  AWAITING_BYTES --> FAILED: 中断/不符/显式取消
  STORING --> READY: 对象回执及材料责任提交
  STORING --> STORING: 写入结果未知/原键暂不可达
  FAILED --> CLEANING: 无占用+清理意图提交
  CLEANING --> CLEANED: 清理完成事实提交
```

1. 原流先复制到平台私有临时工作目录，按实际字节计算摘要/大小。请求中断不会声明完整接纳。
2. 数据库事务声明唯一 attempt 和对象键，并写 OBJECT_WRITE_INTENT；意图未提交不调用对象存储。
3. 只有获得新 attempt 的调用方可写。竞争调用核对实际内容后返回原状态，不能再次发起对象写入。
4. 对象写成功、DB更新失败：保留 STORING 和原键，reconcile 重新读取全部原材料、核对摘要/大小，再完成原责任。
5. DB已提交但响应丢失：查询原操作；首个 begin 响应丢失时重试相同 RequestIdentity，返回原ID。
6. 原对象暂不可达或404不证明旧写入已终止。保持未知责任，不换键重试、不自动删除；可再次核验。若材料一直未出现，需后续取得原写入已终止的明确证据，当前没有自动接管/放弃接口。
7. 审计意图无法提交则同事务回滚；远程投影不可用不会撤销已提交业务事实。AuditProjector 只有在 Sink 返回后才标投影；Sink 必须表示可靠接管，按 eventId 幂等。尚未接入真实远程审计存储。

### 4.3 MinIO 实测限制

实际服务器未遵循本次请求的 If-None-Match 覆盖拒绝，因此**不把该头或 HEAD 检查称为原子创建保证**。平台不可变性依靠 MySQL 独占写授权、宿主生成唯一键和不重试未知写；HEAD 只防御误调用。64 MiB以内采用单 PUT，避免引入未完成 multipart 责任。

外部绕过平台凭据直接改对象不在此机制能防止的范围内；每次读取在返回任何字节前完整核摘要，发现变更会拒绝。ETag只是读取条件，不能替代 SHA-256。存储接口保留产品隔离，未更换或升级用户 MinIO。

## 5. T03 材料接续、占用和清理

`AdmissionService.material(...)` 返回既有 PackageMaterial：原 operationId、精确摘要、延迟打开的只读源。创建描述和真正 open 都检查权限；open取得持久占用，再读取对象到独立私有文件核验，才交给消费者。T03仍打开一次、负责关闭流。

useId 在调用 acquire 前生成，holder 是当前读取实例，purpose=RAW_MATERIAL_READ。相同身份取得/释放幂等；已释放 use 不能复活。acquire提交结果未知仍按原useId尝试释放。close 的本地资源关闭与数据库释放分别记录，释放失败可以再次close重试。

进程硬退出或持续数据库故障留下的 use 可通过受权接口查询；没有仅凭超时/TTL清引用的能力，也没有通用强制释放接口。当前保守保留，不能将失联持有者自动回收验收标为通过。后续T08需承接明确终止证据和完整用途生命周期。READY材料有接纳责任，即使没有活跃读流也不允许在T02删除。

仅失败且无责任引用的材料进入清理；每次操作绑定精确键，重复清理幂等。数据库操作及审计记录保留。没有整桶扫描删除、跨空间共享删除或后台自动过期清理。进程崩溃遗留的私有临时目录只可在确认拥有进程结束后按明确目录清理，不运行全局扫盘。

## 6. 配置与执行

模板见 `docs/config/t02-*.properties.example`。凭据模板只有占位符，不含任何真实 secret。

本机外部配置目录：`C:/example/config/wp01-t02`，限制当前Windows用户访问。原始用户凭据文件保持不动，仓库根 `.gitignore` 将其排除；不要复制进源码、构建日志或报告。

```powershell
# 普通 verify 不连接外部存储；加此 profile 才执行明确授权环境的集成项。
& 'C:/example/tools/apache-maven-3.9.10/bin/mvn.cmd' -B -ntp `
  -gs platform/build-support/maven-central.settings.xml `
  -s platform/build-support/maven-central.settings.xml `
  '-Dmaven.repo.local=C:/example/maven-cache' `
  '-Dt02.connections=C:/example/config/wp01-t02/connections.properties' `
  -f platform/pom.xml -P t02-external verify
```

按 README 先指定 Java17 和当前进程 MAVEN_OPTS。外部集成profile不存在配置或无法连接时失败，不跳过、不降级为内存库。测试代码限定目标库、三张平台表及指定桶/前缀；不提供自动安装数据库的能力。

真实HTTP检查：

```powershell
python platform/build-support/t02-smoke.py `
  --java C:/example/tools/jdk-17.0.19.10-hotspot/bin/java.exe `
  --external-directory C:/example/config/wp01-t02
```

脚本只启动两个已构建应用JAR，监听localhost随机端口，生成短期隔离账户配置；不安装或启动中间件。结束后只终止自身进程，保留接纳材料和审计证据。没有创建Vue前端。

## 7. 对后续工作包的交接

- T03：直接消费受保护 PackageMaterial，保持未验证项及结构化报告；真实集成已使用原T03合法包样本。
- T04：需先确认执行信任和SPI闭包；此处身份及字节接纳不授权插件加载或执行。
- T05：使用原操作、精确摘要和原材料引用；安装attempt/报告/目录是独立责任，不能重命名当前READY冒充AVAILABLE。
- T08：承接目录引用与接纳引用转换、失联读取持有者的终止证据、完整移除/恢复材料保护。当前不伪造目录代次或GRAPH/RUN引用。
