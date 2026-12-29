# [#174](https://github.com/dengmawei/multimodal-rule-engine/issues/174) 受管运行正式服务查证

2026-12-27 北京时间。**随机端口的四服务、Nginx 和 Chrome 已接通，五个未准备启动均被拒绝。没有正式发布者，启动成功 0 项，暂不签收。** [上轮 18084 的 502](../managed/proxy.txt)保留，本轮没有改动或复用该端口。

## 版本

仓库 dengmawei/multimodal-rule-engine，分支 `dengmawei/m3-fe26-release-transfer`。干净 HEAD 和远端同为 `33c413b3023ea4c9a6e2aaacc930fcae2c428b7c`，已含 [C102 和 FE20](../managed/README.md)。远端 C103 固定候选 `ac13fb4cf9d29325b37eee0a81a5bbc546208007`。顺序合入提交 `86c1d0f140d8fcf82332b3667e95fda14d5717e9`，实际树与预合均为 `e1881fad497464e485fb275a38f60ecf7850ac25`。工作台与联验代码 `004f7d5573cc4abcd0d7942c425772920112a633`。证据提交可在工作台用 `git log -1 --format=%H -- tests/review/managed-http` 回读。主线集成与签收待协调端。

## 正式接口和实际结果

按 [C103 协议](../../../../docs/managed-services/README.md) 和 [原探针](../../../../build-support/local-integration/managed_services.py)（Git blob 714bc71095fdbd03317bcd4368e8f6ab2d33e4f2）执行。[专用入口](../../acceptance/managed/live.py)只在此次 Python 进程转接探针的 managed-runs 请求到独立 Nginx，原方法、正文、身份、鉴权与业务断言不变。探针完成后把同一临时主体经标准输入交给 [Chrome](../../acceptance/managed/live.mjs)，页面使用构建产物，未拦截响应。每轮只使用新建回环实例、数据卷、账号和监听端口，结束时关闭。

[轮次 c16be7f0cc83](services.json)记录四个 Spring Boot JAR、代理配置、入口摘要及端口。控制库 MySQL 8.0.46 应用 47 份迁移，79 张 InnoDB 表，跨库拒绝 24 次。双 Redis 5.0.14.1，Kafka 4.1.2，独立主题两分区。服务使用 t02-isolated-test，本地显式启用 run-start 和 managed-runs，仅对 reviewer 授予指定五组 START，沿用原十分钟策略。未连接生产注册中心。

| 场景 | 预期 | 实测 |
| --- | --- | --- |
| 代理与权限 | 已登录能读运行总览，跨租户禁止查询 | Nginx 62004 到控制 57114，operator-access 和 runs 均 200，other 五次状态 GET 均 403 FORBIDDEN，无 502 |
| 原探针负例 | 无准备不能取得运行或意向决定 | PRESSURE、REALTIME、WINDOW、ALARM、METER 各一次原探针 POST，均 409 RUN_PREPARATION_REQUIRED。原探针以 reviewer 查询同请求 404 COMMAND_NOT_OBSERVED，查询同运行 404 MANAGED_RUN_NOT_FOUND。五个空稿试算均 GRAPH_PLAN_NOT_VALID |
| 授权浏览器复查 | 按原身份、规则、运行和请求查证，再独立查当前状态 | [浏览器记录](browser.json)五组 10 次 GET 的业务码与探针相同，零提交，零页面异常。[页面](lookup.png)保留未知、提示不能据此认定原命令失败、确认禁用。未命中不能改号重试 |
| 证据归属 | 区分命令发起者 | [代理原文](proxy.txt)前 20 条是原脚本，静态资源之后是 Chrome。favicon.ico 在静态目录中缺失返回 404，与业务查询无关 |

## 受控成功与回归

- [控制服务 MySQL 探针](../../../../control-service/src/test/scenarios/run-transfer/mysql_probe.py)装配测试宿主、MockMvc 和受控准备，10 项通过，含生命周期 8 项。原样复制 [managed-start.json](../../fixtures/managed-start.json)。受控 Chrome 回放该 START 回执，当前态按探针撤权断言单独构造。决定时修订 1 与当前中断修订 2 [分开显示](controlled.png)。503 和未观察到原命令均不重发，失权清除决定及原点。此处未取得真实四服务的成功回执。
- [构建和测试摘录](controlled.txt)包括服务打包相关测试 7+15，另跑归档 2，Vue 构建，单测 287，Chrome 相关回归 28，独立固定响应代理再跑其中 4 项，均通过。保留旧发布、启动、归档、分区、日历和返回定位。另复跑 [FE20 受控宿主](stage-checks.json)，B-1 未知且发送一次，15129 ms 后取样过期，撤权后 403。首轮构建发现折叠事件目标的类型错误，改用 currentTarget 后通过。Vite 入口 625.28 kB 有体积提示，受控宿主退出有 Tomcat 模块检测警告。未跑全量 Maven verify 和全部 Chrome 套件。
- [确认适配](../../../src/run/managed-runs.js)只接受完整原意向，校验范围、修订、版本和指纹，明确确认后一次发送五字段。409 缺准备阻断，超时、503、错请求回执维持未知。此适配仅单测调用，页面不提供构造或提交入口。当前授权范围无法证明已准备。当前接口也未提供偏好、日历差异、实时通道位置和独立交付原尝试，均不从旧投影推算。

## 复跑和缺口

从 platform/workbench-ui 执行。Windows，JDK 17，Maven 3.9.10，Python 3.11.9，Node 24.14.1，npm 11.11.0，Vue 3.5.46，Vite 8.3.8，Playwright 1.65.1，Chrome 159.0.8154.113，Nginx 1.31.10。按[隔离工具清单](../../../../docs/local-integration/README.md)准备 requirements.txt 依赖、离线 Maven 缓存和本机 Chrome。MYSQLD、NGINX、GEWU_TEST_REDIS_SERVER 指向可执行文件，GEWU_JOURNAL_KAFKA_LIBS 指向独立的 Kafka 库目录。不要指定现有实例、端口、数据卷或凭据。

```powershell
npm.cmd ci --prefer-offline --no-audit --no-fund
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2'
mvn.cmd -o -B -ntp -f ../pom.xml -pl control-service,worker-service,package-service,workbench-service,operator-examples/window-aggregation -am package '-Dtest=ManagedRun*Test,StageObservationControllerTest,RunReferenceAuthorizationTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -f ../pom.xml -pl operator-examples/window-aggregation -am test '-Dtest=ArchiveTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 ../control-service/src/test/scenarios/run-transfer/mysql_probe.py
Get-FileHash ../control-service/target/managed-start.json,tests/fixtures/managed-start.json
npm.cmd run build
node --test --test-concurrency=1 tests/unit/*.test.mjs
node node_modules/@playwright/test/cli.js test graph-temperature.spec.mjs graph-pressure.spec.mjs run-monitor.spec.mjs transfer-archive.spec.mjs window-evidence.spec.mjs --workers=1 --grep '候选|发布|启动|归档|交接|接续|激活|controlScope|commands|授权拒绝|原版本|运行换版|失权|managed-|backlog-|原窗|同窗'
node tests/acceptance/release-proxy.mjs $env:NGINX --managed
python -B -X utf8 tests/acceptance/managed/live.py
powershell -NoProfile -ExecutionPolicy Bypass -File tests/acceptance/stages/run.ps1 $env:NGINX node_modules/http-stage
```

正式复跑入口为运行总览的“受管运行与原命令查证”。输入规则、运行及原请求号。真实负例输出在 node_modules/managed-live-*。待发布者通过受信宿主准备原意向并提供同主体可核对的申请识别、计划和确认依据后，再接通确认按钮，验证成功、丢响应重查、撤权、接管和回退。当前五图持续运行、原始备份、独立交付和真实成功写入均未签收。
