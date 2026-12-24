# F3、F4 验证记录

后续[双 Worker 和 Chrome 联验](joint.md)已补充接管、真实代理、换版预检和只读页面证据。下文保留首次验证时的范围。

2026-12-24 北京时间 · [#88](https://github.com/dengmawei/multimodal-rule-engine/issues/88) · 主线基线 `cace99501c27edea1bb85e2b1085330de13a7e07` · 整合提交 `e55ae69979aa8069bbae5f935319031d3e9fc250` · 并发探针修正 `11263833f86075cd086230e2436f953bdaf7e352`。Windows 11，Temurin 17.0.19，Maven 3.9.10，Python 3.11，MySQL Community 8.0.46 / InnoDB。

## 本机验证

- 整合后[离线全量 Maven verify](build.txt) 23 个模块成功，共 919 项，失败、错误、跳过均为 0，含 8 项工程检查。另跑专项测试 15 项通过，含资产模块 6 项、控制模块 9 项。
- [压差计划](../../control-service/src/test/resources/point-dependencies/scoped-pressure.json)和[带点范围的目标](../../control-service/src/test/resources/point-dependencies/scoped-target.json)取自工作台 `SamplingCompilationTest.checksCurrentGrantsBeforeReturningFrozenPointIdentities` 的离线编译，使用合成的目录、授权、成员及包摘要。点读 `calc.row.dp`，HTTP 读 `calc.row.mid`。同一输出没有混入 HTTP 的字段。默认任意角色触发，入口和出口各有 VALUE、TRIGGER、STATE、VALIDITY、REQUIRED 共十条边。目标样本只列两条输入说明，不能用它代替派生结果。替换目标点、遗漏输出、换空间、撤销写权和权限过期都被拒。指定角色、周期、未选中公式和静态属性另有单元测试。
- [控制器测试](../../control-service/src/test/java/io/gewu/platform/control/api/AssetModelControllerTest.java)使用 MockMvc、模拟授权和模拟资产服务。覆盖旧预检、带前任请求的预检、只读拒绝、非法字段和路径隐藏，不作为实际网关证据。

## 隔离数据库

两个脚本分别创建仅监听本机回环的新实例，仅用合成数据和临时账号。以下 JSON 是 Java 服务返回对象的格式化结果。

1. [控制侧演练](../../control-service/src/test/scenarios/point-dependencies/verify.py)在 V008 写入一笔旧预留，执行 V009 后逐字段检查阶段、原文、前任请求与摘要。旧阶段和原文不变，新列均为空。用真实资产目录登记 P101 两个输入，以冻结计划预检、预留、查证 UNKNOWN、提交并重放。R6 的 [P101.dp 详情](writer.json) 为 BOUND，绑定修订 7。相同点的[只读结果](reader.json)上下游为空，无观测。演练没有启动 Worker。
2. [空间并发演练](../../asset-service/maintenance/AssetModelProbe.java)覆盖 9 个迁移、22 张 InnoDB 表。[实测次序](mysql.txt)按可见事务修订记录。先将 unitMeter 的入口、出口分别绑定到 P061 的对应点，两条规则分别换版为读取对方，目标不同，排除争抢同一写点或缺上游造成的拒绝。R47 两个预检都通过。并发预留时 inlet 先取得 RESERVED，outlet 收到 STALE_DIRECTORY。刷新到 R48，重新预检和预留都因 DEPENDENCY_CYCLE 被拒。 [环路报告](cycle.json)包含两条相接的 STATE 和 TRIGGER 边。相同请求更换冻结摘要返回 REQUEST_CONFLICT。调度顺序可反转，断言要求恰好一个胜者。
3. 中止胜方后旧写权仍有效，outlet 用新修订重新申请，在 R51 确认绑定。旧来源回读 SUPERSEDED，取写权被拒，反向依赖在绑定后仍被拒。另以 pressure 同一图同一修订写两个独立输出，一支经过已有 dp、另一支直读出口，提交后反查分别为 2 条和 1 条边。
4. 复跑主线的预留故障注入、混合建点、跨进程决定查证、直报竞争、历史引用和恢复订阅。终态更新抛错后六张表未留下部分提交，原命令可重试。未决期间不授予观测写权。

首次指定 Maven 镜像与本机缓存不匹配，切回离线默认设置。前两轮临时数据库恢复快照时 JDBC 握手中断。首轮全量构建在 Windows 临时目录清理失败，改用系统临时目录。与主线整合时独立探针出现局部变量重复声明，修正后重跑。上述失败轮次不计为通过。

## 复跑和交接

在 `platform` 运行。按[维护步骤](../../asset-service/maintenance/README.md)准备虚拟环境和本机 MYSQLD。可从本轮控制服务 JAR 提取 BOOT-INF/lib，单独选取 asset-service、contracts、operator-sdk、contract-json、MyBatis 3、Connector/J、Jackson annotations 和 Jackson 3 的 core、databind 共九个 JAR 到空目录，设为 `$libs`。演练库不接受现有库地址。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US -XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
mvn.cmd -o -B -ntp -fae verify
& $python -B -X utf8 asset-service/maintenance/rehearse.py --mysql $env:MYSQLD --libraries $libs --fresh
& $python -B -X utf8 control-service/src/test/scenarios/point-dependencies/verify.py --mysql $env:MYSQLD --libraries $libs
```

未在生产库执行迁移，未联验浏览器、代理、Nacos、多 Worker、真实网络丢包或大规模依赖图负载。组聚合按冻结成员表展开，本轮未实测跨组多归属运行。C70 对接[原命令和决定](README.md)，FE10、FE11 复核预检撤回、权限变化及未决展示。虚拟点运行前仍需由执行宿主复核来源、代次和运行门。