# C44、C45、C62 压差联跑记录

2026-12-23 在 `origin/main` 的 `da1e181400fcbde38a43867f8f4430781d85d2db` 上加入[联跑用例](../../../field-calculation/src/test/java/io/gewu/platform/worker/host/JointOutputIT.java)后实测。环境为 Windows 11 x64、Temurin 17.0.19、Maven 3.9.10、Python 3.11.9、Kafka 4.1.2。

## 输入与口径

使用《压差联验样本.json》中的 P101 分支，原样本 SHA-256 为 `883fafaa36b718438e78792b3a5f1fb444f63c150fcfd8b1a87a5b90b8e51153`。测试提供采样输入、授权和资源快照、计划时钟、节点连接及原尝试保管回调。零秒的 0.70 MPa 只预热关联状态。源位置依次为 2、4、5、5、6、7，位置 5 重投由采样规则判重，第 6 秒同值新采样保留，第 8 秒同报两点只算一次。

实际加载 asset-input、same-asset、field-arithmetic、gewu-result-output 四个 ZIP。输入映射、同对象关联和计算后，从 calc.row 取 FLOAT64 字段 dp，单位 MPa。逐次、变化和周期目标分别决策。点更新的 eventTime、resultTime 和 HTTP 正文的 eventTime、fieldTimes.dp 在本样本中均为原结果时间。周期的 plannedAt 单独记录计划毫秒。

## 已提交结果

| (0, 10] 秒内 | 次数 | 压差 MPa | 原时间（秒） |
| --- | ---: | --- | --- |
| 虚拟点更新 | 5 | 0.65、0.80、0.75、0.75、0.85 | 1、3、4、6、8 |
| HTTP 逐次 | 5 | 0.65、0.80、0.75、0.75、0.85 | 1、3、4、6、8 |
| HTTP 变化 | 4 | 0.65、0.80、0.75、0.85 | 1、3、4、8 |
| HTTP 周期（计划 5、10 秒） | 2 | 0.75、0.85 | 4、8 |

首值前定时无输出。第 15 秒默认目标再次发布 0.85，沿用第 8 秒结果 ID 和原时间，效果 ID 独立。关闭重发的对照目标 fresh 在第 5、10 秒和默认周期相同，第 15 秒无新增，单独统计。

- [包摘要和批次记录](joint-evidence.txt)来自单节点 KRaft 回环实例。两轮各用独立随机主题，第 2 代按原引用查得单条 13 批、最多 4 条合批 9 批全部 COMMITTED。两轮均为 6 个阶段输入和 7 个定时动作，回读 13 步逐字节相同，SHA-256 为 `a8e3828dc96d482433f31040964ce4daa360895a81c00323aa4c1e639fe88ba1`。
- [逐笔记录](joint-clock.csv)由[独立脚本](confirm.py)解码 Kafka 回读步骤生成，含 5 次点更新及 14 份 HTTP 责任，包含窗口外和对照目标。offsetOrTimerMillis 为采样源位置或计划毫秒，非周期的 plannedMillis 留空。逐笔核对原结果 ID、字段原时间、正文摘要及设计样本预期。另在内存中分别篡改周期原时间、计划时间、原结果 ID 及正文摘要，脚本均拒绝。
- 专项测试 OutputMappingTest 3、OutputBranchesIT 6、PartitionSchedulerTest 12、FieldPipelineIT 2、JointOutputIT 1，合计 24 项通过。默认 field-calculation 及依赖模块 verify 共 92 项通过。两次统计均无失败、错误或跳过。

本次验证到 Kafka 已提交的分目标责任和点更新为止。后续[HTTP 回执与 Redis 回读](http/README.md)另行记录组件实测和正式接口边界。未验证正式控制面、持久保管回调、生产接管或多节点故障。

## 复跑

先按[调度联验说明](../../../../docs/worker-execution/README.md#复跑)准备 Kafka 4.1.2 运行库并在当前会话设置绝对路径 `GEWU_JOURNAL_KAFKA_LIBS`。专项测试自行分配回环端口、临时数据目录和 `gewu-scheduler-` 随机主题。以下命令从仓库根目录开始，使用已备好依赖的本机 Maven 缓存。专项使用同一反应堆的 test 阶段读取 Worker 测试类。请逐条确认成功后再读取证据。

```powershell
Set-Location platform
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$opts = @('-B','-ntp','-o','-gs','build-support/maven-central.settings.xml','-s','build-support/maven-central.settings.xml')
mvn @opts -pl operator-examples/result-output -am package '-Dtest=OutputMappingTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -X utf8 operator-examples/result-output/package-operator.py
mvn @opts -pl operator-examples/field-calculation -am -Pfield-pipeline test '-Dtest=JointOutputIT,FieldPipelineIT,PartitionSchedulerTest,OutputBranchesIT' '-Dsurefire.failIfNoSpecifiedTests=false'
python -X utf8 operator-examples/result-output/verify/joint/confirm.py
Get-Content operator-examples/field-calculation/target/joint-evidence.txt
mvn @opts -pl operator-examples/field-calculation -am verify
```

本机另用 `-Dmaven.repo.local=D:/repo` 指定缓存。脚本读取 field-calculation/target 下本轮 joint-recovered-1.json 和 joint-recovered-4.json，生成 joint-clock.csv 并与本目录记录比对。持有原始设计样本时，可在脚本命令末尾加 `--sample <压差联验样本.json 路径>` 同时核对外部预期。重跑会改变集群和主题标识。
