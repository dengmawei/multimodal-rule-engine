# 双模式代理联验复跑

对应 [#123](https://github.com/dengmawei/multimodal-rule-engine/issues/123) 和 [#46 的用例矩阵](README.md)。以同一提交的服务、UI 与输入为一组。每种模式分别在四个全新部署中执行百泵、换版、接管、诊断。各部署独占物理来源、数据库、注册中心、端口和临时账号。同一条链内部按原对象和回执核对，不在链之间拼接命令或推断运行关系。

## 运行准备

按[本机联调说明](../../../../docs/local-integration/README.md)准备受控的 Windows x64 目录、回环限制、Python 3.11 环境、Java 17、Maven、Node 24、Chrome 和 Playwright 的录像编码器。以下从 platform 执行。先定义各工具绝对路径和仅测试人员可读写的新目录 `$out`，真实凭据不得写入仓库。每步检查退出码，离线步骤需要缓存。与组合压测错峰，已运行 MixedCapacity 时停止进入联验。

~~~powershell
$env:MAVEN_OPTS='-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
$env:GEWU_JOURNAL_KAFKA_LIBS=$kafka
$env:PYTHON=$py
$candidate=git rev-parse HEAD
$ui='workbench-ui/tests/acceptance'
$driver="$ui/proxy-review"
$services=@('--mysql',$mysql,'--kafka',$kafka,'--nacos',$nacos,'--minio',$minio,
  '--nginx',$nginx,'--redis',$redis,'--loopback',$loopback)
mvn.cmd -o -B -ntp verify
Push-Location workbench-ui
npm.cmd ci --prefer-offline --no-audit --no-fund
npm.cmd run build
node --test --test-concurrency=2 tests/unit/*.test.mjs
$env:CATALOG_PEER_PYTHON=$py
$env:PUMP_JOURNEY_EVIDENCE="$out/screens"
$env:TRANSFER_ARCHIVE_OUTPUT="$out/browser-archive"
node node_modules/@playwright/test/cli.js test --workers=1 home.spec.mjs run-monitor.spec.mjs transfer-archive.spec.mjs graph-pressure.spec.mjs source-catalog.spec.mjs pump-journey.spec.mjs graph-temperature.spec.mjs --grep '交接|激活权限|归档|百泵|压差独立时序|压差发布|随发布建点|限时|切换空间|空间切换|只报未知|断流|返回|迟到|只读|中断|过期|断页|撤权'
Pop-Location
& $py -B -X utf8 build-support/local-integration/pump_reference.py
& $py -B -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -o -B -ntp '-Pfield-pipeline,member-pipeline' -pl operator-examples/field-calculation,operator-examples/member-aggregation,control-service,workbench-service -am test '-Dtest=FieldPipelineIT,JointOutputIT,MemberPipelineIT,PointExecutionOwnerTest,PointActivityTest,HttpDeliveryTest,PartitionCoordinatorTest,SamplingTrialsTest,SamplingCompilationTest' '-Dsurefire.failIfNoSpecifiedTests=false'
& $py -B -X utf8 "$ui/pump-journey/compile.py"
& $py -B -X utf8 operator-examples/result-output/verify/joint/confirm.py
java '@target/journey-classes/classpath.args' io.gewu.platform.asset.PressureSubscriptions operator-examples/field-calculation/target/joint-clock.csv "$out/windows.json"
& $py -B -X utf8 build-support/local-integration/pressure_release.py --transfer --mysql $mysql --kafka $kafka --output "$out/dual"
& $py -B -X utf8 docs/sampling/transfer/check.py "$out/dual"
Remove-Item Env:JAVA_TOOL_OPTIONS
~~~

专项测试中仅依赖模块允许没有同名测试，核对上述九个测试类的实际执行结果。用 [ClickHouse 原始备份脚本](../../../../docs/raw-backup/verification.md)另验读回、故障和恢复。只使用本轮授权的临时回环实例。不要复用线上库或把带凭据的临时卷作为归档。

## 采集和复核

~~~powershell
foreach ($mode in 'local','hybrid') {
  foreach ($chain in 'batch','transfer','subscriptions','diagnosis') {
    $dest="$out/$mode/$chain"
    & $py -B -X utf8 -u "$driver/joint.py" @services --mode $mode --chain $chain --output $dest
    if ($LASTEXITCODE) { throw "未完成 $mode/$chain" }
    if ($chain -eq 'batch') {
      node "$driver/replay-operators.mjs" $dest
      if ($LASTEXITCODE) { throw "未完成 $mode 的受控算子复核" }
    }
  }
}
# 固定响应的页面另录，在两条线使用相同的草稿范围。
$env:PUMP_BATCH_SCOPE="$out/local/batch/scope.json"
$env:PUMP_JOURNEY_EVIDENCE="$out/linked"
$env:PUMP_JOURNEY_LINKED='1'
Push-Location workbench-ui
node node_modules/@playwright/test/cli.js test --workers=1 pump-journey.spec.mjs
Pop-Location
Remove-Item Env:PUMP_BATCH_SCOPE,Env:PUMP_JOURNEY_EVIDENCE,Env:PUMP_JOURNEY_LINKED

node "$driver/bundle.mjs" $out "$out/archive" $candidate
node "$driver/verify-video.mjs" "$out/archive"
$index=Get-Content "$out/archive/index.json" -Encoding UTF8 -Raw | ConvertFrom-Json
node "$driver/matrix.mjs" "$out/archive" $candidate $index.manifest
~~~

- 本轮脱敏原件和离线复核见[双模式实机记录](../../../../docs/joint-review/README.md)。归档中的时间为 UTC。若采用多轮目录，按成功轮的整个目录复制至新目录的对应位置，另复制同候选的 dual、windows.json，再将新目录传给打包程序。保留失败轮和关联表。
- 先核对候选及构建来源。打包还会对照工作区的四个 JAR 和 dist 摘要。每链保存 `round.json` 前须关闭本轮子进程、核对代理状态和制品不变。缺原件不得补造。失败轮次保留在独立目录，修复后整链另起空目录。按模式和链选取完整成功轮次，保留原始目录和关联表。
- `catalog.jsonl` 保存本轮生成的输入。独立线经浏览器导入，混合线由回环只读 HTTP 对端逐页返回。混合模式的两次 503 仅在受控对端注入，独立模式使用断页文件。控制、包服务、工作台、Nacos、MySQL、Kafka、Nginx 均为本轮进程。浏览器只录业务操作，代理日志只含时间、方法、路径和上下游状态。目录单独保留读写身份、请求顺序和拒绝后的独立回读。
- F1、F2 的批量操作和 F3 单机交接走正式接口。F4 由测试宿主把双 Worker 提交的两笔压差投影给本轮绑定，游标边界受控。F5、F6 共享一个连续录到原事件、返回和故障恢复的浏览器会话，控制进程嵌入既有诊断探针。测试只在 F3 代理转发真实命令后丢弃指定的激活响应，随后查询原请求，并显式重放同一意图。
- [FE14 双分区](../../../../docs/sampling/transfer/README.md)采用独立的控制器桥和双分区日志。[FE15](../../../../docs/pump-journey/linked/README.md)复用百泵代理回读的范围和流，受控生成报文、订阅和时钟，执行实际算子、Kafka 及 HTTP。功率用独立的冻结三泵输入。五笔压差的 5/1/5 和补 3 另取自调度回读。不得把它们记为两笔接管、生产自动订阅或三条规则正式发布。
- `record.json` 和 `index.json` 保留对象与时间。F1 按逐点身份比较，F2 核对分母、绑定和直报，F3 对照浏览器及控制决定、代次、原尝试与接收端，F4 对照事件、时间和恢复位置，F5、F6 按原帧、目标及运行事件核对。矩阵只验证这些操作的材料，逐项限制仍须交接。录像验证在本地 Chrome 解码并定位到 25% 和 80%，不替代业务断言。
