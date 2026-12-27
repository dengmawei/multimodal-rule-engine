# PRESSURE 普通采样启动与运行回读 · #174 / #148

2026-12-27 北京时间。**发布与启动确认，运行和版本回读一致。阶段进度未就绪，交付未核实。** 本轮无 managed-runs 请求。旧受管服务[拒绝路径和 502 记录](../managed-http/README.md)保留。

## 交接

dengmawei/multimodal-rule-engine · dengmawei/m3-fe26-release-transfer。接续时工作区干净，HEAD 和远端均为 `fc9fcc451e7c500c3447960286d0e5df9f461db4`，已确认 FE20 `e3d98282830fc221c3709734e45b063c344967a1` 为祖先。按远端核实的 C103 `51291c526b719aabbc752a0268ef6faf2716bd50` 合入，提交 `6162b15109e3c7571e863ba893d5bb556936c93a`，树与预合均为 `307b9c2d3f8dfec29efce8a8f843f41a1fc8b8f5`。代码与夹具 `2737148c2762afa7b6584c0e35267b576126bcbd`，在 workbench-ui 执行 `git log -1 --format=%H -- tests/review/sampling-pressure` 取证据版。主线集成和签收待协调端。

## 运行证据

[入口](../../acceptance/sampling/pressure.py)复用原 [sampling_services.py](../../../../build-support/local-integration/sampling_services.py) 的 PRESSURE exercise，脚本 Git blob ddc1444d6815608af0973730c93e9d5802f8197d。临时 Nacos 分组、独占 MySQL、MinIO、Kafka、四个服务和本地目标 A 供两个前端流程共用。原探针负责安装、建模、冻结、存草稿、审批和写命令。仅本轮进程转送 scenario-publication 和 point-rules 经独立 Nginx 63724 到工作台 58632 与控制 53640。Chrome 直接加载 dist，沿用相同临时主体，无响应拦截、无浏览器命令写入。详见[服务和配置摘要](services.json)、[代理日志](proxy.txt)。

| 检查 | 预期和实测 |
| --- | --- |
| 权限 | 原稿 PRESSURE R1、G1 快照 R1，目录修订 5。未批准时脚本与[页面](denied.png)均取得 [403 SAMPLING_PUBLICATION_DENIED](denied.json)，无定位。原探针精确审批、重启原工作台后返回原图 771c47e6-0186-48a3-9c01-5e46848e1b65 和 R1 计划。审批和启动后原稿仍 PARTIAL |
| 发布、启动 | 原脚本各 POST 一次并分别 GET 原请求。publish 推进控制修订 0→1，CONFIRMED / IDLE，未生成运行。start 推进 1→2，CONFIRMED / RUNNING，运行号 run-4eff6788-3d7e-47db-990f-5970aa2ffee2，版本 V1。runtime-plan 对齐相同指纹、版本、运行，五阶段各一个分区、一个键 |
| FE26 查证 | [浏览器](approved.json)只用 GET 重读原修订计划、[发布](publish.png)和[启动](start.png)原命令及当前版本，与脚本两份回执逐字段相同。未补全草稿或打开写入口。两次 POST 均来自脚本 |
| FE20 往返 | [总览](summary.png)按原运行、组、版本、修订和计划匹配，进入[诊断](detail.png)后返回同一运行行并恢复焦点。WAITING_INPUT，提交和交付均 NONE。查询阶段返回 404 POINT_OBSERVATION_NOT_FOUND，未显示曲线，无成员读数、交付记录或实际目标签收。静态 favicon 缺失与业务无关 |

[复测摘录](regression.txt)包含 Maven 定向打包 39 项、均温档案 1 项、工作台构建和 291 项单测、固定响应 Chrome 29 项，全部通过。Vite 入口 630.93 kB 有体积警告。首次入口少传 MinIO 参数，已保留失败记录，修正后换空环境重跑。未做全量 Maven verify、全部 Chrome 套件、吞吐、其他四图或投递复核。需后续提供真实逐阶段观测、输入和逐目标证据再测。

## 复跑

Windows，JDK 17、Maven 3.9.10、Python 3.11.9、Node 24.14.1、npm 11.11.0、Vue 3.5.46、Vite 8.3.8、Playwright 1.65.1、Chrome 159.0.8154.113、Nginx 1.31.10。按[隔离依赖说明](../../../../docs/local-integration/README.md)准备 Python requirements、Kafka 4.1.2、Nacos 2.5.2、MySQL 8.0.46、MinIO 和离线 Maven 缓存。NACOS_JAR 指向发行包 target/nacos-server.jar，保留同版 conf/application.properties。MYSQLD、MINIO_EXE、NGINX 只指定可执行文件，GEWU_JOURNAL_KAFKA_LIBS 指向 Kafka 库目录。每轮由入口创建新实例、凭据、端口、数据卷、主题和配置分组。在 platform 执行，逐项核对退出码。

```powershell
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2'
mvn.cmd -o -B -ntp -pl control-service,worker-service,package-service,workbench-service,operator-examples/field-calculation,operator-examples/result-output -am package '-Dtest=ArchiveTest,OutputMappingTest,SamplingCompilationTest,SamplingPublicationTest,SamplingGateTest,SamplingObservationTest,StageObservationControllerTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 operator-examples/result-output/package-operator.py
Set-Location workbench-ui
mvn.cmd -o -B -ntp -f ../pom.xml -pl operator-examples/group-temperature -am test '-Dtest=PackageArchivesTest' '-Dsurefire.failIfNoSpecifiedTests=false'
npm.cmd ci --prefer-offline --no-audit --no-fund
npm.cmd run build
node --test --test-concurrency=1 tests/unit/*.test.mjs
node node_modules/@playwright/test/cli.js test graph-temperature.spec.mjs graph-pressure.spec.mjs run-monitor.spec.mjs transfer-archive.spec.mjs window-evidence.spec.mjs --workers=1 --grep '采样查证|候选|发布|启动|归档|交接|接续|激活|controlScope|commands|授权拒绝|原版本|运行换版|失权|managed-|backlog-|原窗|同窗'
python -B -X utf8 tests/acceptance/sampling/pressure.py
```

上游配置会读取均温包目录，故单独运行 PackageArchivesTest。独立验证目录是 node_modules/sampling-live-*。输出包括脚本、授权前后 Chrome 分项结果和 Nginx 审计，不复制服务日志、凭据、安装材料或本机路径。不要将独立依赖放进 npm ci 将重建的目录。
