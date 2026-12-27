# #151 与共享入口、事务日志的同候选回归

2026-12-27 北京时间。在原工作区和本地分支 `m3-c85-target-delivery` 核实干净起点和原上游 `origin/dengmawei/m3-c85-target-delivery` 均为 `3928dff308a8fbf7493b05898cc53a6e6ddee0cc`。核实远端 main 为 `e6b45cb798e964ff460758597b44d1eb481ca64a` 后只在本分支执行 `git merge --no-ff`。合并提交 `4b08b08aef1e83a626d6e2ba5ece4bfe9e0d200b` 的两父依次为上述两版，树 `778102aa0c8520e7c9dbc10e499955cc762180c0` 与指定值和本机 merge-tree 输出完全一致。复测直接在该提交执行，证据另行提交。原交付实现、预算和失败断言未改，原轮次见[首次交付](../README.md)。

## 两处变化和验证方法

- [共享入口 #144](../../shared-ingress/joint-verification.md) 经 `5cfb89c441e9a19828a03d2159e99fea39421ca6` 合入。旧 shared-ingress-v1 仍按原文恢复。带时间分支的 shared-ingress-v2 把首收、接管和控制证据随原始输入或控制步骤提交，重开按订阅版本重建。一个分支已截止时，另一分支按自己的进度判断。核对实际 Kafka 首收、分发、过滤、坏记录、恢复和独立备份组位置。
- [事务日志 #145](../../commit-latency/verification.md) 经 `7b6dc061432ad235b2d6dd41af00d2dd9921a860` 合入。默认 STANDARD。可选 REUSE_CANONICAL 在分区锁外复用不可变原批的规范 JSON，仍完整解码并核对原批与头。分区锁内检查许可、前驱、读权和旧交付容量，事务提交前复核授权，结果未知时封存会话。核对两种写法的已提交摘要、失败批可见性和标准读取器恢复。独立交付日志仍只写本身的进度事件，未切换正式计算或启用双发。

## 同候选观察

[分轮 Maven 摘录](build-summary.txt) 按测试结果行核数，专项核对指定测试类清单。各轮有重叠，不累加。

16:00:01 全量 Maven verify 的 24 个模块均成功。Surefire 和 Failsafe 各模块结果共 1,088 项，失败、错误、跳过均为零。含 Worker 136、Control 188、工作台 177 和 build-verification 58 + 7，其中工程检查 8 项。Worker 可执行 JAR SHA-256 为 `b51126843d74e9c7a229d60fc8976d0e37ac07dac2b48f04d4beb64dc8e138e7`。

| 检查和预期 | 实际结果 |
| --- | --- |
| [入口向量](reference.txt) 和新旧订阅恢复 | Python 双来源各 12 案例、278 行，16 项通过，三组错误样本均被拒绝。15:51:55 入口专项 8 类 28 项通过，失败、错误、跳过均为零 |
| [旧入口](shared-ingress.txt) 同源共享，授权不同则独立读取 | 真实 Kafka 双集群，5 条唯一来源。共享含一次重读共 6 条，另读 5 条，合计形成 15 条逻辑输入。入口丢应答重开查回 COMMITTED。慢目标停在 0 时其他目标已提交 8，原尝试换代确认后从 1 接续，最终 11 个唯一效果 |
| [时间分支](branch-ingress.txt) 按各自截止判断，坏记录不越过 | 位置 0 一次获取供两个运行，首收等于 Kafka 追加时间。及时分支迟到、完整分支接纳。位置 1 被过滤且无分发，2 解析失败。换代恢复 next=2，进度与截止均为 10。备份组独立提交到 3，三份原文摘要与上游逐条一致 |
| [事务和独立交付日志](replay.txt) 重新编码不改变已提交前缀 | 15:53:39 交付专项 16 类 82 项通过，失败、错误、跳过均为零。两种日志除首行随机绑定外逐行相同。进程退出 73 的 halt 批和旧写者 old 批仅未提交读取可见，丢应答的 timeout 批已提交。三笔已提交摘要相同，第 5 代恢复 seq=3、next=24。另一次子进程退出 74，B 确认 offset 14 不可结算，原尝试查证后 offset 18 生效，已提交登记仅两份 |
| [旧 HTTP](legacy-http.txt) 丢应答不盲重发 | 对本轮四份 JSON 运行原核账器，A 四次 PUT 确认四项。B 四次 PUT、四次 GET 确认三项，首笔慢响应后 503 和 404 均未新增尝试。另一笔写前中断，原请求获得排除证明后才按同效果登记新尝试 |
| [分目标窗口](target-window.txt) 和[双 HTTP](target-http.txt) 在途满隔离，持久满暂停 | B 在途 100 时 A 到 120，B 积压 120，停在第 47 批，恢复后各确认 140。真实回环慢 B 阻塞时 A 到 3，第 45 批暂停。204 后换代，先拒错效果再核回原尝试，最终各四次 PUT。另测[部分回执](target-batch.txt)，只查缺项，再放行同键后继。三份样本与首次归档统一 LF 后逐字节相同。原授权、共享条数与字节、撤权后回执、登记丢应答、禁止自动重发及计量告警保留断言均通过 |
| [双 Kafka](target-kafka.txt) 外部写入后本地缺回执 | 两个独立回环集群。故意不提交本地确认，重开按原尝试查到 alarm 分区 1 偏移 0，与初始写入确认、再次换代的持久回执一致。恢复消息偏移 1，独立消费者只见两条。证明到目标写入为止 |

保存本轮交付专项输出并独立运行[核账脚本](../verify_samples.py)，效果、原尝试、偏移和窗口全部匹配。replay.txt 为两类事务和交付日志中与位置、恢复直接相关的行。legacy-http.txt 摘录 peer-A/B 的请求方法、效果、尝试和故障注入。

## 复跑

Windows 11 x64、Temurin 17.0.19、Maven 3.9.10、Python 3.11.9。Worker 与 Control 的 application.properties Git blob 分别为 `9579db6a17f0d2ce7c7b545dd5bfcf534dc39936`、`4480fe4a7659ef51926d6f3b8ae5c4e17ce8dcca`。沿用上游 [broker.xml](../../../build-support/local-integration/broker.xml)，Kafka 4.1.2 与 slf4j-jdk14 1.7.36 JAR SHA-256 分别为 `965af2d9c19be0c169110eb18468a0bee24e24d14071a57c7f8a57bc4d3f990e`、`5bf64690af4e59876b8902bb0db3dd39c686a40abfed97d3837eeeec7a2922ac`。回环随机端口、独立临时卷、单节点单副本。原测试的超时和兼容检查不变。

在仓库根 PowerShell 中串行执行，逐项核对退出码与测试类。本轮工作目录为 `platform/target/joint-4b08b08`，复跑使用新目录。每轮 TEMP、TMP 单独分配。专项的 failIfNoSpecifiedTests 参数用于未包含指定类的上游模块，核对日志时必须确认列出的测试类全部运行。

```powershell
$dir = 'platform/build-support/local-integration/pump-samples/v2'
python -B -X utf8 "$dir/reference.py"
python -B -X utf8 -m unittest discover -s $dir -p test_reference_v2.py

$lab = "$PWD/platform/target/joint-$([guid]::NewGuid().ToString('N'))"
$libs = "$lab/kafka-libs"
New-Item -ItemType Directory -Path $lab
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
function Set-IsolatedTemp([string]$part) {
  $td = New-Item -ItemType Directory -Path "$lab/tmp-$part"
  $env:TEMP = $td.FullName
  $env:TMP = $td.FullName
}
Set-IsolatedTemp 'deps'
$broker = 'platform/build-support/local-integration/broker.xml'
mvn.cmd -o -B -ntp -f $broker org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DoutputDirectory=$libs"
mvn.cmd -o -B -ntp -f $broker org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy '-Dartifact=org.slf4j:slf4j-jdk14:1.7.36' "-DoutputDirectory=$libs"
$env:GEWU_JOURNAL_KAFKA_LIBS = $libs
Set-IsolatedTemp 'ingress'
mvn.cmd -o -B -ntp -f platform/pom.xml -pl worker-service,control-service -am test '-Dtest=BranchTimelineTest,IngressPlannerTest,KafkaRawBackupTest,SharedIngressTest,KafkaIngressTest,RuntimeWindowVectorTest,BranchIngressIT,SharedIngressIT' '-Dsurefire.failIfNoSpecifiedTests=false'
Set-IsolatedTemp 'delivery'
mvn.cmd -o -B -ntp -f platform/pom.xml -pl worker-service -am test '-Dtest=HttpDeliveryTest,DeliveryBlockTest,SamplingCommitTest,PartitionJournalTest,PartitionSchedulerTest,HttpDeliveryIT,KafkaBatchLogIT,RuntimeCommitVectorTest,RuntimeSamplingVectorTest,RuntimeWindowVectorTest,RuntimeWindowTest,DeliveryJournalTest,DeliveryJournalIT,TargetDeliveryTest,TargetHttpTest,TargetKafkaIT' '-Dsurefire.failIfNoSpecifiedTests=false'
Set-IsolatedTemp 'verify'
$env:GEWU_JOURNAL_KAFKA_LIBS = $null
mvn.cmd -o -B -ntp -f platform/pom.xml verify
python -B -X utf8 platform/docs/target-delivery/verify_samples.py platform/worker-service/target
python -B -X utf8 platform/docs/target-delivery/verify_samples.py platform/docs/target-delivery/joint
Copy-Item platform/docs/http-delivery/worker/verify_receipts.py platform/worker-service/target/http-isolation/
python -B -X utf8 platform/worker-service/target/http-isolation/verify_receipts.py
```

## 适用范围

本轮覆盖同一合并提交上的入口、分区事务和分目标交付模块。独立交付仍使用受控 v2 计算帧和宿主授权夹具，备份落点为内存替身。未验证真实控制面撤权、生产共享存储预算与自动调度、ClickHouse 落库、多副本故障、客户目标或正式端到端服务接线。未执行性能计时、浏览器或代理。远端主线合入与合后复测由协调端处理。
