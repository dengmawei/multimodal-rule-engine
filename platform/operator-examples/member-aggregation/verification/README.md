# 压差、实时均温与热点增量验证 · [#159](https://github.com/dengmawei/multimodal-rule-engine/issues/159)

2026-12-27 北京时间，Windows 11 amd64，Temurin 17.0.19、Maven 3.9.10、Python 3.11.9。仓库 dengmawei/multimodal-rule-engine，工作区 m3-c90-pump-aggregation，分支 `dengmawei/m3-c90-pump-aggregation`。启动时工作区干净、无同名远端分支，HEAD 和远端 main 均为 `13ab954433bf46e39108482af34e28ecc2b0dfc1`。代码及测试 `5df6ed2044233fda8a50126479b529ecb8db5e82`，证据独立提交。复测期间 main 前进至 `04a4e20`，两责任目录无差异，未合并。集成提交、同候选复测和主线结论待协调端记录。

## 直接前置

四项议题已关闭，各实现及证据提交均在启动基线内。[本轮测试摘要](test-results.txt)保留不同命令的独立计数，重叠项不相加。

| 前置 | 实现、证据、合入点 | 本次使用 |
| --- | --- | --- |
| [#134](../../../docs/pump-samples/v2/verification.md) | 21902e8、72953a4、84d4a2b | v2 双入口各 12 例 278 行，独立复算及 16 个正反例通过。Java 用 local 的泵映射、原时间与值，压差另用其原位置。均温夹具为每次更新生成独立位置 |
| [#149](../../../docs/worker-time/verification.md) | c37148d、a89bb31、0483a42 | BranchTimelineTest 8、ManagedTimeHostTest 13。采样回调以原事件毫秒判定有效期，不借用系统时间 |
| [#152](../../../docs/worker-execution/partition-verification/README.md) | 69a1f3b、a3e64f7、47cc186 | PartitionExecutionTest 1、PartitionSchedulerTest 14。压差另经调度器与真实回环 Kafka 提交和回读 |
| [#153](../../../package-service/src/test/scenarios/plan-admission/Verification.md) | f9291b1、6f41ac9、f59b15d、13ab954 | OperatorPlanAdmissionTest 10、AdmissionServiceTest 10、SamplingPackageTest 4。精确包经入口验证、子进程规划、解析结果往返和 Worker 采样检查 |

## 逐笔核对

| 路径和独立预期 | 本轮实得 |
| --- | --- |
| [压差](../../../docs/pump-samples/v2/pressure.csv) P101 和 P102 交错，先等配对，同报只发一笔 | [FieldPipelineIT](../../field-calculation/src/test/java/io/gewu/platform/worker/host/FieldPipelineIT.java) 原 ZIP 运行。s1、s2 等待，s3 得 0.70，s4 得 0.88 MPa，s5 得 0.70，同位置 s5 被采样规则拦截，s6 同值新报再得 0.70。两分钟 [0,120) 两泵各 24 笔，48 个不同采样身份全为 0.70 |
| 原压差逐次、变化、周期、虚拟点应为 5/4/2/5 | [JointOutputIT 回读](pressure.txt) 在 (0,10] 一致。批量 1、4 分别 13、9 帧，换代恢复后 13 步摘要相同。第 15 秒允许重复为 1，仅新结果为 0。已去除临时 Kafka 标识 |
| [双泵 0/5/9 秒](../../../docs/pump-samples/v2/unit-temperature-on-time.csv) | [逐笔结果](unit-temperature-on-time.tsv) 首报等 1/2，齐员 25，替换后 30、35 ℃。两套 ZIP 真实回调与隔离对照均一致。[两分钟](two-minutes.tsv) 第 75 秒两次替换保留 84.5、79 ℃ |
| [40 人压差行](forty-members.tsv) 以原时间到期 | 第 14999 毫秒 40/40、0.7975，15000 和 15001 均 39/40 等待，16000 恢复 0.79。空值撤销后仍 39/40，较旧字段 LATE_MEMBER、倒退整组 LATE_GROUP，恢复 0.79 |
| 覆盖、精度、移除 | 2/3 在 67% 下等待。MIN_COUNT=1 时 15 秒只剩 30 ℃，仍报 1/2。正负 1e100 夹 2 得 2/3，替换后回到 2。同刻同值新位置仍输出。已失效字段保留原时间。更换成员快照拒绝旧绑定 |
| [隔离回调](../src/test/java/io/gewu/examples/members/IncrementalEquivalenceTest.java) | 固定种子 159，ALL、66.66% 和最少两人各 1200 次，完整输出信封和诊断逐笔相等。拒绝缺 MAP 能力、重复成员、错人数、重放变化、混接版本及 MIN/MAX/SUM。原版三种单位、可加求和及极值保留 |
| [真实 Worker 回调](../src/test/java/io/gewu/platform/worker/host/MemberPipelineIT.java) | 40 人单键按两套精确包逐次对照。39/40 无行仍推进，恢复后 29.5 ℃。重开包从同一已提交快照重复构造候选，输出和状态相等。旧包快照 SAMPLING_SNAPSHOT_MISMATCH，单边恢复 CHANGES_DISCONTINUITY。无候选、非核准摘要或另有明细边保留全量，预算 100 字节拒绝 |

## 精确版本和成本

保留 [2.0.0 原包](../verification.md) 的 SHA-256。压差三个原包及结果包摘要见 [pressure.txt](pressure.txt)。本次展开 SDK 摘要 `b446c94ecb6f3308b2ae4ce3226832ec864300812c0e9da6024d4bd0dec373ee`。两套使用相同 [配置](../package/examples.json)，relation-group 有效期 15000 毫秒，mean-count 同时输出均值和计数，配置指纹分别为 `cca8f00eac6a15b60b8eec3de3a71599057cff6a2ea0367f697ec98e42f5a4fe` 和 `93689fd5362fb7461bbec995a38329cc496b0e9e346f22ee713897c7023ce4bf`。

| 包 | SHA-256 |
| --- | --- |
| relation-group 2.0.0 | c624956941ff33e3e75ccea1af0ab8a925acad10da9f75c094c967c232811764 |
| set-statistics 2.0.0 | 2ad6a16954d77e1fd264ea1cd642dbe596714830c29d1752caf54374be04e91b |
| relation-group 3.0.0 | 932b04852965a4f808c567fec7ad53e8d79c12b6d927bca97617f28422a16b44 |
| set-statistics 3.0.0 | a748cb268ad291d136647d89c1befc7960726954a69362d0465d1db129934dd2 |

单键 40 人，预热 128 次，再交替顺序测量 512 对齐员替换。每笔比较组级全部结果。线程 CPU 为 512 次总量，P50/P99 为单笔两节点墙钟耗时，字节为末轮全部状态值的 UTF-8 合计。包括真实 Worker 采样回调、校验与状态编解码，排除样本生成、比对、提交与外发。

| 轮次 | 路径 | CPU 秒 | P50 毫秒 | P99 毫秒 | 字节 |
| --- | --- | ---: | ---: | ---: | ---: |
| 首测默认 JVM | 全量 | 1.859 | 3.753 | 10.704 | 3201 |
| 首测默认 JVM | 增量 | 1.000 | 2.226 | 8.632 | 2331 |
| 专项限制 JVM | 全量 | 2.109 | 3.955 | 7.559 | 3201 |
| 专项限制 JVM | 增量 | 1.156 | 2.094 | 4.193 | 2331 |

本机有并发构建，计时仅作路径观察。缺员或到界仍需遍历成员，宿主 MAP 读写仍编解码整份状态。未推断生产吞吐或分区收益。

## 复跑

从 platform 执行，使用本机已缓存依赖。先前置专项，再准备回环环境和结果包。专项在 test 阶段取服务原始类。首次热键单测在设置 JAVA_TOOL_OPTIONS 前执行。压差专项 10 项、成员专项 20 项通过。后增异常交接反例和 TSV 导出，最终六模块 verify 共 152 项，含字段 7、成员 17，失败、错误、跳过均为 0。非整仓 verify。

```powershell
$env:MAVEN_OPTS='-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$fixture='build-support/local-integration/pump-samples/v2'
python -B -X utf8 "$fixture/reference.py"
python -B -X utf8 -m unittest discover -s $fixture -p test_reference_v2.py
$common=@('-o','-B','-ntp','-pl','operator-examples/member-aggregation','-am')
$it=@('-Pfield-pipeline,member-pipeline','test','-Dsurefire.failIfNoSpecifiedTests=false')
mvn.cmd @common @it '-Dtest=ArchiveTest,BranchTimelineTest,ManagedTimeHostTest,PartitionExecutionTest,PartitionSchedulerTest,OperatorPlanAdmissionTest,AdmissionServiceTest,SamplingPackageTest'
mvn.cmd @common @it '-Dtest=MemberPipelineIT#exactPairRecoveryAndHotKey'
$libs=Join-Path $PWD 'target/pump/kafka-libs'
mvn.cmd -o -B -ntp -f build-support/local-integration/broker.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DoutputDirectory=$libs"
mvn.cmd -o -B -ntp -f build-support/local-integration/broker.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy '-Dartifact=org.slf4j:slf4j-jdk14:1.7.36' "-DoutputDirectory=$libs"
$env:GEWU_JOURNAL_KAFKA_LIBS=$libs
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
$tmp=New-Item -ItemType Directory -Path (Join-Path "$PWD/worker-service/target" ("pump-"+[guid]::NewGuid().ToString("N")))
$env:TEMP=$tmp.FullName
$env:TMP=$tmp.FullName
mvn.cmd -o -B -ntp -pl operator-examples/result-output -am package
python -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -o -B -ntp -pl operator-examples/field-calculation -am -Pfield-pipeline test '-Dtest=FieldPipelineIT,JointOutputIT,FieldSemanticsTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd @common @it '-Dtest=IncrementalEquivalenceTest,MemberSemanticsTest,MemberPipelineIT'
mvn.cmd @common verify
Get-FileHash operator-examples/member-aggregation/target/packages/*.zip
```

本轮失败记录保留如下。压差专项初次编译缺 RecordPosition 的嵌套类型导入，补齐后通过。首次打包结果包缺 Maven 产物，先执行 package 再生成 ZIP 后通过。直接 INPUT 传空被 WireException 拒绝，保留拒绝断言，另以可空 ROW 验证撤销。GitHub 连接器要求重新认证，改由 gh 核对。#153 查询一度 TLS 超时，REST 回读 closed。代码提交时共享 packed-refs.lock 报占用，未动锁，已核对分支 HEAD、父提交和工作树。

## 交接

只改字段模块测试和成员模块。对照 TSV 为隔离回调摘要，完整信封和诊断由测试断言。真实成员宿主使用本机受信 ZIP、受控规划子进程和 SamplingGroupRunner，由测试交接候选快照。Kafka 仅覆盖原压差专题。没有在正式服务自动启用 3.0.0。

后续 C97、C99、C101 在同一候选上以 [选择函数](../README.md) 对接授权包目录与编译，核对原图全部出边和预算，冻结两节点及中间边。按同组单写顺序将两份状态与输入位置一起提交，复放双来源、缺测、重投、换版、故障接管和跨规则订阅，再对照目标确认。成员链真实持久化恢复、静默到期主动触发、浏览器代理、外部效果与长时容量均未验证。保留议题和工作区待联合签收。
