# 本机复跑与证据复核

仓库根切到 platform 后执行。使用 JDK 17、Maven 3.9.10、Python 3.11.9 和 psutil 7.2.2。本机已缓存依赖，首次准备见[本机联验说明](../local-integration/README.md)。使用本地回环、临时目录和空闲端口。每一步检查退出码，失败保留本轮目录与日志，换新目录重跑。计时前协调独占，避免其他构建或压测。

~~~powershell
$s = 'build-support/local-integration'
$lab = "$pwd/target"
$libs = "$lab/kafka-libs"
$env:TEMP = (New-Item -ItemType Directory -Force "$lab/tmp").FullName
$env:TMP = $env:TEMP
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
$plugin = 'org.apache.maven.plugins:maven-dependency-plugin:3.8.1'
mvn.cmd -o -B -ntp -f "$s/broker.xml" "${plugin}:copy-dependencies" "-DoutputDirectory=$libs"
mvn.cmd -o -B -ntp -f "$s/broker.xml" "${plugin}:copy" '-Dartifact=org.slf4j:slf4j-jdk14:1.7.36' "-DoutputDirectory=$libs"
mvn.cmd -o -B -ntp -f "$s/broker.xml" "${plugin}:unpack" '-Dartifact=com.github.codemonstur:embedded-redis:1.4.3' '-Dincludes=redis-server-5.0.14.1-windows-amd64.exe' "-DoutputDirectory=$lab/redis"
$env:GEWU_JOURNAL_KAFKA_LIBS = $libs
$env:GEWU_TEST_REDIS_SERVER = "$lab/redis/redis-server-5.0.14.1-windows-amd64.exe"
mvn.cmd -o -B -ntp verify
mvn.cmd -o -B -ntp -pl worker-service -am test '-Dtest=RuntimeRecoveryTest,RuntimeRecoveryIT,TargetDeliveryTest,TargetHttpTest,TargetKafkaIT,HttpDeliveryTest,HttpDeliveryIT,PartitionExecutionTest,PartitionSchedulerTest,StageInboxTest,StageInboxIT,PartitionJournalTest,KafkaBatchLogIT,PointRouterTest,RuntimeCommitVectorTest' '-Dsurefire.failIfNoSpecifiedTests=false'
foreach ($n in 'capacity_baseline','capacity_calibration','temperature_report','temperature_comparison') {
    python -B -X utf8 "$s/test_$n.py" -v
    if ($LASTEXITCODE) { throw $n }
}
python -B -X utf8 "$s/temperature_comparison.py" target/functional --check
~~~

专项检查 [15 类](checks/selected.txt)和跳过数。功能档每端 200 项，不计时签收。若在全量构建生成 HttpDeliveryTest 报告之前编译会因缺少类路径失败。本轮准备时提前编译遇到该错误，待构建生成后重试通过。

~~~powershell
# 仅限已协调的独占时段，原始回执、主机采样和异常日志留在首个目录
python -B -X utf8 "$s/temperature_comparison.py" target/comparison --run $libs
python -B -X utf8 "$s/temperature_comparison.py" target/comparison --archive target/rechecked
python -B -X utf8 "$s/temperature_comparison.py" target/rechecked
# 只读复核随仓库提交的证据仅需 Python 标准库
python -B -X utf8 "$s/temperature_comparison.py" docs/engine-comparison/samples
~~~

归档会逐笔复算。缺行、重号、均温错误、串端、尝试变化、时间倒退或未命中指定故障时失败。校验通过也需查 comparison.json 的 interference、每轮 overlapSamples、未提交与未结。all-builds 使用 C73 的进程筛查规则，不能发现全部后台活动。重叠轮应单列并重测，禁止覆盖失败记录或拼接成小时轮。
