# WP01-T08-C 算子包移除清理与墓碑

日期：2026-11-27。实现边界：管理 API、持久移除协调、既有页面关闭协议与历史证据保护。未新增移除按钮、规则图或运行时能力。

## 1. 与 T08-B 的衔接

原目录 operation、packageDigest、验证 attempt、资源清单和包类型绑定保持原身份。新增 `package_removal_operation` 是包服务内部持久控制操作，不是新的安装体系。

|事实|依据与所有者|
|---|---|
|移除接纳|包服务原材料锁内：目录代次、移除门、页面撤销和最小审计同事务|
|验证资源已释放|所有历史 `package_validation_attempt.resources_released`，继续由原验证宿主结算|
|读取已结束|原 `package_resource_read` 持有者及流关闭/已有恢复协议|
|页面引用已释放|原 grant 已撤销且无读取；复用既有 release 及审计|
|目录引用可释放|原 CATALOG use、持有者、成功历史与不可变索引匹配|
|材料已删除|精确 objectKey/version 定位；真实缺失确认后提交墓碑|

移除管理员与原安装管理员可以不同。不能把当前目录 actor 当作原 CATALOG 的持有者；也不能以最新 attempt 的资源释放代替检查所有历史 attempt。

## 2. 状态与事务边界

```mermaid
stateDiagram-v2
  [*] --> DRAINING: 代次校验/持久请求/撤销页面/审计
  DRAINING --> DRAINING: 验证资源、读取、页面或其他用途未结算
  DRAINING --> DELETING: 全历史资源已释放且无其他用途
  DELETING --> DELETING: 网络失败/对象仍存在/提交未知
  DELETING --> REMOVED: 精确对象缺失确认和墓碑事务
  REMOVED --> REMOVED: 原请求重试/查询
```

排空期间，AVAILABLE 原子转为 DISABLED，目录代次加一；原 DISABLED/REJECTED 保持验证结果状态。单独的移除状态为 DRAINING，避免改写 T08-B 原宿主的终态清理算法。原安装仍处 UPLOADED/VALIDATING 时返回 `VALIDATION_OPERATION_ACTIVE`；先完成或按既有取消协议结算它，再发移除请求。没有隐式取消或强杀。

全历史验证资源、页面用途、读取和其他引用归零后，在同一事务释放 CATALOG、材料 READY→CLEANING、目录→REMOVING、移除→DELETING，并记录删除意图。对象删除不占用数据库事务。确认缺失后，材料→CLEANED、目录→REMOVED、操作→REMOVED 和审计同事务提交。

原上传查询的成功接纳事实不因材料后来释放而变成失败；失败上传清理仍保留失败。上传 SUCCEEDED 不等于原材料仍可读取，当前可用性由用途门、材料状态和目录/移除查询决定。

未知结果始终保留原操作。删除前持久意图失败不能删对象；删除后墓碑事务失败不能声称完成。重启继续查询/删除同一不可变对象，不创建新移除请求掩盖未知。

## 3. 新用途门与排空

所有用途登记通过原材料锁和 XML 中的持久移除门。不同上传身份、请求别名或重验不能绕过已移除的同空间摘要绑定。不同空间不因相同摘要自动受到限制；原材料中同摘要的其他上传对象不连带删除。

接纳移除撤销 ACTIVE 页面授权，设置只读，但不改写 READING，也不清空引用。已有资源流按原责任结束；后续请求不能重新加载资源。协调器只释放已撤销且读取已结束的页面用途，工作台通过原查询/关闭流程进入 CLOSING/CLOSED。旧页面晚到的释放调用仍是幂等结算，不会恢复授权。

`activeUses` 的 100 条展示上限不是清理依据；删除前使用数据库完整计数。未知类型的合法用途也阻止删除。没有强制丢弃用途的接口，没有 TTL 到期即认为读取结束的捷径。

## 4. 接口

接口复用 `/api/t08` 路由前缀以保持既有客户端兼容；新数据库与配置名称均使用业务命名。

|接口|权限|含义|
|---|---|---|
|POST `/api/t08/spaces/{space}/catalog/{digest}/remove`|MANAGE|接纳原请求，202 不是删除成功|
|GET `/api/t08/spaces/{space}/removal-requests/{requestId}`|READ，原账户及服务持有者|原请求结果未知后的查询|
|GET `/api/t08/spaces/{space}/removals/{operationId}`|MANAGE，同空间|管理员查看排空/删除进度|

请求：`{"requestId":"...","expectedGeneration":"...","reason":"..."}`。代次使用十进制字符串；reason 非空、最多 512 字符、无控制字符。主体从验证后的身份上下文获取。

返回：operationId、requestId、spaceId、packageDigest、catalogOperationId、expectedGeneration、acceptedGeneration、status、pendingCode。不给前端对象 key、凭据、版本定位或私有错误堆栈。

幂等键是空间＋账户＋请求；原服务持有者必须一致。同请求不同摘要/代次/原因返回 REQUEST_CONFLICT。不同请求并发移除同绑定返回 REMOVAL_ALREADY_REQUESTED，不生成第二条删除责任。

|诊断|解释及操作|
|---|---|
|CATALOG_GENERATION_CONFLICT|刷新目录，不能静默使用旧代次|
|VALIDATION_OPERATION_ACTIVE|查询或取消原验证，待终结后重试移除|
|VALIDATION_RESOURCES_PENDING|等待原宿主完成全部验证资源清理|
|PREVIEW_RELEASE_PENDING|等待页面/真实流结算；必要时按已有读恢复协议处理|
|MATERIAL_REFERENCES_PENDING|其他用途仍持有，不能直接删除引用|
|CLEANUP_RESULT_UNKNOWN|仍需检查对象存储或持久事务；自动接续原操作|
|PACKAGE_REMOVAL_REQUESTED|已持久关闭新增用途，包括墓碑后的重新安装|

## 5. 存储与历史

V014 只创建移除操作表，不改写旧安装记录。表保存原目录与材料身份、接纳代次、移除主体、原因、精确对象 key/version/etag/大小及状态。与数据库中原材料定位不一致时停止推进。

保留：安装请求、所有重验请求/attempt/报告、规范化 manifest、canonical/per-attempt 索引、用途及其释放事实、页面/读取历史、包类型绑定、审计和墓碑。删除的是准确原包对象；验证临时目录继续由原宿主清理协议负责。没有独立的未登记缓存删除或全桶扫描。

若 S3 返回错误或超时，不能作为不存在。若返回对象的版本、ETag 或大小改变，拒绝删除。删除返回成功仍要重新确认准确定位缺失。只确认本操作定位的对象，不宣称清除了存储服务内部备份或未知历史版本。

## 6. 部署与配置

先显式应用 `V014__package_removal.sql`，再部署新写入方；旧写入进程必须停止/排空，不能混用不认识移除门的旧版本。V014 是新版用途 Mapper 的前置，即使暂未启用删除协调器也需要迁移。应用启动不执行 DDL。

新增显式配置见 `application.properties` 与 `config-examples/package-removal.properties.example`：

- `gewu.package-removal.enabled` 默认 false；启用需要既有 T02/T05/T06/T08 功能。
- `gewu.package-removal.scan-batch-size` 默认 16，范围 1–256。
- `gewu.package-removal.scan-delay-millis` 默认 1000，范围 100–60000。

扫描仅驱动已持久接纳的责任；Nacos/普通日志/进程列表不决定资源是否已释放。服务关闭不撤销删除意图；远程审计投影失败不阻塞已持久审计的接续。

## 7. 不变量与验收映射

沿用前稿 A/E/V 编号，只增加本专题后缀，不宣布父项整体完成。详细实际执行结果另见交付记录。

父项对应：T08-C-01/04/07/10 归入 `A01-S12-01-WP01-02` 的移除/引用子范围；02/08/09 归入 `A20-S12-01-WP01-03` 的清理与恢复子范围；03/05/06 同时承接 `A23-S12-02-WP01-01` 审计/结果未知；11 承接 `A02-S12-01-WP01-02` 的页面协议衔接。证据继续使用 E01 接口/报告、E03 持久操作、E11 审计、E12 引用与清理；本轮没有新宣称 V 项全部通过。

|子范围|场景/测试|证据要求|
|---|---|---|
|T08-C-01|精确移除与原请求重试|原材料 key/version、移除 operation、真实缺失和墓碑|
|T08-C-02|在途读取/用途保护|实际 S3 流、READING、未释放用途、关闭后结算|
|T08-C-03|审计回滚/删除应答未知|E03 原操作及 E11 最小审计，不能用 HTTP 成功代替|
|T08-C-04|并发/跨空间/持有者冲突|单一移除责任、代次、授权拒绝|
|T08-C-05|其他用途及删除后事务失败|完整引用计数、DELETING、再次确认缺失后终结|
|T08-C-06|网络错误/目标忽略删除|仍保留责任，不能伪造 REMOVED|
|T08-C-07|多个真实验证代次|各代次报告/索引和原 CATALOG 持有者保留|
|T08-C-08|验证完成但资源未释放|原宿主先实际清理，后删除材料|
|T08-C-09|实际协调 JVM halt|删除后墓碑前故障，重启接续同操作|
|T08-C-10|不同请求/不同原材料绕过|墓碑拒绝；未授权的同摘要第二对象仍存在|
|T08-C-11|双服务原页面与重启|真实 HTTP、旧会话 CLOSED、原请求查询墓碑|

本稿不将内存替身等同于真实数据库/对象存储事实，也不把直接 HTTP 验证等同于浏览器或 Nginx 验证。
