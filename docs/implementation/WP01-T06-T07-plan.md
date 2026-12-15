# WP01-T06/T07 Implementation Plan

> **For agentic workers:** 使用 superpowers:executing-plans，在当前任务逐项实现、验证。用户已授权持续完成 S1–S2，不再请求逐步执行批准；本清单不是新增架构评审。只在改变已确认边界或实际环境权限不足时集中确认。

**Goal:** 从真实已登记包打开随包完整配置页，按已确认来源政策交互、内存暂存并可靠关闭，形成 B2。

**Architecture:** 包服务拥有目录、用途引用、资源授权和原材料；工作台拥有预览会话与跨服务关闭待办；浏览器拥有本次配置暂存。工作台不写包服务表，包服务不拥有规则图；本批不执行 Planner 业务方法。

**Tech Stack:** 已有 Java 17 / Boot 4 / MySQL 8 InnoDB / Mapper.xml / MinIO / Nacos；前端 Vue 3。本机实际 Node 24.14.1、npm 11.11.0。最小构建建议 Vite＋TypeScript，具体依赖补丁按实施时解析及锁文件记录，不引入画布或组件库。

**Spec:** 开工V0.3 §5.7–5.8、§6、§8；WP01实施准入V0.1 §6–7/§9–10；SDK候选稿§11；2026-11-26用户确认K5a/K5b。T05最终退出是集成前置；可先完成只读核对和本清单。

## Global Constraints

- K5a已确认：管理origin与专用插件origin分开；可信插件共享专用origin，不宣称插件之间强隔离。
- K5b已确认：PACKAGE_PREVIEW_V1；临时nodeId；persistedGraphRevision=null；配置内存暂存跨iframe重载，整个页面关闭可丢失；不能显示“规则保存成功”。
- K3b已确认但属于T08：保留移除墓碑，不直接重启用原已移除绑定。
- 包摘要、PreviewContext、PackageReference、PublicValue与既有桥接消息沿用，不重新定义插件SDK。
- 生产认证仍未验收；复用受控测试主体与一组织一空间，不从请求体信任actor。
- SQL放Mapper.xml；DDL独立版本文件。每个服务只写自己拥有的表；凭据均在仓库外。
- 管理凭据不进入iframe、资源URL或Nacos。资源会话只能读取精确空间/摘要/frontend范围；不公开MinIO URL。
- 不用TTL证明真实使用已经结束；撤权、源材料读取结束、引用释放分别留证。
- 本地Node/npm已存在；未发现Nginx命令或工具目录下安装。不得据此宣称Nginx已部署；实际安装/共享环境变更另按已有授权边界处理。
- 查证日期2026-11-26：[Vue官方快速开始](https://vuejs.org/guide/quick-start.html)采用Vite构建；本机Node满足其当前>=24.12.0分支。实际依赖仍须解析、构建和浏览器验证。

## Review Focus

1. 获取引用已提交而工作台未收到：原稳定grant/request查询，关闭先记录待办，迟到接纳不重新打开页面。
2. 工作台进程退出：配置可按明确限制丢失，但关闭/过期待办不得丢失；无需保存用户Bearer继续清理自身责任。
3. 权限到期时资源读取仍在进行：拒绝新读，已有真实读取保护保留到结束；进程存活未知不能按TTL删除。
4. 重载/同修订异内容/迟到配置结果：窗口、origin、所有绑定和修订同时校验；新配置不被旧响应覆盖。
5. 缓存和路径解析：即使资源内容缓存命中也先授权；双重编码、backend路径、外部重定向、错误来源不得越权。

## 1. T06-A：受控包用途与资源读取

文件：在package-service的`preview/domain`、`preview/application`、`preview/persistence`、`preview/api`组织实现；复用InstallationStore、PackageInventory、AdmissionStore及T03有界archive读取。新增`PreviewGrantStore`、`PreviewGrantService`、`PreviewResourceReader`、`PreviewGrantMapper.xml`、独立V010迁移。命名为管理服务内部类型，不放operator-sdk。

接口责任：

- `open(auth, space, requestId, sessionId, pageInstanceId, digest, expectedGeneration)`：原子裁决AVAILABLE、代次、权限、稳定PAGE_PREVIEW引用和审计。服务端确定到期时间与只读权限；不得由浏览器创建RUN/RECOVERY用途。
- `query(auth, space, requestId)`：同账号/服务持有者查询原接纳，处理响应未知；不以重新open替代查原责任。
- `revoke(holder, grantId, requestId)`：先持久撤权、阻止新资源请求，保留在途读取与关闭状态。
- `read(resourceSession, path)`：校验会话、期限、路径、资源索引与实际摘要，取得真实读取保护；只提供前端静态材料，不加载Java类。
- `release(holder, grantId)`：已撤权、真实服务端读取结束后才释放；重复请求不产生负引用。

真实读取责任：不得只保存在进程Map。读取开始/结束带稳定身份与宿主进程实例；读取副本已完整取得并关闭原材料之后可结束源材料使用，HTTP仍在发送独立字节不能被误称仍占用原S3材料。进程故障后的自动清理仅在原宿主能证明原进程结束时允许，其他情况保持待处理。具体记录随实现收敛，不新增执行权或Worker协议。

- [x] 红测：不支持预览profile、只读、过期、错误空间/摘要/代次、重复请求异内容、获得与撤销竞争、未知响应查原请求。
- [x] 实现同事务引用/审计；T05目录锁与未来T08 REMOVING共用合法状态裁决，不先查零后无锁删。
- [x] 红测及实现：路径编码、缺失/损坏资源、原包引用保护、读取关闭失败、撤权后缓存命中、读取中途故障。
- [x] 真实MySQL/MinIO验证：只建本平台V010表、限定测试组织和对象前缀；E03/E11/E12，A20/A25原子项后缀T06。

## 2. T06-B：工作台持久会话与关闭接续

文件：workbench-service增加`preview/domain`、`application`、`persistence`、`api`、`config`；`PreviewSessionStore`、`PreviewSessionService`、`PreviewReconciler`、`PackagePreviewClient`、`PreviewSessionMapper.xml`及工作台独立迁移。包服务不共享写这些记录。

身份：沿用隔离测试realm含义。若复用本地验证器，将其抽为管理侧内部公共模块，保持SDK/运行内核无依赖；不得让workbench依赖package-service应用JAR，也不得复制一套含义不同的身份规则。跨服务包授权仍由包服务独立检查。用户Bearer不持久保存，后台关闭仅能作用于本服务实际持有的会话/引用，不取得任意用户代理权。

接口责任：`create`先记录稳定session/grant/request与最小审计，`get`给出当前准备/可用/关闭中状态，`close`持久关闭意图，`reconcile`查询原包引用并完成撤权/释放。先以已验证身份准入再持久接纳。结果未知是查询状态，不自动重放不幂等写入；并发关闭与迟到open回应不得回到ACTIVE。

- [x] 红测：非法身份无写入、创建回复未知、关闭先于获取回复、重复关闭、权限撤销、会话过期、审计失败。
- [x] 实现会话/待办的本地原子持久点，Nacos仅寻址，不能代替责任记录。
- [x] 实际工作台JVM重启后接续关闭；保留原session和grant，核对包服务引用最终释放。内存替身不当作此项证据。
- [x] 记录数据库账号实际权限边界；没有服务独立数据库授权证据时不得宣称数据库权限隔离已验收。既有单库平台表范围授权不扩大到创建数据库账户。

## 3. V04与T06-C：浏览器来源和最小Vue宿主

先执行V04目标浏览器验证，再完善页面。`platform/workbench-ui`作为独立前端制品，目录列表/精确包详情/预览容器三个必要视图；沿用T05真实查询，上传/安装结果保留原操作身份，不做演示安装器。

文件：`src/api`管理服务客户端、`src/preview`容器和会话状态、`src/components`必要展示；`tests/browser`保留真实跨origin验证。不先引入router/store/UI库，出现实际需要再加。页面内容与管理Java制品边界明确。

- [ ] 明确开发origin、插件origin、管理API与资源路径；准备可评审Nginx配置，确认实际环境使用权限后启动验证，不能把两个直连端口当作Nginx验收。
- [x] V04：真实浏览器跨origin iframe，sandbox scripts/same-origin，精确postMessage目标与source，禁止外部资源/导航等未声明能力；验证不借管理cookie访问插件资源。
- [x] 目录→真实grant→完整随包页面；关闭/路由切换先失效本地桥接，服务端关闭由持久待办保证；CLOSING不显示已释放。
- [ ] 验收E02/E03/E12：真实可用、只读、失败、重载、资源撤权与工作台重启，不用截图代替服务端释放记录。

## 4. T07：配置桥接与B2

复用既有READY/INIT/INIT_ACK、CONFIG_CHANGED/CONFIG_ACCEPTED、GET_CONFIG/CONFIG_RESULT、REQUEST/RESPONSE/CANCEL、CONTEXT_CHANGED、DISPOSE/DISPOSED。候选契约仅按实际准入能力实现，未实现消息明确拒绝。

- [x] `PreviewBridge`纯前端协议逻辑：检查origin/source、消息大小/结构、session/page/node/digest、context/edit修订、request身份；READY例外仅协商，不准业务操作。
- [x] 公共值精度与缺失/null往返测试；同修订异内容拒绝；重载新pageInstance和会话；选用宿主暂存初始化，不用空配置覆盖。
- [x] 随包真实页面只依赖已声明桥接能力。宿主使用Vue 3不要求第三方插件也使用Vue。
- [x] 服务端Schema校验沿用受限Draft 2020-12和受控ref；标注为Schema结论，不伪造Planner规范化或规则图保存。晚于新编辑的结果丢弃。
- [x] B2实际链路：B1安装包→目录→页面→修改暂存→校验→iframe重载保留暂存→关闭→引用释放；从HTTP/浏览器/数据库三侧留证，覆盖四个Review Focus中相关故障。

## 5. 验证与退出

每个增量先目标反例后实现，不以环境失败充当功能红测。Maven与IDEA不得同时改写同一target；有并发构建先等待其结束，不关闭用户进程。

- [x] T06/T07新增契约、真实持久化与浏览器验证；最终运行全部Java verify并回归T05 B1。
- [x] 前端类型检查、构建、协议单元测试及真实浏览器测试；明确浏览器/平台/版本和未验证边界。
- [x] 一次完整T06/T07审查，修复实质问题后归档交付，不做每个小方法的多轮代理评审。
- [x] 更新当前实施文档，保留原A/E/V编号；没有真实Nginx、服务账号隔离或进程故障证据的条目单列未覆盖，不宣称整个WP01完成。

执行顺序：T05退出→T06-A→T06-B→V04/T06-C→T07/B2→T08/T09。可独立进行只读环境核对、材料样例与契约测试准备；不再请求已经确认的K5/K3b政策。

## 6. 本轮只读准备记录

2026-11-26已实际执行npm元数据查询，未安装依赖或创建前端工程：Vue 3.5.46（MIT）、Vite 8.3.8（MIT）、@vitejs/plugin-vue 6.0.11（MIT）、TypeScript 7.0.2（Apache-2.0）、vue-tsc 3.3.14（MIT）、@playwright/test 1.65.1（Apache-2.0）。这些是当前解析候选，尚不是已构建组合；后续以安装锁文件、类型检查、构建和浏览器测试作证。plugin-vue声明支持Vue ^3.2.25与Vite ^8，vue-tsc声明TypeScript>=5；不由peer声明直接推定集成成功。

本机Chrome与Edge可执行文件存在；尚未运行V04浏览器验证。Nginx环境尚未取得，不在本轮自动安装。T06-A/B的独立后端工作不依赖Nginx部署完成；最终B2仍需真实来源/代理链路证据。
