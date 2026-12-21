# 格物工业数据处理中台

用可组合的算子处理工业时序数据。开发者把 Java 实现、配置说明和自定义页面打成算子包，业务人员在 Vue 工作台导入算子、连接数据流、验证样本并观察运行结果。

## 从哪里开始

| 想做什么 | 阅读或打开 |
|---|---|
| 导入算子、拖拽编排、调试规则 | [工作台操作说明](platform/workbench-ui/README.md) |
| 开发一个算子包 | [Java SDK](platform/operator-sdk/) · [算子包契约](统一元模型与算子包契约设计_V0.1.md) · [算子示例](platform/operator-examples/) |
| 查看工业场景 | [多频率网格对齐](platform/operator-examples/grid-alignment/README.md) · [工业算子与场景组合](工业算子体系、业务语义与场景组合规范_V0.1.md) |
| 了解计算链路 | [架构分层](工业数据处理中台架构分层设计方案_V0.1.md) · [执行阶段与分区](执行阶段与分区模型设计_V0.1.md) |
| 准备部署 | [配置模板与使用说明](platform/config-examples/README.md) · [部署与恢复验收手册](docs/implementation/S7部署与恢复验收手册.md) |
| 复建单机联调环境 | [工具、权限矩阵与操作步骤](platform/docs/local-integration/README.md) · [两轮联调结果](platform/docs/local-integration/results.md) |
| 从 M0 进入 M1 | [联合验收结论与交接清单](platform/docs/m0-review/README.md) · [旧版复测与积压分析](platform/docs/m0-review/legacy.md) |
| 核对 M1 实时均温交付 | [逐例验收与准入结论](platform/docs/m1-review/README.md) · [工作台实机评审](platform/docs/m1-review/frontend.md) · [吞吐与恢复基线](platform/docs/point-load/README.md) |
| 核对已验收范围 | [基础功能验收结论](docs/implementation/基础功能验收结论.md) · [综合验收与运行保障](docs/implementation/S7首期综合验收与运行保障.md) |

## 工程与构建

[platform](platform/) 是 Maven 多模块工程。包管理服务维护包材料和用途引用，工作台服务处理规则编排与交互，控制服务协调任务和执行权，Worker 服务执行算子。前端工程位于 [platform/workbench-ui](platform/workbench-ui/)。

在仓库根目录执行以下命令。后端使用 JDK 17 和 Maven 3.9.x，前端使用 Node.js 24.12.0 或更高版本和 npm。中文源码按 UTF-8 读取，Windows 运维脚本建议使用 PowerShell 7。

~~~sh
mvn -B -ntp -f platform/pom.xml verify
cd platform/workbench-ui
npm ci
npm test
npm run build
~~~

普通构建不需要接入外部数据库或 Nacos。需要组织镜像时，在仓库外的 Maven settings.xml 配置。也可以从仓库根目录用项目提供的 [Central 设置](platform/build-support/maven-central.settings.xml) 构建。

~~~sh
mvn -B -ntp -gs platform/build-support/maven-central.settings.xml -s platform/build-support/maven-central.settings.xml -f platform/pom.xml verify
~~~

## 部署与外部测试

- 四个服务按各自的 [引导模板](platform/config-examples/nacos-service-application.yaml) 加载仓库外 [Nacos 引导配置](platform/config-examples/nacos-bootstrap.yaml)。共享和服务配置示例见 [nacos 目录](platform/config-examples/nacos/)。实际部署还需按启用的能力提供连接、授权及主机路径。
- 只使用审核通过且按空间与摘要授权的插件。独立验证进程用于隔离故障。测试身份、演练脚本和本地演示端口仅用于受控环境。
- 单独启用外部集成测试前，先准备专用测试资源。发布副本使用示例库名 `gewu_it` 和测试桶 `gewu-it-packages`。勿将真实连接文件、私钥或登录凭据放入仓库。

| 测试环境变量 | 用途 |
|---|---|
| `GEWU_IT_MYSQL_HOST` | 指定需要核对 JDBC 目标的测试所允许的唯一主机名或 IPv4 地址，不含端口。此类外部测试固定使用 3306，单独的本机回环恢复用例保留原规则。 |
| `GEWU_IT_NACOS_SERVER`、`GEWU_IT_NACOS_NAMESPACE` | Nacos 联测允许的 host:port 与命名空间 ID。须与仓库外测试连接文件完全一致，分组为 `DEFAULT_GROUP`。 |
| `GEWU_IT_RECOVERY_ROOT` | Kafka、MinIO 本机恢复演练脚本允许的仓库外专用父目录。脚本另行检查子目录名称及用途。 |

以上变量仅服务于对应测试或演练，不能代替运行服务所需的身份和部署配置。

## 资料边界

保留各阶段设计与验收记录，历史文档中的进度和命令以记录当时的环境为准。公开副本替换了内网地址、机器路径及部分测试标识。标注“本地归档”的原始日志、截图、内部过程记录和构建产物未随仓库发布。两份工程测试直接读取的 JSON 夹具保留原相对路径。

基础功能验收范围不包含每秒 5,000 条持续端到端交付、生产多机容量或现场场景覆盖率承诺。进一步贡献代码前请阅读 [工程约定](AGENTS.md)。
