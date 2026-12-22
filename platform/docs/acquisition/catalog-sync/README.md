# F1 目录同步与一级映射

[工作项 #54](https://github.com/dengmawei/multimodal-rule-engine/issues/54) · [受测提交 be30d89](https://github.com/dengmawei/multimodal-rule-engine/commit/be30d8909965c3c641909ea4071e96a599274543) · [来源契约 v1](../../source-catalog/README.md) · [采集目录事务](../README.md)

2026-12-22，北京时间。基于 `056fe72`，Windows 11 x64，Node 24.14.1，Playwright 1.65.1，Chrome 159.0.8154.113，Python 3.11，JDK 17.0.19，Maven 3.9.10。生产构建主脚本 `index-COHhpGaX.js`。

## 操作与接口

1. 数据接入页选择授权主题。已有声明可读回对应流 ID、流修订、解析修订及字段。压力样本可从「JSON 试解析」选择独立或混合来源，再将声明套用到实际实例。「目录同步」进入独立子视图并清空未提交的采样预览。
2. 本地取数沿用 `GET /api/control/spaces/{space}/acquisition/catalog`，按流及两项修订查询，每 20 台设备续读一次。每页校验实例、声明、点号和游标。仅首次明确返回 404 STREAM_NOT_FOUND 视为尚未登记。已有采集点 ID 不可在此修改。
3. 「同步外部目录」请求同源管理前缀下的 `GET /v1/spaces/{spaceId}/sources/{sourceInstanceId}/catalog`。首查 pageNumber=1，续页固定 snapshotVersion。宿主须逐页鉴权、核对来源和代换对端凭据，禁止透传工作台令牌给外部平台。当前仓库的采集 Nginx 联调模板只覆盖本地控制接口，未接入生产外部目录代理。没有受控入口时会提示读取失败。
4. 「导入文件」使用 [v1 CSV](../../../contract-json/src/test/resources/source-catalog/v1/local/catalog.csv) 或每行一个完整 Page 的 UTF-8 JSONL，页面上限 4 MiB。Excel 请先用[已有转换器](../../../build-support/local-integration/source_catalog_file.py)输出 JSONL。文件和外部页共享来源、版本、设备与测点检查。文件内容不能授予读写权限。
5. 在空间和物理来源一致后，用设备 ID、点码对照声明的路径、类型及单位。版本是最长 128 位的十进制字符串。同来源同版逐项比较且顺序必须相同。页面只在本次空间会话记住最近完整读取的来源版本，版本与登记回执分开显示。
6. 新点由操作者填写采集点 ID。核对后向 `POST /api/control/spaces/{space}/acquisition/registrations` 一次提交新增设备及全部声明字段，最多 100 台，不拆批。登记仍由服务核对写权、主题实例及冻结声明。结果未知时冻结原批次，可查证目录或重发相同请求。进入采集目录后沿原有来源、流、修订和采集点 ID 转至业务资产。

## 分层对照

### 固定响应和本地文件

[单测](../../../workbench-ui/tests/unit/source-catalog.test.mjs)直接按 v1 固定文件检查期望。[浏览器](../../../workbench-ui/tests/browser/source-catalog.spec.mjs)用 Vite 和固定控制响应，在 1440 和 390 宽度操作实际页面。

| 输入与预期 | 实测 |
| --- | --- |
| 混合来源 7 版，三页各两点。D001.inlet 应取 properties.p_in，独立来源 3 版的同码点应取 properties.inlet | [外部目录六点](mapping-1440.png)、[窄屏](mapping-390.png)。切换后独立来源四点，分别登记 ext1-inlet、plant1-inlet，两次请求实例不同 |
| 模拟登记已写但回执 503。查证前应禁止改批次 | 原批次冻结，查回 6 点后解锁。随后模拟 1、3 断页，已确认六点均可见且没有登记按钮。[桌面](gap-1440.png)、[窄屏](gap-390.png) |
| 7 版后收到 6 版、同版改名、同版重读、403 | 分别提示旧版迟到、同版冲突、零待映射、无权读取。拒读后不显示缓存点号。重读同一 CSV 不再提交 |
| JSONL 缺尾页、跨来源、单台缺字段，随后换成完整新版 | 前三次均无登记，重读 7 版显示六点待映射。单测另验超安全整数版本、重复路径、转义键及本地续读失败 |

### 受控只读 HTTP

浏览器测试宿主把请求的路径和查询交给[回环对端](../../../build-support/local-integration/source_catalog_peer.py)，使用临时对端令牌。外部 HTTP 为实际请求，工作台授权与登记为固定响应。按 gap、unavailable、duplicate、complete、empty 顺序分别启动对端。

- 缺第 2 页时请求两次后拒绝。第 2 页返回 503 时只重试一次，共三次后提示不可用。
- 第 2 页重发第 1 页时请求四次得到完整 6 点，登记一次。[同版重读](http-complete.png)零新增。[空目录 8 版](http-empty.png)本地保留 6 点。两次都没有新写入。

### 隔离服务与数据库

[隔离驱动](../../../workbench-ui/tests/acceptance/catalog_browser.py)创建独立的 Kafka 4.1.2 双分区主题、MySQL 8.0.46、Nacos 和 Nginx。Chrome 经代理加载 dist 和三个 Spring 服务。[浏览器脚本](../../../workbench-ui/tests/acceptance/catalog.mjs)将 CSV 的空间和来源替换为本轮实际身份，字段和版本不变。每种账号关闭浏览器后，另开数据库连接依次核对流声明、设备和采集点表。

| 操作与独立预期 | 实测 |
| --- | --- |
| 只读账户确认 2 台 4 点，应拒绝且三表为空 | [403，当前只读](reader.png)，行数 0 / 0 / 0 |
| 写入账户两次导入同一文件，应只提交一次，第二次从真实目录读到相同四个点号 | [一次 200，同版零增量](writer.png)，行数 1 / 2 / 4 |

首次测试主题只有一个分区，双分区元数据检查失败，未进入业务验收。改用两个分区后重跑，保留两份元数据核验。

## 复跑与交接

工作台单测 124 项、所列浏览器用例 42 项通过，包含匹配到的调试工作区用例。服务打包跳过 Java 测试，未执行全量 Maven verify 和其余浏览器套件。按[本机隔离约定](../../local-integration/README.md)准备依赖，Nacos 使用 [JDK 17 回环限制](../../m0-review/README.md)。从仓库根目录逐步执行，`$lab` 为仓库外隔离工具目录，每次使用新输出目录。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp -f platform/pom.xml -pl control-service,package-service,workbench-service -am package -DskipTests
Set-Location platform/workbench-ui
npm.cmd ci --no-audit --no-fund
npm.cmd run build
npm.cmd test
$env:CATALOG_EVIDENCE = Join-Path $env:TEMP ('catalog-' + [guid]::NewGuid())
$env:CATALOG_PEER_PYTHON = 'python'
npm.cmd run test:browser -- source-catalog.spec.mjs acquisition.spec.mjs assets.spec.mjs workspace.spec.mjs
& "$lab/venv/Scripts/python.exe" -B -X utf8 -u tests/acceptance/catalog_browser.py `
  --mysql "$lab/mysql/bin/mysqld.exe" --kafka "$lab/kafka-libs" `
  --nacos "$lab/nacos/target/nacos-server.jar" --loopback "$lab/loopback.jar" `
  --nginx "$lab/nginx/nginx.exe" --output "$lab/catalog-results"
```

本次验证覆盖前端、受控来源对端和本地登记事务。未接入外部生产平台、生产凭据交换或跨会话版本发布服务。当前登记接口只接收主题、流和设备字段映射，不持久化来源版本与显示名称。C41、C61 接入后需补验逐页授权、提交时版本复核、跨用户并发和刷新后旧版拒绝。FE04 继续按完整来源、流修订和已确认采集点进入资产绑定。空目录和缺项均不能触发自动解绑、删除或停用。
