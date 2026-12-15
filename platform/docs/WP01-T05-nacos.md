# WP01-T05：统一配置与服务注册发现接入

## 1. 已确认方向及本次边界

用户于 2026-11-26 明确 Nacos 用于 config 统一配置管理与微服务治理。环境为用户指定开发实例 `nacos.example.invalid:8848`、namespace ID `test-space`、group `DEFAULT_GROUP`；不根据 namespace 名称将它另行认定为生产实例。

两服务使用既有 BOM 的 Nacos Config/Discovery starter。接入基于 `spring.config.import`，不使用 bootstrap，不关闭 Cloud 兼容检查。官方依据（2026-11-26 核对）：[Alibaba 2025.x 接入指南](https://sca.aliyun.com/en/docs/2025.x/user-guide/nacos/quick-start/)、[Nacos Java SDK](https://nacos.io/en/docs/v3.1/manual/user/java-sdk/usage/)。显式非默认 namespace 避开旧服务端默认空间映射差异，不据此推断整个组合已通过验证。

本次治理范围是服务注册、健康实例发现、实例退出后停止选用和新实例发现。没有据此宣称已实现网关、熔断、限流、链路追踪、配置审批或发布体系。

## 2. 配置所有权与生效方式

| 配置 | 所有者及读取位置 | 本批生效规则 |
|---|---|---|
| Nacos endpoint、namespace、group、凭据 | 环境管理员，仓库外启动配置 | 启动读取；凭据不写代码、命令行、日志或 Nacos 普通配置 |
| 应用名、端口、工作台功能开关、包服务逻辑名称 | 环境管理员，服务专用 Nacos dataId | 通过 Config Data 导入，部署重启生效 |
| 用户和服务测试身份凭据 | 既有隔离测试身份配置 | 不以服务注册替代身份验证 |
| 数据库、S3 凭据 | 既有仓库外连接配置 | 本轮不迁入普通 Nacos 配置 |
| 主机 workspace、Java/验证器/SDK 路径及精确信任策略 | 当前安装宿主的外部 runtime 文件 | 与实际文件、包摘要及接纳绑定核对；不使用任意刷新替换正在执行的验证 |
| 安装操作、attempt、用途引用、审计 | 包服务 MySQL 权威记录 | 不存为 Nacos 配置或以内存注册信息替代 |

本批对导入使用 `refreshEnabled=false`，没有 `@RefreshScope` 修改安装绑定。统一管理配置和允许任意热更新是两个能力；后续确有动态参数需求时，逐项声明验证、作用范围及生效边界。未配置的应用默认关闭 Config/Discovery，不隐式访问 localhost。

## 3. 工作台寻址模式

- `fixed`：沿用仓库外 proxy 文件的 `package-service-url`，不咨询注册中心。
- `discovery`：通过 `DiscoveryClient` 查询显式 `package-service-id`，每个请求选择一个当前实例。没有实例、查询失败、非法地址或身份不符返回 503；不隐式回退固定地址。
- 同时设置固定地址与发现模式直接拒绝，避免配置含义不明确。
- 可通过受控配置项 `gewu.t05.package-service-mode` / `gewu.t05.package-service-id` 指定寻址，服务凭据继续仅由私有 proxy 文件提供。
- 仅转发既有白名单路径；一个请求只有一次传输尝试，不因实例切换自动重放 POST/PUT。结果未知仍查询原请求/操作。
- 注册中心属于受信任部署边界。能注册同名服务的主体可能接收被转发的凭据，故必须限制该 namespace/group/服务名的注册权限；URI 校验不是服务真实性认证。用户身份和工作台服务身份仍由包服务验证。

## 4. 脱敏启动配置示例

以下只是配置说明，示例占位符需由受控环境变量提供，不能原样当成已部署环境。

```properties
spring.cloud.nacos.config.enabled=true
spring.cloud.nacos.discovery.enabled=true
spring.cloud.nacos.config.server-addr=${GEWU_NACOS_SERVER}
spring.cloud.nacos.discovery.server-addr=${GEWU_NACOS_SERVER}
spring.cloud.nacos.config.namespace=${GEWU_NACOS_NAMESPACE}
spring.cloud.nacos.discovery.namespace=${GEWU_NACOS_NAMESPACE}
spring.cloud.nacos.config.group=${GEWU_NACOS_GROUP}
spring.cloud.nacos.discovery.group=${GEWU_NACOS_GROUP}
spring.cloud.nacos.config.username=${GEWU_NACOS_USERNAME}
spring.cloud.nacos.config.password=${GEWU_NACOS_PASSWORD}
spring.cloud.nacos.discovery.username=${GEWU_NACOS_USERNAME}
spring.cloud.nacos.discovery.password=${GEWU_NACOS_PASSWORD}
spring.config.import=nacos:${GEWU_CONFIG_DATA_ID}?group=${GEWU_NACOS_GROUP}&refreshEnabled=false
```

应用不自动创建 namespace、修改共享配置或升级 Nacos。测试数据使用 `gewu-wp01-t05-*-it-UUID`，先检查不存在，只发布无敏感配置；退出只删除自身且内容未变的测试配置，停止自己的应用进程并核对实例撤销。

## 5. 验收范围

`NacosApplicationsIT` 是显式 `t05-nacos` profile 的真实环境测试。它从两个实际 Boot JAR 启动独立进程，通过导入的应用名/端口证明读取配置，通过实际注册记录和工作台转发证明服务发现；停止、重新启动包服务后核对 503 与恢复寻址。

这两个进程运行在同一台开发机，使用唯一测试服务名及本机回环地址注册；Nacos 是用户指定的远端实例。该结果不替代多宿主部署的地址可达性、TLS、网络策略或生产身份验收。

该测试关闭数据库业务，以真实上游 404 作为传输到达证据，不伪造安装成功；因此不替代真实 MySQL/MinIO/验证器的安装闭环验收。构建、注册或 TCP 成功也不等于安装成功。结果以对应运行日志及 facts.json 为准，本文不预先宣告通过。

2026-11-26 实际结果：`64-nacos-applications.log` 的定向测试通过；`nacos-ref-27a993638143/facts.json` 记录两应用配置导入/注册、上游 404→退出后503→重启后404，以及实例撤销和本次配置删除。客户端为依赖树锁定的3.1.1、服务端预检2.4.2；结论仅覆盖本测试的显式namespace和能力。

首次63日志失败：测试进程清空环境后临时目录落在不可写系统目录；修正测试私有临时目录，并等待配置删除的可观察结果，未改动服务端或放宽产品兼容检查。两份63测试配置已另行只读查询确认404。64是定向验证，不冒充全量安装回归。

完整增量回归：`67-nacos-installation-full-verify.log` 的8模块均SUCCESS，233项测试，0失败/错误/跳过；包括18项协调器真实场景、16项安装事务真实场景和1项Nacos双应用测试。统计由该次日志逐类汇总，见 `evidence/t05/nacos-installation-test-summary.json`；对应Nacos事实保存在 `nacos-ref-c372d2eb8996/facts.json`。T05全范围仍需双服务业务安装链路及最终审查，不能由本次配置/发现通过推定全部完成。

## 6. B1业务链路的后续验证

`t05-b1` profile同时运行B1ApplicationsIT与上述纯Nacos测试。B1通过两个实际应用JAR开启真实业务，经工作台服务发现转发完成MySQL/MinIO原包接纳、独立验证JVM、目录及报告查询；客户端丢弃首次安装响应体后查原request，再分别重启包服务与工作台，核对原operation、attempt、报告、CATALOG引用与真实审计。不是绕过服务的演示安装器。

`69-b1-applications.log`为定向成功；`75-b1-catalog-full-verify.log`为8模块完整成功，239项、0失败/错误/跳过，包含新增目录及历史报告查询。后续T05整体审查的五项恢复/幂等修复另以最终回归为准，75不是这些修复的证据。

组合执行使用`-Pt05-external,t05-b1`；t05-b1已包含纯Nacos测试，不再同时叠加t05-nacos以免同一插件includes配置互相覆盖。实际每轮执行内容仍由日志核对，不仅看profile名称。

最终83完整回归248项全部通过，B1事实位于`nacos-ref-4e26b3a690ab/facts.json`，纯配置/发现事实位于`nacos-ref-9daca269f69d/facts.json`；本轮两组自有配置删除、实例撤销均已核对。T05范围结论与未覆盖事项见[交付记录](WP01-T05-delivery.md)。
