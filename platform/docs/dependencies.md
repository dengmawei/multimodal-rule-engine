# WP01-T01 依赖核定记录

核对日期：2026-11-25。文档推荐、仓库存在、Maven 实际解析、类链接/本地测试、服务端集成是不同证据等级。

## 采用组合

| 项目 | 本次采用 | 官方依据及实际范围 |
|---|---|---|
| Java | 本地 Temurin 17.0.19+10 | `java -version`、Maven 在显式 JAVA_HOME 下构建；没有下载/安装 V0.3 推荐的新补丁。满足已确认 17，未宣称最新补丁 |
| Maven | 本地 3.9.10 | 实际运行；原全局 JAVA_HOME 为 8，构建进程单独指定 17 |
| Boot | 4.0.10 | [官方系统要求](https://docs.spring.io/spring-boot/4.0/system-requirements.html) 包含 Java17；不是升级到其他 Boot 系列 |
| Cloud | 2025.1.5 | [正式发布](https://github.com/spring-cloud/spring-cloud-release/releases/tag/v2025.1.5)；保留应用上下文中的兼容校验器 |
| Alibaba | 2025.1.0.0 | [官方表](https://sca.aliyun.com/en/docs/2025.x/overview/version-explain/) 对应 Boot4.0.x/Cloud2025.1.x；精确补丁整组仍须分别记录本地验证范围 |
| Nacos Client | 3.1.1，由 Alibaba 管理 | 验证消费者 test-scope；不注册、不读取远端配置，不启动服务端 |
| MyBatis starter / Spring / core | 4.0.0 / 4.0.0 / 3.5.19 推荐基准 | [官方适配矩阵](https://mybatis.org/spring-boot-starter/mybatis-spring-boot-autoconfigure/)、[版本 POM](https://raw.githubusercontent.com/mybatis/spring-boot-starter/mybatis-spring-boot-4.0.0/pom.xml)；实际解析以各模块 dependency-tree 为准，未创建 Mapper/数据源 |
| Jackson 3 | Boot BOM 管理 | [BOM](https://docs.spring.io/spring-boot/4.0/appendix/dependency-versions/coordinates.html)；JSON 适配有真实契约测试；依赖中的 Jackson2 不做粗暴排除 |
| networknt | 3.0.9 | [官方说明](https://github.com/networknt/json-schema-validator) 3.x 对应 Java17+/Jackson3；验证固定本地 Schema 与数据，不实现完整 T03 校验器 |
| Connector/J | **9.7.0，显式覆盖** | [9.7 发布说明](https://dev.mysql.com/doc/relnotes/connector-j/en/news-9-7-0.html) 明确 MySQL8.0+；不使用 Boot 默认的26.10。仅链接驱动，不连接数据库 |
| MinIO Java | 9.0.4 | [官方发布](https://github.com/minio/minio-java/releases/tag/9.0.4)；仅验证消费者链接，无对象存储访问 |

26.10 JDBC 的[兼容章节](https://dev.mysql.com/doc/connector-j/en/connector-j-versions.html)与[新增说明](https://dev.mysql.com/doc/connector-j/en/connector-j-whats-new.html)对服务端下限表述不同；本次保留 V0.3 的明确驱动例外，不借机改为 MySQL8.4。驱动解析成功不证明 MySQL8.0 事务/TLS/认证正确。

MySQL8.0 维护、MinIO 服务端归档及组织维护责任继续按 V0.3 §2.3 处理；本轮没有选定、安装、测试这些服务端。Redis/Kafka/ClickHouse/Docker/Nginx/Vue 工程依赖均未提前引入。

## 构建与验证依赖

Compiler 3.14.1、Surefire/Failsafe 3.5.4、Jar 3.4.2、Resources 3.3.1、Enforcer 3.6.2、Dependency Plugin 3.8.1 版本在根 POM 固定。JUnit 跟随 Boot BOM；ArchUnit1.4.1、JavaParser3.26.3 仅验证模块使用。

源码格式化使用 google-java-format1.22.0 的独立工具 JAR，存入 target/tools，不进入产品依赖。工具材料来自 Maven Central，核对仓库校验和，SHA-256 为 `16b2a1ee938686c8b1d88abf19eb83dfd0d623cee9de6fc6d09980214f816d3f`。[官方项目](https://github.com/google/google-java-format)

## 证据与局限

- 根 POM 的 `dependency-evidence` 随构建产生各模块 `target/dependency-tree.txt`，显示编译/运行/测试作用域；最终交付报告引用汇总证据。
- 本地 Maven 全局镜像曾在 Plexus 构建插件依赖下载时超时，原日志保留。项目级 Central settings 只用于此工程，不写全局 settings、不含凭据。
- 下载和解析没有证明所有库已通过全部运行路径。Nacos/MyBatis/MinIO 的自动配置与服务端交互未测试；公共 SDK 不使用它们。
- 许可证与传递依赖的完整合规结论不由构建成功推出；交付的依赖清单用于后续制品核验，不宣称所有商业使用方式均已批准。
