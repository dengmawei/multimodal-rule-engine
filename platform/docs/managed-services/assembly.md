# 同组制品的五图联验核账

2026-12-29 北京时间。范围为 #175 第六批合并候选。提交、双亲、树、四份制品和各轮收据摘要均见 [核账索引](samples/assembly/index.json)。本轮新增五次正式运行和一次独立试算。实时均温沿用同组制品已通过的运行。本轮六次新增入口均一次退出 0，没有新的失败轮。未写入主线。

## 制品归属

- `c3e93f381a1938a58dc85ef8e27e890b50784dec` 的第一父为 `eaa0c913`，第二父为 `c5ba48ea`。合并前计算和提交后回读的树均为 `8958625442a4869c91539cadee784b526e67b035`。相对 `6dc515f7` 只有 49 份证据及复算文件。保留 [FE20 的全部成功与失败轮次](live-stages.md) 和 [FE26 的代理与直接定位结果](../../workbench-ui/tests/review/sampling-direct/README.md)。
- 复用 `6dc515f7` 在本工作区完整构建的包、工作台、控制和 Worker 服务 JAR。执行前与结束后，四份 SHA-256 均与 [target5 和 compute5](samples/stage-live.json) 一致。九份配置和迁移文件仍对应 [原配置清单](samples/joint/build.json) 的 `configSha256`，只复用配置摘要。各场独立生成临时目录、端口和身份，未回放旧凭据。归档内的 `installed` 和试算的 `window.pins` 可核对业务包。
- FE26 两次计量代理使用同源代码，四份 JAR 的字节摘要均与本组不同。其浏览器证据不纳入本组运行数，本轮分别新建三班历史与全天班运行。未重复全量构建、界面联验及容量测试。

## 五图六次正式运行

| 场景与原件 | 各阶段提交序号 | 同次核验结果 | 终点 |
|---|---|---|---|
| [压差](samples/assembly/pressure.json) | 2、2、2、2、2 | 原报位置 0、1，HTTP 和写点各确认两笔，独立订阅读回 0.7、0.8 MPa | 回环 HTTP、点与同批备份 |
| [实时均温](samples/stage-live.json) 的 compute5 | 4、4、4、3 | 原报 0 至 3，三次 HTTP 写入，25、30、35 ℃ | 回环 HTTP |
| [窗口均温](samples/assembly/window.json) | 6、6、2 | TIMELY，双成员在位置 3 截止，迟到 1 条，26 ℃ | 审计 |
| [机组告警](samples/assembly/alarm.json) | 37、11、11、11、11 | STRICT，15 原报和 22 标记，同一实例第 110 秒触发、第 200 秒恢复，共两次转换，泵数为空且标记 MISSING_OBJECT | 审计 |
| [历史表计](samples/assembly/meter.json) | 9、9、13、11 | 80、6、14、100、60 kWh，合计 260。两个分支各 10 件未结，没有定稿 | 审计 |
| [全天班表计](samples/assembly/meter_timely.json) | 5、5、7、7 | 20、35、55 kWh。班报和独立日报各一份定稿，各 110 kWh、覆盖 86,400,000 ms、未结 0。两个视图不相加 | 审计 |

新增运行均保留未获发布许可时的 403 和 PARTIAL，随后由正式授权发布、启动、签发，原命令和通道按原号查证。撤权后父实例 RUNNING，计算 INTERRUPTED，原因 MANAGED_INTERRUPTED，控制和受管修订均为 2，只剩 STOP。原决定仍为 START。窗口和告警入口在查回原命令及撤权决定相符后记录 `verified.revoked`，没有另存完整撤权响应。计量和压差另有 `revoked`。审计终点的 `deliveryVerified` 均为 false，没有外发目标。

实时均温以 `stage-live.json` 的 compute5 为准。同一运行曾在现场核对过通道、目标、原尝试与父摘要。索引只补原摘录未保留的完整父摘要，按原格式还原服务报告并与当时的 `service.json` 摘要核对。旧入口没有归档整份逐帧通道正文，不从其他运行移植帧或逐目标耗时。

### 计量分支的实际时刻

以下为 Unix 毫秒。班和日分别由原差值批进入独立的日历与截止判断。历史样本保持原时，全天班使用新发布的日历。

| 分支 | 最后计划截止 | 首次接管 | 最后接管 | 实际最后封闭 |
|---|---:|---:|---:|---:|
| 历史班 | 1768694700000 | 1798504677786 | 1798504687538 | 1798504688567 |
| 历史日 | 1768694700000 | 1798504679071 | 1798504688183 | 1798504688946 |
| 全天班 | 1798505240386 | 1798505206792 | 1798505208312 | 1798505240439 |
| 全天班独立日报 | 1798505240386 | 1798505208603 | 1798505209994 | 1798505240761 |

### 压差原件和试算隔离

压差轮使用真实 Kafka、临时 ClickHouse 25.3.6.56 与两个隔离 Redis 5.0.14.1 实例。专用虚机从本机只读 QEMU、内核和运行库启动。原 ClickHouse 归档已不在旧目录，重新获取官方同版本归档并按原 SHA-512 校验。新建临时身份及库，仅转发回环 HTTP 端口，结束后退出虚机。未连接现有服务或外部生产目标。

- Kafka 分区 0 的位置 0、1 与 ClickHouse 全表逐条比对空间、来源实例、分区、偏移与原始字节。独立归档消费组位置为 `[2, null]`，固定 Worker 备份状态 ENABLED。备份与五阶段计算分别核实，未用备份代替正式接管。
- 两个 Redis 实例的同名键互不影响，跨身份拒绝四次，清理后零残留键。此项只核对隔离与认证，没有做恢复试验。
- 目标 A 两次 SEND、一次原尝试 LOOKUP，累计 334,511,900 ns。写点 dp 两次 SEND，累计 710,804,300 ns。两个目标各确认两笔且未知、在途和积压均为零。首次 HTTP 回复丢失后只查原意向，受管撤权后再入通道为 409 RUN_PREPARATION_REQUIRED，未增加 PUT。

[独立试算](samples/assembly/trial.json) 使用另外的图和回合，修订 1，原请求 `isolated` 查证一致，原草稿内容未变，返回 ISOLATED、passed=true、formal=false。没有正式签发、通道或交付原件。

## 复跑

在 `platform/` 下按 [隔离环境说明](README.md) 准备依赖和 `$deps`。本次使用现有四份 JAR、Java 17、Python 3.11、本机 MySQL 8.0.46、临时 Nacos、MinIO 和单节点 Kafka。将 `$out` 指向新建的私有报告目录。每次核对上一步的退出码、批准与拒绝记录后再继续。压差轮另按 [原始备份说明](../raw-backup/verification.md) 提供一次性 ClickHouse 回环端口和临时身份，以及 Redis 可执行文件。

```powershell
$sampling = 'build-support/local-integration/sampling_services.py'
$deps = @('--mysql', $env:MYSQLD, '--kafka', $env:GEWU_JOURNAL_KAFKA_LIBS, '--minio', $env:MINIO_EXE, '--nacos', $env:NACOS_JAR)
python -B -X utf8 $sampling @deps --scenario WINDOW --channel --parent-summary --report "$out/window.json"
python -B -X utf8 $sampling @deps --scenario ALARM --channel --parent-summary --report "$out/alarm.json"
python -B -X utf8 $sampling @deps --scenario METER --channel --parent-summary --report "$out/meter.json"
python -B -X utf8 $sampling @deps --scenario METER --timely-meter --channel --parent-summary --report "$out/meter_timely.json"
python -B -X utf8 build-support/local-integration/window_services.py @deps --report "$out/trial.json"
python -B -X utf8 $sampling @deps --scenario PRESSURE --channel --parent-summary --redis $env:GEWU_TEST_REDIS_SERVER --clickhouse-port $env:RAW_TEST_PORT --report "$out/pressure.json"
python -B -X utf8 docs/managed-services/reconcile_assembly.py
```

最后一条离线命令复算已归档的本轮索引，在原制品目录可追加 `--jars` 验证四份 JAR。沿用 [原核账器](reconcile.py) 复算新增正式运行，沿用 [页面核账器](reconcile_live.py) 复核 compute5。联验覆盖本机有限输入、真实本地组件和隔离授权目标。没有验证外部生产目标、Kafka 作为外发目标、持续调度、掉电恢复或主线回归。
