# 正式接收与原始备份联合验收

[任务 #44](https://github.com/dengmawei/multimodal-rule-engine/issues/44) · [原有四种压力报文](../layouts/README.md) · [Kafka 解析](../../kafka-json.md) · [原文保管与恢复](../../../raw-backup/README.md)

## 接口与部署

工作台沿用空间授权的 `GET /api/control/spaces/{space}/acquisition/source?topic=…`。控制面先核实读权、主题和 Kafka 集群及主题 ID，按实际空间、物理实例取得观测，返回前再检查授权期限。新增可选的 `observation` 沿用[原 v1 字段](../README.md#接口和交接)。没有证据的通道省略，两项均无证据时保持原元数据响应。页面点击「刷新来源」重新取数，浏览器按各自有效期自动转为未知。所有时刻都是 Unix 毫秒十进制字符串，页面按北京时间显示。

- **实时接收**由正式单机均温会话 `PointSessions` 记录最近非空 Kafka 批次的接收时刻，观察窗 60 秒。空轮询、来源检查、预览、重刷页面和原文备份均不能续期。过期仍带原来的 `RECEIVING` 样本与有效期，工作台显示停更并保留时间。它只证明收到原文，解析、计算提交和交付要看对应回执。
- **原始备份**由固定 Worker 通过内部只读 `POST /internal/worker/backup-observation` 返回装配状态与本会话最近确认提交时间。控制面用已有固定 Worker 的 OpenFeign 通道和专用控制凭据，查询超时 2 秒。只接受同一 Worker ID、空间和物理实例的回执。观察窗 120 秒。启用、关闭、重试、原文冲突分别用 ENABLED、DISABLED、RETRYING、CONFLICT 表示。可选 `committedAtMillis` 只在归档核对且组提交成功后推进。重试和冲突保留此前的确认时间。精确位点仍需独立核对 Kafka 组。
- **配置**由控制服务 Nacos 项 `gewu.acquisition.backup-worker-id` 指定该采集空间唯一负责备份的 Worker，默认空，保留未知。仅在归属明确且具备固定 Worker 准备接口时设置。需启用 `gewu.run-start.worker-enabled` 和 `gewu.worker-preparation.enabled`，配置既有私有 `worker.origin`、`worker.token` 和对应宿主凭据。指定宿主上该实例没有启用的任务才报告关闭。多宿主分担备份时保持空值。独立备份进程仍可在没有准备接口时运行。旧接口、错配、超时或失联不推断关闭。浏览器拿不到备份凭据。
- **边界**接收时间仅由已有单机取数路径提供。默认 Worker 执行路径没有同等来源回执时显示未知，不能从运行诊断帧或试算反推。未更改执行归属默认值。进程重启不恢复内存观测，同名重建、失权、换空间不得沿用旧实例证据。没有表结构、消费组、提交顺序或写入权限变更。

## 复跑

使用 [Windows 隔离环境](../../../local-integration/README.md)和[受限 Nacos 启动代理](../../../m0-review/README.md)。先在仓库根执行全量校验，确保均温包已经生成，服务启动后不在同一目录重新打包。准备[一次性回环 ClickHouse](../../../raw-backup/verification.md)，从仓库外注入 `RAW_TEST_USER`、`RAW_TEST_PASSWORD` 并指定专用端口。只允许创建本轮随机库。用测试机实际路径设置下列工具变量，输出目录须不存在。测试结束销毁该一次性实例。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US -XX:ActiveProcessorCount=4'
mvn.cmd -B -ntp -f platform/pom.xml verify
Set-Location platform/workbench-ui
npm.cmd ci --no-audit --no-fund
npm.cmd run build
npm.cmd test
$env:INGRESS_EVIDENCE = Join-Path $privateRoot ('fixed-' + [guid]::NewGuid())
npm.cmd run test:browser -- acquisition.spec.mjs source-catalog.spec.mjs
$services = @('--mysql', $mysqld, '--kafka', $kafkaLibs, '--nacos', $nacosJar,
              '--loopback', $loopbackJar, '--nginx', $nginxExe)
& $python -B -X utf8 tests/acceptance/pressure_browser.py @services --output (Join-Path $privateRoot ('pressure-' + [guid]::NewGuid()))
& $python -B -X utf8 tests/acceptance/source_browser.py @services --minio $minioExe --clickhouse-port $port --output (Join-Path $privateRoot ('observations-' + [guid]::NewGuid()))
```

[压力报文驱动](../../../../workbench-ui/tests/acceptance/pressure_browser.py)使用两套独占 Kafka 实例，分别运行 v1 独立和混合样例，并在另一分区检查 v2 单点和多点。[正式接收驱动](../../../../workbench-ui/tests/acceptance/source_browser.py)另建一套环境，沿用仓库既有均温发布、暂停和恢复路径。它取[均温样本](../../../../build-verification/src/test/resources/group-temperature/v1/readings.jsonl)前三条，用发送回执构造预期，逐字节比对 ClickHouse 并用另一 Kafka 客户端读取组位点。每个阶段由[只读浏览器](../../../../workbench-ui/tests/acceptance/source-observation.mjs)经 Nginx 再次登录读取来源，停更等待真实有效期。两条验证路径使用不同的报文和业务对象。

## 2026-12-26 验收环境与固定响应

Windows 11、Java 17.0.19、Maven 3.9.10、Node 24.14.1、Playwright 1.65.1。基线 `de3642a`，业务代码和固定用例 `902b094`，合并 #128 后的联验驱动 `b2820b2`。对比这两个提交，服务和前端生产源码相同。工作台生产主脚本 `index-ZQ0NyygC.js`，SHA-256 为 `9a0c2688dc2ced41bc32d915458297552c8ba2973945328c0eed1d7fa396c591`。

独立检出 `902b094` 执行 [Maven 离线全量 verify](verify.txt)，23 模块 963 项，失败、错误、跳过均为零，含 8 项工程检查。前端类型检查和生产构建通过，Vite 有主包体积告警。合并 #128 后前端单测 219 项通过。Chrome 固定响应的接入与来源目录用例 19 项通过，覆盖 1440 和 390 两种试解析宽度及五档采集点返回视口。

- 独立样例入口为 0.40 MPa。混合来源将 p_in 改成 0.40，试解析后删去末尾大括号。[失败仍保留 0.40 和 1.38](preview-stale-1440.png)，[多点窄屏](preview-multi-390.png)也保留上次记录。失败不得套用或登记。单点错码定位到 /point。
- 固定有效期推进 61 秒后接收停更。HTTP 503 后保留原观测时间，各通道可独立恢复。另覆盖重复键、异源响应、授权移除、同名重建、[备份重试后冲突](conflict-390.png)和确认时间晚于观测时间的拒绝。固定时钟为 12 月 22 日，不能当作实机时间。

## 真实代理与独立对账

Chrome 159.0.8154.113 通过 Nginx 访问生产构建，后端使用独占 Nacos、MySQL 8.0.46、Kafka 4.1.2、MinIO、包服务、工作台、控制服务和固定 Worker。ClickHouse 25.3.6.56 运行于本轮 QEMU 虚拟机，仅映射回环 HTTP 端口。使用隔离测试身份，观测账号仅有读取和采集读取权限。独立均温会话显式使用原有 `point-execution-owner=control`，原始备份由 `pump-host` 负责。

[接口时间与核对结果](observations.json)中，initial.inactive 是同一页切换至第二个实例后的独立响应。运行提交序号和 Kafka 下一位置各自核对，仅在本轮单分区逐条样本中数值相同。

| 操作与预期 | 实机结果（北京时间） | 运行提交序号 | 备份组下一位置 | 归档行数 |
| --- | --- | ---: | ---: | ---: |
| 启动前查两个主题，不能从连接成功推断正式接收 | 主来源已启用备份，另一实例[已关闭](disabled.png)，均无接收观测 | — | — | — |
| 启动后写位置 0、1，核对接收与备份 | [接收中](receiving.png)，最后接收 20:44:44，最近确认提交 20:44:46 | 2 | 2 | 2 |
| 暂停后写位置 2，等超过 60 秒，原时间不得变化 | [停更且备份继续](stale.png)，接收仍为 20:44:44，最近确认提交推进到 20:44:59 | 2 | 3 | 3 |
| 恢复原运行，不能重复归档 | [接收恢复](resumed.png)，接收更新至 20:46:09，最近确认提交未变 | 3 | 3 | 3 |
| 停止运行后终止本轮 Worker，不能误报备份关闭 | [备份未知](unavailable.png)，仍可核实 Kafka 实例。实时接收展示最近 60 秒的接收事实，不能据此判定规则仍在运行 | — | — | — |

### 两种压力来源和两种 JSON 布局

另两套环境仅启用采集与目录，不接正式接收和备份观测。预览前后两通道均为未知，零登记请求。[八次代理回执](pressure.jsonl)均为 HTTP 200。位置 1 的业务错误全部返回零读数，页面保留原分区上次成功值，不能批量登记。每次核对完整声明、实例、修订、分区、位点和读数。界面按原文保留 0.40 的小数位。

| 来源、版本与解析修订 | 位置 0 预期与实测 MPa | 位置 1 错误定位 |
| --- | --- | --- |
| 独立 v1 修订 1 | [0.40 和 1.10](local-0.png) | [损坏 JSON，根路径](local-1.png) |
| 独立单点 v2 修订 3 | [0.40](single-0.png) | [缺 /value](single-1.png) |
| 混合 v1 修订 2 | [0.50 和 1.38](hybrid-0.png) | [损坏 JSON，根路径](hybrid-1.png) |
| 混合多点 v2 修订 4 | [0.50 和 1.38](multi-0.png) | [缺 /data/p_out](multi-1.png) |

## 异常与交接

首次跳过测试打包未生成均温 ZIP。另一次验证与服务共用目录，Windows 无法重命名运行中的 JAR，压力代理等待响应超时。重新生成算子包和服务包，全量 verify 在独立检出目录完成，双来源从新环境重跑。一次 Worker 启动因来源列表与私有路径分属不同配置源而报 INVALID_RAW_REGISTRATION。按 Nacos 模板将凭据文件占位符与其余来源字段放在同一列表项中，实际路径从环境读取。该轮还遇到 Windows 长路径清理失败，后续驱动使用扩展路径。以上中断轮次均不计通过。

关联 [#43](https://github.com/dengmawei/multimodal-rule-engine/issues/43) 工作台会话、[#42](https://github.com/dengmawei/multimodal-rule-engine/issues/42) 空间与来源契约、[#53](https://github.com/dengmawei/multimodal-rule-engine/issues/53) Kafka 解析和 [#51](https://github.com/dengmawei/multimodal-rule-engine/issues/51) 原始备份。后续 [#54](https://github.com/dengmawei/multimodal-rule-engine/issues/54) 目录登记与资产绑定沿用原来源身份；此次复跑真实登记、绑定快照和来源目录浏览器用例。独立与混合指压力契约样例，两种部署的外部目录联验另见[双模式代理矩阵](../../../joint-review/frontend.md)。

本轮未验生产集群、跨机时钟漂移、多 Worker 备份归属、在线修改同一来源开关、ClickHouse 集群切换和 TTL 到期。备份故障重试与冲突的页面展示使用固定响应，存储侧断连与冲突历史实测见[原始备份复核](../../../raw-backup/verification.md)。v2 保留只读采样边界。
