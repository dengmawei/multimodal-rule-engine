# F1 来源与压力试解析

2026-12-26 更新见[正式接收与原始备份联合验收](observations/README.md)。下方“待联调”描述的是首次交付时的接口。

后续复测见[四种压力报文与来源观测](layouts/README.md)，含 v2 单点、多点和原有 v1 两种来源的代理结果。下文保留首次交付记录。

[工作项 #44](https://github.com/dengmawei/multimodal-rule-engine/issues/44) · [来源契约 v1](../../source-catalog/README.md) · [操作入口](../../../workbench-ui/README.md)

2026-12-22，Windows 11 x64，Node 24.14.1，Playwright 1.65.1。工作台提交 `9af2964`，生产构建 `index-C60yXcCD.js`。样本、代理读取和正式消费分开验证。

在数据接入页打开「JSON 试解析」，选择独立或混合来源。把入口压力改成 `0.40`，点击「试解析」核对字段和原值。解析错误时显示上次成功记录。合成样本只在页面内存里处理。切换来源样例或还原样本会重置输入。

核对当前 Kafka 实例后，可把样本的流 ID、字段和修订套用到该实例，再指定分区与位置，点击「采样预览」。这一步重新读取 Kafka。只有整批成功并核对目录后才显示登记操作。刷新来源会重新获取授权并重置流声明。

## 固定响应与本地输入

| 操作和独立预期 | 浏览器实测 |
| --- | --- |
| 打开数据接入的 JSON 试解析，选择独立来源。按 [local](../../../contract-json/src/test/resources/source-catalog/v1/local/) 比对流修订 1、解析修订 1 | [D001 入口 0.40、出口 1.10 MPa](preview-local-1440.png)，小数位保留 |
| 切换到 [hybrid](../../../contract-json/src/test/resources/source-catalog/v1/hybrid/)，解析修订 2。原文先写出口，按声明先读入口。把 p_in 从 0.50 改为 0.40，再删掉末尾大括号 | [试解析失败与上次成功记录](preview-stale-1440.png)，仍为 0.40 和 1.38 MPa，[手机输入与错误](preview-stale-390.png)。输入不发请求，不入登记批次 |
| 模拟接收有效期 60 秒、备份关闭有效期 120 秒。浏览器快进 61 秒，随后让来源请求返回 503 | 接收由接收中变为停更、未知，最后观测仍为北京时间 10:03:04。备份仍显示已关闭。503 后两项未知，保留观测时间 |
| 同名主题更换实例，旧观测和旧登记资格均应失效 | 来源重新核对后旧实例时间、备份状态和登记入口均未沿用。无权限或来源重建清理原来源 |

## 真实 Kafka 与 Nginx

[隔离驱动](../../../workbench-ui/tests/acceptance/pressure_browser.py)为每种模式新建独立的 MySQL 8.0.46、Kafka 4.1.2、Nacos 和 Nginx 环境。Chrome 经 Nginx 连接生产构建和三个 Spring 服务，使用只读身份。[浏览器脚本](../../../workbench-ui/tests/acceptance/pressure.mjs)检查来源、声明回显、实际位置、读数和登记请求。这里使用合成的业务报文，没有访问外部生产目录。

从每份 `records.jsonl` 取第 1 条完整报文和第 4 条缺尾括号的原文，按顺序写入新主题分区 0。独立预期为两条压力读数和零条读数。新主题的回执位置是 0、1，示例文件的 100、102 不作为本轮位点。按实际授权空间和新实例替换声明的来源，其他字段按 `stream.json` 逐项比对。

| 服务与来源 | 位置 0 | 位置 1 |
| --- | --- | --- |
| `c212a94` 独立，Chrome 159.0.8154.112 | [入口 0.40、出口 1.10 MPa](local-0.png) | [拒绝损坏 JSON，保留 0.40](local-1.png) |
| `c212a94` 混合，Chrome 159.0.8154.113 | [入口 0.50、出口 1.38 MPa](hybrid-0.png) | [拒绝损坏 JSON，保留 0.50](hybrid-1.png) |
| `e684e44` 独立，Chrome 159.0.8154.113 | [入口 0.40、出口 1.10 MPa](verified-local-0.png) | [拒绝损坏 JSON，保留 0.40](verified-local-1.png) |
| `e684e44` 混合，Chrome 159.0.8154.113 | [入口 0.50、出口 1.38 MPa](verified-hybrid-0.png) | [拒绝损坏 JSON，保留 0.50](verified-hybrid-1.png) |

两种来源的预览均返回 HTTP 200。位置 0 有两条读数，位置 1 返回根指针 `/` 和空读数，保留上次成功采样且没有登记按钮。全程零登记请求。实际来源接口只返回 Kafka 元数据，页面接收与备份均为未知。接收停更与备份关闭只在固定响应中验证。

首次隔离环境在 Nacos 等待监听时超时，未进入业务断言。新建环境后通过。后续一次新版服务验证与跨页回归遇到客户端重启，中断轮次不计通过。复测在独立工作区打包 [#53 解析服务提交](https://github.com/dengmawei/multimodal-rule-engine/commit/e684e44dca46811452b9a77a3a359e5bf8665d6c)，沿用工作台提交 `9af2964` 的 dist、两个 pressure 联验脚本和锁定依赖。两份工作台主脚本的 SHA-256 同为 `64b2b4419e488fd978cb72e87f1569790c2639faeb85da94d488d4a7290d73e3`。

## 复跑

[单测](../../../workbench-ui/tests/unit/pressure.test.mjs)直接比对两份流声明与原文，覆盖重复键、损坏、缺项、跨来源、类型和过期判断。[浏览器用例](../../../workbench-ui/tests/browser/acquisition.spec.mjs)使用固定响应，覆盖 1440、390 宽度的试解析和观测恢复，另回归五档视口的采集点往返。工作台单测 116 项、接入浏览器 12 项通过。首页、工作台与调试工作区回归另有 24 项通过。未跑其余浏览器套件。

从仓库根目录使用 JDK 17、Maven 3.9.10 和[隔离环境](../../local-integration/README.md)执行。服务打包跳过 Java 单测，未执行全量 Maven verify。下例按测试机实际位置设置 `$lab`，Nacos 采用 [JDK 17 回环限制](../../m0-review/README.md)，报告目录须不存在。每一步成功后再继续。

```powershell
mvn.cmd -B -ntp -f platform/pom.xml -pl control-service,package-service,workbench-service -am package -DskipTests
Set-Location platform/workbench-ui
npm.cmd ci --prefer-offline --no-audit --no-fund
npm.cmd run build
npm.cmd test
$env:INGRESS_EVIDENCE = Join-Path $env:TEMP ('ingress-' + [guid]::NewGuid())
npm.cmd run test:browser -- acquisition.spec.mjs
npm.cmd run test:browser -- workspace.spec.mjs home.spec.mjs
& "$lab/venv/Scripts/python.exe" -B -X utf8 tests/acceptance/pressure_browser.py `
  --mysql "$lab/mysql/bin/mysqld.exe" --kafka "$lab/kafka-libs" `
  --nacos "$lab/nacos/target/nacos-server.jar" --loopback "$lab/loopback.jar" `
  --nginx "$lab/nginx/nginx.exe" --output "$lab/pressure-results"
```

## 接口和交接

工作台复用空间会话下的 `/api/control/spaces/{space}/acquisition`。GET topics 和 GET source 核对授权主题、集群及主题实例。套用样例只替换声明，保留当前空间、实例和 Kafka 采样参数。POST preview 使用 v1 流与分区、位置、条数。成功结果仍需核对目录，整批异常禁止登记。改流、字段、修订、分区或来源会丢弃上次读数。试解析和观测不提交正式进度，不修改备份开关，不改动原批次查证及绑定流程。

以下是 GET source 可选字段的**前端联调约定**，仅固定响应提供。服务未提供时，页面显示未知。前端按空间和物理实例校验归属，按通道独立判断有效期。时间使用十进制字符串表示 Unix 毫秒。到期、缺报、无效时刻和迟到响应不能续报正常。点击刷新来源可重新取数。

```json
{
  "observation": {
    "formatVersion": 1,
    "source": {"spaceId": "plant-a", "sourceInstanceId": "kafka.lab.tempA"},
    "reception": {"state": "RECEIVING", "observedAtMillis": "1797904984000", "validUntilMillis": "1797905044000"},
    "backup": {"state": "DISABLED", "observedAtMillis": "1797904984000", "validUntilMillis": "1797905104000"}
  }
}
```

接收可用 RECEIVING、STOPPED、STALE、FAILED，备份可用 ENABLED、DISABLED、STALE、FAILED。

**待联调**　[Kafka 接入 #53](https://github.com/dengmawei/multimodal-rule-engine/issues/53) 的采样接口不报告正式消费组进度。[原始备份 #51](https://github.com/dengmawei/multimodal-rule-engine/issues/51) 的 `b657978` 在 Worker 内按物理来源启用备份，未新增工作台可读的控制接口。工作台不读取 Worker 凭据或直连 ClickHouse。待控制服务按授权来源提供观测后，需用正式接收中断、恢复、独立关闭备份和重新启用的实际时间重新验收。此次未验生产平台、外部目录、v2 自定义布局或正式消费组位点。后续 [目录与一级映射 #54](https://github.com/dengmawei/multimodal-rule-engine/issues/54) 应保留完整来源身份，不可按同名设备、点码合并来源。
