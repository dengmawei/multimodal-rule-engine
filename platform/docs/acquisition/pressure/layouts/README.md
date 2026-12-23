# F1 四种压力报文与来源观测复核

[议题 #44](https://github.com/dengmawei/multimodal-rule-engine/issues/44) · [原有双来源证据](../README.md) · [Kafka 解析契约](../../kafka-json.md) · [原始备份边界](../../../raw-backup/README.md)

2026-12-22 至 23 日，北京时间。干净任务分支由已合并的 `d1e8eb5` 快进到 `7664da56f1246830e239f63b919f144f192426d2`。受测工作台和脚本为 `80c32ee1a4979dc6107a0580bfdfb05305679c2c`，服务沿用该基线。生产包 `index-D1gcpB5O.js` 的 SHA-256 为 `d52e19e79f6e0c447e18268c85bcfcb13f9688d74ea61e2de000f7ac25b9bda8`。

## 真实代理与 Kafka 采样

[独占环境驱动](../../../../workbench-ui/tests/acceptance/pressure_browser.py)按独立、混合两种来源各启动一套回环 MySQL 8.0.46、Kafka 4.1.2、Nacos、三个 Spring 服务和 Nginx。Chrome 159.0.8154.113 经 Nginx 访问生产包，用临时只读身份核对授权主题列表及实例。报文为[契约样本](../../../../contract-json/src/test/resources/source-catalog/)，两种模式指样例布局与来源，未接生产外部目录。每套使用独立随机端口、临时库和新主题，分区 0 写入 v1 第 1、4 条报文，分区 1 写入 v2 的 `message.json`、`missing.json`。每个分区核对投递回执位置 0、1。

在「数据接入 → JSON 试解析」选样本，套用声明到已核对的 Kafka 实例。按下表选择分区，采样条数填 1，从位置 0、1 各执行一次「采样预览」。[浏览器断言](../../../../workbench-ui/tests/acceptance/pressure.mjs)核对服务回显的完整声明、位点、读数条数及页面值。错误记录应为零读数，页面保留本分区上次成功值，隐藏登记入口。

| 样本和解析修订 | 分区 | 位置 0 实测 MPa | 位置 1 拒绝指针 |
| --- | --- | --- | --- |
| v1 独立，1 | 0 | [0.40、1.10](local-0.png) | [损坏 JSON，根路径 /](local-1.png) |
| v2 单点，3 | 1 | [0.40](single-0.png) | [缺值 /value](single-1.png) |
| v1 混合，2 | 0 | [0.50、1.38](hybrid-0.png) | [损坏 JSON，根路径 /](hybrid-1.png) |
| v2 多点，4 | 1 | [0.50、1.38](multi-0.png) | [缺出口 /data/p_out](multi-1.png) |

八次预览均返回 HTTP 200，四次错误均无读数，未发登记请求。单点的服务读数为 `0.4`，页面核对原文字面值后展示 `0.40`。两套来源实例分别为 `kafka.qpvz9DmBR2eSrI4W7RAnDA.JPAjltccT76tbRgFZr2d9Q` 和 `kafka.lqhRMobzQj-920K_HIB7uA.5rhqwuXITW-M7cW3LLZ6Zw`。两套真实 `GET source` 均未返回 `observation`，预览前后接收和备份都显示「未知」。

## 本地试解析与固定响应

[固定响应和浏览器操作](../../../../workbench-ui/tests/browser/acquisition.spec.mjs)在 1440、390 宽度执行，时钟从 2026-12-22 10:03:04 北京时间起算。以下接收和备份均为前端模拟。

- [初始连接](preview-local-1440.png)显示接收中、原始备份已关闭。混合来源把入口从 0.50 改为 0.40 后试解析，再删掉末尾大括号。页面提示无效 JSON，保留 0.40 和 1.38 并标明过期。接收有效期 60 秒，备份有效期 120 秒，快进 61 秒后[接收停更、备份仍关闭](preview-stale-1440.png)。
- 刷新来源模拟 HTTP 503，[两项观测中断](interrupted-1440.png)并保留上次时间。先恢复接收，再单独恢复备份，[两项分别更新](recovered-1440.png)。同名实例重建或授权列表移除原主题后，旧实例及观测失效。
- 单点错码定位到 `/point`。多点输入 0.40 再破坏 JSON，[上次成功记录](preview-multi-1440.png)可核对，[窄屏错误](preview-multi-390.png)可定位。输入未解析或失败时禁止套用，编辑和套用均未向接入接口发送 POST。

## 接口修订与交接

[控制服务](../../../../control-service/src/main/java/io/gewu/platform/control/api/AcquisitionController.java)沿用空间下的 `/api/control/spaces/{space}/acquisition`。GET topics 提供授权主题，GET source 核对集群、主题实例和分区。POST preview 沿用 topic、stream、partition、position、limit。v2 随流声明携带 layout，单点加 pointCodePointer，固定路径取值，逐项核对来源、修订、位点、时间、字段和数值。额外元数据不回显，异常不拼接部分读数。只套用声明，不上传本地样本。

可独立合并四种样例、两种 v2 只读采样和授权变更处理。现有目录和登记适配仍限定 v1，v2 禁止同步、登记和直接打开该声明的目录。未实现任意布局编辑。后续登记需连同 layout 做整份声明核对。切换来源、声明或分区时原采样作废。

[备份配置](../../../../worker-service/src/main/java/io/gewu/platform/worker/config/RawBackupConfiguration.java)由 Worker 按来源启用。本次只验证备份单测和前端显示，未直连 ClickHouse、修改开关或启动正式接收。待控制面按空间与物理实例提供授权观测后，需实测正式接收停更和恢复、独立关闭和启用备份、观测时间及过期。现有固定响应沿用[前端约定](../README.md)，不能替代该项验收。若服务新增观测，应同步调整代理用例中检查字段缺失的断言，按真实状态核对。

## 构建、异常与复跑

Windows 11、JDK 17.0.19、Maven 3.9.10、Node 24.14.1、Playwright 1.65.1。定向 Java 测试 24 项通过，含来源目录 8、JSON 布局 3、接入服务与配置 7、原始备份 6。前端类型检查、构建、141 项单测、接入浏览器 15 项和来源目录浏览器 3 项通过。未跑全量 Maven verify 和其余浏览器套件。

快进后按锁文件恢复缺少的 fflate。首次类型检查发现拒绝结果缺少预览字段，统一空值结构后通过。Vite 提示主包 504.08 kB 超过默认告警阈值。12 月 22 日独立模式已完成，混合模式在服务启动阶段被工作区重启打断，该次不计通过。23 日核对构建包摘要一致后使用全新环境单跑 `--mode hybrid`。

从仓库根目录执行。按[本地集成说明](../../../local-integration/README.md)准备隔离工具，设置 `$lab` 指向工具目录，使用[回环限制](../../../m0-review/README.md)。报告目录须在仓库外且尚不存在，默认跑两种模式。

```powershell
mvn.cmd -B -ntp -f platform/pom.xml -pl control-service,package-service,workbench-service,worker-service -am package '-Dtest=AcquisitionServiceTest,KafkaRawBackupTest,*Kafka*Decod*Test,*Acquisition*Test' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -f platform/pom.xml -pl contract-json -am test '-Dtest=JsonLayoutTest,SourceCatalogJsonCodecTest' '-Dsurefire.failIfNoSpecifiedTests=false'
Set-Location platform/workbench-ui
npm.cmd ci --prefer-offline --no-audit --no-fund
npm.cmd run build
npm.cmd test
$env:INGRESS_EVIDENCE = Join-Path $env:TEMP ('pressure-' + [guid]::NewGuid())
npm.cmd run test:browser -- acquisition.spec.mjs
npm.cmd run test:browser -- source-catalog.spec.mjs
$out = Join-Path $lab ('pressure-' + [guid]::NewGuid())
& "$lab/venv/Scripts/python.exe" -B -X utf8 tests/acceptance/pressure_browser.py `
  --mysql "$lab/mysql/bin/mysqld.exe" --kafka "$lab/kafka-libs" `
  --nacos "$lab/nacos/target/nacos-server.jar" --loopback "$lab/loopback.jar" `
  --nginx "$lab/nginx/nginx.exe" --output $out
```
