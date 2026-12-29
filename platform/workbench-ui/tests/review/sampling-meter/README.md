# 四阶段计量与五阶段压差的同候选回归 · #174

2026-12-28，北京时间。分支 `dengmawei/m3-fe26-release-transfer`。上次交付 `256058135e9a310ca0451043ecdb71cb2e4546a1`，本轮从已核实干净的 `6b093d63c92e3c35dfe74c1a7ae79778196d0a4e` 只快进到 `origin/dengmawei/m3-c103-service-smoke` 固定提交 `fa301e227a87f5f761f1d075f074bac9637e9840`，树 `12e6ff4e4a4dd7456384238890564fed918da24d`。该步只更新核账与证据。工作台和联验入口提交 `32d2adcfefa4a70921c0bb4080d556244a8cdde7`。证据提交可从 workbench-ui 执行 `git log -1 --format=%H -- tests/review/sampling-meter` 读取。

## 本轮修复和限制

- 单测先复现只读查证遇到 `targets: []` 报 RESPONSE_INVALID，6 项中 1 项失败。[修复](../../../src/api/graph-api.js)只允许采样查证读取无外发目标的审计版。缺失、非数组和非法元素仍拒绝，正式点规则仍要求非空。计量缺许可时显示专用拒绝原因。未增加命令入口，未更改控制服务、授权、超时、采样原时或共享联验脚本。
- [分段查询](../../../src/run/StageExplorer.vue)按当前节点与分区展示及时分支的实际状态。提交头不能证明结算，也不能把缺失的队列、备份、耗时、交付推成零。网页没有投影未结条数、定稿电量或日历全文。下表数值取自同轮服务收据，由[原核账器](../../../../docs/managed-services/reconcile.py)独立核对。
- 运行中计量走 SamplingLifecycle.observations 的审计分支，父摘要未返回 graphRevision、planFingerprint。页面从 point-rules 实查原修订及指纹，但不会把这些值补到摘要上。因缺少交叉核验字段，计量的“查看对应运行”保持隐藏。浏览器按原运行号选中列表行，核对诊断和返回焦点。若要支持直接定位，控制侧需在审计分支同时提供冻结图修订和指纹，再复测错版、跨空间、同号往返。压差仍要求两个字段并直接定位。

## 分轮原件

[入口](../../acceptance/sampling/pressure.py)复用 sampling_services.exercise。每轮在独立临时目录使用 MySQL、Kafka、Nacos、MinIO、包、工作台、控制、Worker 和 Nginx。上游脚本负责建模、授权、发布、启动、签发、通道和撤权。脚本的修订许可、point-rules、受管命令和原尝试请求经 Nginx，后台装配与内部核账仍由上游入口直连。Chrome 加载同源生产 dist，无响应拦截，业务请求全为 GET。代理记录只保留方法、路径和状态，静态 favicon 的 404 不属于业务请求。

各轮 services.json 的 gateway 记录随机端口、配置和四服务制品散列。Nginx、服务制品与页面入口散列跨轮相同。不同轮次的图、请求上下文、运行、临时身份和授权相互独立。下表各轮均保存 R1 草稿 PARTIAL，未获准时脚本与页面均为 403。批准原修订后脚本分别发布到 IDLE、启动到 RUNNING，再以原号 prepare 签发 START。页面查证 publish、start、prepare 和 V1。签发当时受管修订 1，父控制修订 2。每阶段 p0 继承提交序号 0，阶段代次与原点相符。

### 计量核账

两次使用 `managed-meter-reports-v1`，规则节点分别为 shift 和 day。隔离的两轮均为 DISCARD_AUDITED，无外发目标。通道的 entries 是未结记录数，和分区提交序号、定时器的到期动作数是三种口径。

| 场景与收据 | 网页运行中观测 | 原报与结算核账 | 撤权后新连接 |
| --- | --- | --- | --- |
| [历史三班](history/services.json) · 45db6c399308 · Nginx 57283 | [原号](history/managed.png)，[四个 p0](history/approved.json) 按 source、delta、shift、day 提交 9、9、13、11，D1 下一位置 6。[班次](history/shift.png)和[自然日](history/day.png)均等待定稿 | 原时不变，三班和自然日截止均早于首次接管。五笔增量 80、6、14、100、60 共 260 kWh。两分支各 10 条未结，均无定稿 | [刷新](history/revoked.json)后进度 200，与原快照相同，[页面撤下](history/revoked-progress.png)。[代理](history/proxy.txt)共 54 次业务请求 |
| [独立全天班](timely/services.json) · 170260c76c76 · Nginx 57397 | [原号](timely/managed.png)，[四个 p0](timely/approved.json) 提交 5、5、7、7，D1 下一位置 4。[班次](timely/shift.png)和[自然日](timely/day.png)均已定稿 | 保存前冻结截止 1798471684274 ms，两个节点均在截止前接管，截止后封存。三笔增量 20、35、55。SHIFT 与 NATURAL_DAY 各一份 periodFinal，各覆盖 86400000 ms、已知量和总量均为 110 kWh，未结均为 0 | [刷新](timely/revoked.json)后进度 404 POINT_OBSERVATION_NOT_FOUND，[页面无旧曲线](timely/revoked-progress.png)。[代理](timely/proxy.txt)共 51 次业务请求 |

两轮运行号分别为 `run-86ba660b-9025-4d3d-afdb-1bd6cb48aecc` 和 `run-34cbb72c-375d-4cd4-839a-267c521c9dde`。每轮仅脚本五次 POST，均 200。运行中父摘要 WAITING_INPUT 仅反映父实例，独立分段按实际窗口状态展示。撤权后依据受管决定和授权父摘要识别中断，不能从进度 404 或留存快照判断。[历史诊断](history/revoked-detail.png)与[全天班摘要](timely/revoked-summary.png)均显示中断，保留父实例 RUNNING 和唯一 STOP。撤权后原 prepare 仍为 START，revoke 为 INTERRUPTED，当前受管修订 2、无可用受管操作，返回原行焦点恢复。

首次全天班在本机更新时中断，只留下[拒权阶段](interrupted-denied.json)和本机截图，未取得运行中、撤权、代理和退出凭据，不计成功。保留原目录 `sampling-meter-timely-f582e31178`，重启后未发现该轮残余进程。历史和独立复跑原件分别为本工位 node_modules 下的 `sampling-meter-history-665a13c139` 和 `sampling-meter-timely-cb9f6cd8d2`。

### 压差撤权与控制重启

[四服务收据](pressure/services.json)轮次 a742878c4393，运行 `run-5cdbe409-0b44-4475-9de4-ac555bf670c6`，Nginx 62432，控制 55508，原件目录 `sampling-parent-42bd0670d1`。仍按 stage-planner-v1 验证五阶段。

| 检查 | 结果 |
| --- | --- |
| 运行中 | [浏览器](pressure/approved.json)查回原命令和五个原点，经已核对的原运行进入诊断并恢复返回焦点。source、join、calc、out0、out1 各 p0 提交 2，D101 下一位置 2。[A](pressure/out0.png) 与 [dp](pressure/out1.png) 各确认 2，无在途、未知或积压。没有备份和分段耗时投影 |
| 目标和订阅 | 脚本核对 A 首笔丢回执，只按原效果和原尝试 GET 一次，共两笔 PUT。订阅 0.7、0.8。另有两个末帧原尝试由脚本向控制服务查证，页面没有发起查证或写入 |
| 撤权 | [代理](pressure/proxy.txt)共 65 次业务请求。脚本五次 POST 200 后，原通道再写被拒，409 RUN_PREPARATION_REQUIRED。[新连接与刷新](pressure/revoked.json)的父运行保持 RUNNING，仅保留 STOP，受管计算中断。进度 404，无旧曲线 |
| 控制重启 | 原库原端口重启后，[新会话](pressure/restarted.json)及刷新保持中断，[原 START](pressure/restarted-prepare.png)和[撤权决定](pressure/restarted-revoke.png)分别可查。进度仍为 404，[诊断](pressure/restarted-detail.png)不再显示等待输入。[PUT 日志](pressure/stopped.json)逐字节未变，仍为两笔 |

## 回归和边界

[日志摘录](regression.txt)保留修复前失败，以及修复后定向打包 89 项（控制 49、工作台服务 23、算子 17），另跑 CounterSourceTest 1 项，原调用模式 4 项。Vue 类型检查与生产构建通过，Vite 8.3.8 入口 685.63 kB，仍提示超过 500 kB。前端单测 363 项通过。完整 Chrome 单进程、零重试 252 项通过，耗时 9.1 分钟，含计量原有 9 项、[计量双分支回放](../../browser/meter-stages.spec.mjs) 2 项、运行监控 36 项、版本归档 4 项和隔离试算 9 项。两项定向回放也单独跑过，不重复计数。回放使用 joint 样本，旧版定位、失权和跨空间等受控用例不计为线上实测。

三轮真实代理合计 170 个业务请求，方法、路径、HTTP 返回、上游状态和请求次数逐项相符，无 502、无浏览器写请求。独立对核验器做内存反例，页面写请求、全天班虚构未结、历史错报定稿、历史漏记未结、重启后父摘要回退到等待、PUT 增加和漏记页面请求均被拒绝。未改原件。北京时间 23:47:13 检查三轮及中断目录记录的 37 个服务端口均无监听，未见本工位残留进程。提交提示已有 packed-refs.lock，未操作共享锁，另核对实际父提交和树。

本轮未跑全量 Maven verify、普通及仅签发模式实连、Redis 备份、ClickHouse、吞吐和主线集成。实体目标回执、撤权后拒写及控制重启限定压差。计量没有外发交付或撤权后再次写通道的证据，不以独立全天班消除历史未结。未修改共享签发路径，未签收关单。

## 复跑

按[依赖说明](../sampling-pressure/README.md#复跑)设置 MYSQLD、MINIO_EXE、NACOS_JAR、NGINX、GEWU_JOURNAL_KAFKA_LIBS 和 Python 依赖目录 PYTHONPATH，使用已安装的工作台依赖及离线 Maven 缓存。Windows，JDK 17、MySQL 8.0.46、Nginx 1.31.10、Node v24.14.1、Chrome 159.0.8154.113。脚本按 Git blob 核对，sampling_services.py 为 `ede58d13fd109a834b1403c899d9356283342a79`，meter_services.py 为 `baef6e43fae2c23bbbf4982190bd63b9ca349b12`，reconcile.py 为 `6b64d1699d124bdc4de0dba5e563a52d76cf3528`，package-lock.json 为 `a5da520d00e3ee8d5e021271904f5ea4c9d24ed8`。

从 platform 的独立 PowerShell 会话串行执行。每步检查退出码。计量同时需要报表和表底源算子归档与摘要。

```powershell
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2'
mvn.cmd -o -B -ntp -pl control-service,worker-service,package-service,workbench-service,operator-examples/field-calculation,operator-examples/result-output,operator-examples/meter-shift -am package '-Dtest=ArchiveTest,ReportArchiveTest,PackageArchivesTest,OutputMappingTest,SamplingAuditSummaryTest,MeterCalendarDispatchTest,MeterDispatchTest,IsolatedTrialTest,SamplingTrialsTest,PointTrialsTest,EventDispatchTest,AlarmDispatchTest,ManagedStartDispatchTest,ManagedSamplingObservationsTest,PointRunObservationsTest,ManagedRunLifecycleTest,SamplingCompilationTest,SamplingPublicationTest,SamplingGateTest,SamplingObservationTest,StageObservationControllerTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -o -B -ntp -pl operator-examples/measurement-change -am test '-Dtest=CounterSourceTest' '-Dsurefire.failIfNoSpecifiedTests=false'
Remove-Item Env:JAVA_TOOL_OPTIONS
Set-Location workbench-ui
python -B -X utf8 ../build-support/local-integration/test_sampling_modes.py
npm.cmd run build
node --test --test-concurrency=1 tests/unit/*.test.mjs
python -B -X utf8 tests/acceptance/sampling/pressure.py --meter history
python -B -X utf8 tests/acceptance/sampling/pressure.py --meter timely
python -B -X utf8 tests/acceptance/sampling/pressure.py --channel
npm.cmd run test:browser -- --workers=1
```

每次服务实测在 node_modules 下新建独立目录，首行打印目录名。退出成功后检查 services.json、分阶段页面 JSON 和 proxy.txt，压差还需 stopped.json 及 restarted.json。仅检查本次已提交原件时，从 workbench-ui 执行 `python -B -X utf8 tests/review/sampling-meter/check.py`。此检查调用原核账器，将压差的运行中和重启后记录按顺序拼接核对，逐轮匹配脚本与页面全部 API 请求及代理计数，检查父摘要、阶段、原命令、制品与运行身份，不启动服务。
