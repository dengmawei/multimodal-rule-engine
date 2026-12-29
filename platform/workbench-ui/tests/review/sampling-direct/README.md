# 计量父运行直接定位验收 · #174

2026-12-29，北京时间。原分支 `dengmawei/m3-fe26-release-transfer` 从已核对干净的 `4327f74eb9b25b55d24e96e16f89372c4b390b2e` 仅快进至固定候选 `6dc515f7a0163679da8509f65e33938793141cd2`，树 `5b0e64a6aa3f372962a1cd5446ace7b1e8b252dd`。本轮只新增本目录的验收材料。证据提交可在 workbench-ui 用 `git log -1 --format=%H -- tests/review/sampling-direct` 回读。

## 构建和拒绝路径

首次打包在机器上的 Orca 退出时中断，日志停于 window.ArchiveTest，没有退出码。控制、Worker 和工作台仍是上一轮制品。恢复时未发现遗留进程。保留 node_modules/fe26-direct-6dc515f7 下的现场，07:57:26 起以 node_modules/fe26-direct-6dc515f7-resume 为独立日志目录从打包开始串行重跑。Git 提示共享 packed-refs.lock 已占用，未处理锁，核实实际头和树。

- [回归摘录](regression.txt)中定向打包共 56 项通过，含控制侧 39 项、算子 17 项。另跑 CounterSourceTest 1 项通过。覆盖 AuditParentObservationTest 的授权失效、跨空间、错版、原会话失效和原修订读取。Vue 类型检查与生产构建通过，Vite 8.3.8 入口 685.63 kB，仍有超过 500 kB 的提示。
- [前端单测](../../unit/sampling-publication.test.mjs)所在全套 366 项通过，无失败或跳过。两份旧原件的运行中摘要缺字段，列表返回不能算直接定位。单测使用同轮已有完整身份的中断摘要核对原图匹配，再只替换同次运行编译指纹，均拒绝定位。旧原件没有被回填。
- [受控 Chrome](../../acceptance/sampling/meter-rejections.mjs)在本机 Vite 下使用固定响应。先显示有效入口，分别撤下一个或两个字段、给出错修订、错指纹、错版本，均隐藏入口，恢复后可见。旧启动请求不定位，异空间同号响应使观测不可用，面板撤下。无业务写请求。该组只验证页面拒绝行为。

## 真实 Nginx 与 Chrome

[隔离入口](../../acceptance/sampling/pressure.py)使用原 sampling_services.exercise 和新建的临时 MySQL、Nacos、MinIO、Kafka、工作台、包、控制和 Worker 服务。每轮使用独立目录、端口和临时身份。四服务、Nginx 和 dist/index.html 的 SHA-256 记录在各轮 services.json 的 gateway，下文两轮逐项相同。配置和端口各自独立。Chrome 同源加载生产 dist，没有响应拦截，业务请求仅 GET。脚本负责审批、命令、通道和撤权，原始增量和定稿值以服务通道为准。

[浏览器验收](../../acceptance/sampling/pressure.mjs)逐次按正式接口读取。两轮保存 R1 草稿 PARTIAL。未获许可时脚本和浏览器均收到 403 METER_PUBLICATION_DENIED。获准后脚本分别发布、启动，按图和请求号查回 publish 为 IDLE、start 为 RUNNING。受管规则 managed-meter-reports-v1 原命令 prepare 返回 START，决定时受管修订 1、V1、四个 p0 继承序号 0，不能代替父控制修订 2。运行中 GET /runs 的空间与当前会话一致，父图修订和指纹直接取自该响应。两字段分别与运行计划、获准修订、原发布及启动回执、point-rules 运行版核对。

页面从 start 查证区点击“查看对应运行”，验证诊断的原运行号和 V1 后返回总览，检查原行焦点和 aria-current。完成后才记录 navigation=direct。没有手选行进入诊断的替代路径。撤权后另开连接并刷新，受管修订 2、MANAGED_INTERRUPTED，父级保留 RUNNING 与 STOP。原 prepare 的决定仍是 START，revoke 的决定为 INTERRUPTED，无可用受管操作，未展示旧曲线。中断依据来自获准的父摘要和受管状态。

### 四阶段与收据分开核对

提交序号按 source、delta、shift、day 的 p0 顺序列出。网页仅显示来源位置、提交头、及时分支状态等获准字段，父实例的 WAITING_INPUT 不反映结算状态，不能由提交头推断未结数。服务核账独立读取两节点的原时、位置、首次接管、截止、封存和报表原件。

| 样本 | 真实网页 | 服务核账 |
| --- | --- | --- |
| [历史三班](history/services.json) · fe82d00d87ef · Nginx 64378 | [页面请求](history/approved.json)与[原号](history/managed.png)一致。[启动入口](history/start.png) → [诊断](history/detail.png) → [返回原行](history/returned.png)。提交 9、9、13、11，D1 下一位置 6。[班次](history/shift.png)和[自然日](history/day.png)均等待定稿 | 五笔增量 80、6、14、100、60 合计 260 kWh，原报首次接管时已超过原截止，两个分支各 10 条未结，均没有定稿 |
| [独立全天班](timely/services.json) · c2251e334e50 · Nginx 50231 | [页面请求](timely/approved.json)与[原号](timely/managed.png)一致。[启动入口](timely/start.png) → [诊断](timely/detail.png) → [返回原行](timely/returned.png)。提交 5、5、7、7，D1 下一位置 4。[班次](timely/shift.png)和[自然日](timely/day.png)均已定稿 | 冻结截止 1798503366251 ms，两个节点均在截止前接管、截止后封存。三笔增量 20、35、55，SHIFT 与 NATURAL_DAY 各一份 periodFinal，覆盖 86400000 ms，已知量和总量各 110 kWh，未结均为 0 |

### 定位身份与撤权

- 历史运行 `run-d0636fc0-4458-4aaa-b8e6-9a7f7c5d0134`，父图指纹前缀 `4a0cf468`，编译指纹前缀 `ce94e20b`。[撤权刷新](history/revoked.json)后进度 404，[诊断显示受管中断](history/revoked-detail.png)。本机目录 `node_modules/sampling-meter-history-2e301fc326`。
- 全天班运行 `run-fc2df1ef-9877-467d-834b-3eebfb74a021`，父图指纹前缀 `30a763eb`，编译指纹前缀 `1e9d045d`。[撤权刷新](timely/revoked.json)后进度 404，[诊断显示受管中断](timely/revoked-detail.png)。本机目录 `node_modules/sampling-meter-timely-eb7b050f4a`。
- 核验均比较完整值。运行计划的 compiledFingerprint 用于受管准备，不能作为父图 planFingerprint。对本轮两份真实运行中原件在内存回放定位函数，正确原图均可匹配，单独换为同轮编译指纹、单独删除修订或指纹均无匹配。未向正式接口提交篡改数据。
- [历史代理](history/proxy.txt)与[全天班代理](timely/proxy.txt)各 52 次业务请求，脚本每轮 5 次 POST 均为 200。浏览器无写入，代理无 502。两轮均为 DISCARD_AUDITED，无外发目标。各 110 kWh 属于同一全天班电量的两种视图，不能相加。未重跑压差、控制重启、完整浏览器套件、全量 Maven verify、压测或主线集成。
- 最后一次服务实测于北京时间 08:16:58 正常退出。08:17:12 核实两轮 18 个隔离服务端口均无监听，未见本工位残余任务。

## 复跑

按[上轮依赖说明](../sampling-meter/README.md#复跑)在本机独立 PowerShell 会话配置 MYSQLD、MINIO_EXE、NACOS_JAR、NGINX、GEWU_JOURNAL_KAFKA_LIBS 和 PYTHONPATH，复用离线 Maven 缓存和已安装的前端依赖。Windows、JDK 17、MySQL 8.0.46、Nginx 1.31.10、Node v24.14.1、Chrome 159.0.8154.113。本次 sampling_services.py Git blob 为 `046ce7fffafe9a8c1e8081250fead6f66736c980`，meter_services.py 为 `baef6e43fae2c23bbbf4982190bd63b9ca349b12`，reconcile.py 为 `6b64d1699d124bdc4de0dba5e563a52d76cf3528`。从 platform 执行，逐项检查退出码。

```powershell
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2'
mvn.cmd -o -B -ntp -pl control-service,worker-service,package-service,workbench-service,operator-examples/field-calculation,operator-examples/result-output,operator-examples/meter-shift -am package '-Dtest=ArchiveTest,ReportArchiveTest,PackageArchivesTest,OutputMappingTest,SamplingAuditSummaryTest,MeterCalendarDispatchTest,MeterDispatchTest,ManagedStartDispatchTest,ManagedSamplingObservationsTest,PointRunObservationsTest,AuditParentObservationTest,SamplingArchiveTest,StageObservationControllerTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -o -B -ntp -pl operator-examples/measurement-change -am test '-Dtest=CounterSourceTest' '-Dsurefire.failIfNoSpecifiedTests=false'
Remove-Item Env:JAVA_TOOL_OPTIONS
Set-Location workbench-ui
npm.cmd run build
node --test --test-concurrency=1 tests/unit/*.test.mjs
node tests/acceptance/sampling/meter-rejections.mjs
python -B -X utf8 tests/acceptance/sampling/pressure.py --meter history
python -B -X utf8 tests/acceptance/sampling/pressure.py --meter timely
```

两次实测分别生成 node_modules 下的新目录，首行输出目录名。已归档原件可在 workbench-ui 离线运行 `python -B -X utf8 tests/review/sampling-direct/check.py`。该检查调用[上轮核验器](../sampling-meter/check.py)对齐所有业务请求、原命令、撤权与服务收据，再检查直达标识、返回截图、制品一致性及[同轮指纹替换](location.mjs)。离线核对不启动服务，不计为新的页面实测。
