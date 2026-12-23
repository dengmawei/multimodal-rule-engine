# 双模式目录专项复跑

2026-12-23 北京时间。产品基线 `fbfce02fe4980cc4cb7279a12703d18bc690b1d8`，测试驱动 `4c3913b3aa35148a8d9171c634431270d913977c`。[制品 SHA-256](artifacts.json)包含入口、脚本、样式和三个服务 JAR。完整用例见[矩阵及历史索引](../README.md)。本轮不签收整格。

## 复跑环境

Windows x64，Temurin 17.0.19，Maven 3.9.10，Node 24.14.1，npm 11.11.0，Playwright 1.65.1，Chrome 159.0.8154.113，Python 3.11。依赖按[隔离联调说明](../../../../../docs/local-integration/README.md)准备，Nacos 使用项目受控的[回环限制](../../../../../docs/m0-review/README.md)。工具位置用仓库外的 `$lab` 代指，Kafka 依赖与本次输出各用新目录，禁止指向常驻服务。

从仓库根执行，离线构建需已有缓存。每条命令成功再继续。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$out = Join-Path $env:TEMP ('gewu-proxy-' + [guid]::NewGuid())
New-Item -ItemType Directory -Path $out
mvn.cmd -o -B -ntp -f platform/build-support/local-integration/broker.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DoutputDirectory=$out/kafka-libs"
mvn.cmd -o -B -ntp -f platform/pom.xml -pl control-service,package-service,workbench-service -am package
Set-Location platform
python -B -X utf8 build-support/local-integration/pump_reference.py
python -B -X utf8 -m unittest discover -s build-support/local-integration -p test_pump_reference.py
Set-Location workbench-ui
npm.cmd ci --no-audit --no-fund
npm.cmd run build
npm.cmd test
$env:CATALOG_PEER_PYTHON='python'
npm.cmd run test:browser -- source-catalog.spec.mjs graph-pressure.spec.mjs scenarios.spec.mjs run-monitor.spec.mjs home.spec.mjs shared-interaction.spec.mjs
& "$lab/venv/Scripts/python.exe" -B -X utf8 -u tests/acceptance/proxy-review/directory.py `
  --mysql "$lab/mysql/bin/mysqld.exe" --kafka "$out/kafka-libs" --nacos "$lab/nacos/target/nacos-server.jar" `
  --nginx "$lab/nginx/nginx.exe" --loopback "$lab/loopback.jar" --output "$out/round1"
```

## 独立验证

| 层次 | 结果与限制 |
| --- | --- |
| 依赖与构建 | Maven package 12 模块，661 项测试，失败、错误、跳过均为 0。前端锁文件安装、vue-tsc 和生产构建成功，主脚本 504.08 kB，有 Vite 分块提示。未执行全仓 verify |
| 离线预期 | 仓库样本复算逐行相符，均温 13 行、交付订阅 22 行、计算 216 行，反例等 12 项通过。没有使用真实运行输出代替预期 |
| 前端单测 | 144/144。含 [3 项索引测试](../../../unit/proxy-review.test.mjs)，临时合成材料覆盖 12 格正例、缺证、样本混入、连接失败、候选或摘要错配、不同输入和控制侧差异 |
| Chrome 专项 | 49/49，包含受控 HTTP 对端 503、重复页、恢复和空目录，管理响应采用样本。覆盖桌面与窄屏、权限、错接、回执及返回。未运行其余浏览器套件 |

## F1 实际代理范围

[隔离驱动](../directory.py)按独立、混合顺序每次新建 MySQL、Kafka、Nacos、包服务、工作台、控制服务及 Nginx，使用临时身份。外层 Nginx 记录方法、路径、状态及直接上游状态，管理流量经既有联调网关到服务。两轮使用同名授权测试空间，物理库、来源、主题与端口分别隔离。[浏览器驱动](../directory.mjs)不拦截请求，按只读、可写分别启动 Chrome，1366 × 768。

共同输入来自 [v1 三页六点](../../../../../contract-json/src/test/resources/source-catalog/v1/hybrid/page-1.json)，仅替换本次空间、Kafka 实例及对应模式声明的字段路径。独立使用本地 JSONL，文件沿用样本中的“外部泵”显示名，来源以实际实例和获取方式为准。混合使用受控只读 HTTP 样本入口，按页核对本轮身份并调用控制服务核权。该入口只注入固定回应和故障，未验证生产外部目录、凭据交换或外部平台连通。真实 Kafka 用于主题及来源身份，未投送压力事件。未验证跨会话来源目录版本持久化、二级绑定、运行、订阅、备份和换版。C56 需另留完整录像及运行证据。

## 故障与复测

| 来源与证据 | 中断和权限 | 修复及重读 |
| --- | --- | --- |
| [独立 eadd42c82608](local.json) · 端口 54336 · 流 1 / 解析 1 | [文件只有第一页](local-interrupted.png)，无映射入口。恢复完整文件后[只读登记 403](local-reader.png)，独立回读 404 STREAM_NOT_FOUND | [写入及同版重读](local-writer.png)。唯一可写请求返回 200。版本 7，6 点已确认，0 待映射。管理接口 16 条代理记录 |
| [混合 2eb3ffc3b987](hybrid.json) · 端口 51178 · 流 1 / 解析 2 | [第二页连续两次 503](hybrid-interrupted.png)，停在 1/3 页，未登记。从第 1 页重取，后两页固定版本 7。[只读登记 403](hybrid-reader.png)，独立回读 404 STREAM_NOT_FOUND | [写入及同版重读](hybrid-writer.png)。唯一可写请求返回 200。版本 7，6 点已确认，0 待映射。28 条代理记录含 12 次外部目录 GET |

两轮实际使用 MySQL 8.0.46、Kafka 4.1.2 和 Nginx 1.31.10。每轮四库迁移后跨库操作拒绝 24 次。浏览器关闭后使用只读身份重新 GET，逐项确认 `pump-pressure`、来源及解析修订，D001～D003 各有 inlet、outlet，类型 FLOAT64，单位 MPa。两轮字段路径分别为 `properties.inlet/outlet` 与 `properties.p_in/p_out`，按点码对照后六个采集点 ID 一致。44 条业务代理状态与直接上游一致。另见静态 favicon 请求返回 404，未计入业务请求。两轮制品摘要前后一致，临时进程均退出，独占临时目录已释放。

在 `platform/workbench-ui` 执行 `node tests/acceptance/proxy-review/replay-index.mjs` 可离线检查本次两份记录、文档链接及历史 F1～F6 抽查字段。重跑实机时保留原轮，另交新目录和差异。集成期间主线新增 [Worker 调度专项 c5131a6](https://github.com/dengmawei/multimodal-rule-engine/tree/c5131a65a83bdff7f8e0b684ff5ea8feddb9d396/platform/docs/worker-execution)，未参与本轮目录取证，C56 应按冻结版本核对。
