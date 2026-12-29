# 双模式服务预演与入口校准

单图常驻会话的双模式入口、受控拒绝、停稳重开及均温有效期核账见[常驻代理](resident.md)。实机须另行放行。

五图同批原报的独跑、共跑与恢复对账见[两分钟同源核账](same-source.md)。只复算取证材料，旧入口校准没有提供分支实绩。

同一运行的分段接管见[原段查证、独立终局核账与待验项](segments.md)。该入口使用独立报告，保留本页一次性通道及其归档。

接续验证见[代理失败与同运行多批核账](followup.md)。重测 F3 用文中的 `--trace-transfer`，单次写入后只按原号查询，保留旧幂等专项及其历史材料。

从 `platform` 运行。仅使用[本机独占环境](../../../../docs/local-integration/README.md)的工具文件和新卷。环境变量指向本机可执行文件或依赖目录。Nacos 使用[回环代理](../proxy-review/joint.md)并核对只监听 127.0.0.1。Python 3.11 依赖见 `build-support/local-integration/requirements.txt`。运行目录和临时账号每格独立，不能指向在用服务、共享库或客户环境。先准备 Java 17、Maven 缓存、Node 24、Chrome、Playwright 和可用的本地临时目录。

~~~powershell
$env:MAVEN_OPTS='-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
$env:MYSQLD=$mysql
$env:MINIO_EXE=$minio
$env:NACOS_JAR=$nacos
$env:GEWU_JOURNAL_KAFKA_LIBS=$kafka
$env:NGINX=$nginx
$env:LOOPBACK_JAR=$loopback
$env:PYTHON=$py
$env:CATALOG_PEER_PYTHON=$py
$dir='workbench-ui/tests/acceptance/rehearsal'
$out=Join-Path $PWD ('target/rehearsal-'+[guid]::NewGuid())
mvn.cmd -o -B -ntp verify
& $py -B -X utf8 operator-examples/result-output/package-operator.py
Push-Location workbench-ui
npm.cmd ci --no-audit --no-fund
npm.cmd run build
npm.cmd test
npm.cmd run test:browser
node tests/acceptance/proxy-review/handoff.mjs
Pop-Location
& $py -B -X utf8 build-support/local-integration/temperature_comparison.py docs/engine-comparison/samples
& $py -B -X utf8 build-support/local-integration/pump-samples/v2/test_reference_v2.py
& $py -B -X utf8 build-support/local-integration/test_sampling_modes.py
java -cp 'contracts/target/classes;execution-plan/target/classes' "$dir/ChannelAdmission.java"
& $py -B -X utf8 "$dir/source.py" "$out/source"
~~~

各命令逐一检查退出码，任一步失败保留原件，处理后用新目录复跑。`handoff.mjs` 不带参数时只复算旧索引，旧六路径当版实机另按 [joint.md](../proxy-review/joint.md) 逐模式执行四链。C96 复算使用原先的协议、分区与目标。

旧链使用仓库外本轮独占的 `$private`。保留两种模式各自的 batch、transfer、subscriptions、diagnosis 完整目录。失败复测不得在旧目录上覆盖，按 joint.md 选择同一制品下完整成功轮。十格复算后另执行 `& $py -B -X utf8 "$dir/legacy.py" $private $out`。此命令比对原始部署、目录身份、Nginx 状态、原命令及各链关键业务读数，核对与十格相同的四服务和页面入口，在新文件 legacy.json 留摘录和原件摘要。不会自动判定其他专项、录像解码或人工体验通过。

~~~powershell
foreach ($mode in 'local','hybrid') {
  foreach ($scenario in 'PRESSURE','REALTIME','WINDOW','ALARM','METER') {
    $name="$mode-$scenario"
    & $py -B -X utf8 -u "$dir/live.py" $mode $scenario "$out/$name"
    if ($LASTEXITCODE) { throw "保留失败现场 $name" }
    Copy-Item -LiteralPath "$out/$name/service.json" -Destination "$out/$name.json"
  }
}
& $py -B -X utf8 "$dir/check.py" $out "$out/progress.csv"
& $py -B -X utf8 "$dir/test_rehearsal.py" -v
~~~

仅复算已交付样本时，将 `$out` 换成 `workbench-ui/tests/review/rehearsal` 并省略 CSV 路径，或另给全新导出文件。单元测试固定使用仓库样本的内存副本。CSV 按四个有目标的运行保留每次 /progress 读数，relativeMs 以通道 started 为原点，phase 由 started、observed 两端决定，空值保持未知。

- 每格复用 [C103 原探针](../../../../build-support/local-integration/sampling_services.py)。正式身份、图、服务、撤权和逐笔目标核账沿用原断言。目录同一套字段和映射分别由本地 JSONL、受控只读 API 提供，Node 执行工作台生产解析与映射逻辑。外部第二页连续两次 503 必须整批失败，随后从首页重取。新登记经 Nginx 走控制 API。每格的物理来源 ID 必须与阶段原件相符。
- 受控脚本准备资产、包和草稿。预检、保存、拒绝、审批后重读、发布、独立启动、通道签发和撤权使用真实服务。Chrome 经 Nginx 用同轮 reviewer 只读查证原命令和运行，禁止页面写请求、跨源请求和替用其他运行。授权材料只经标准输入传递。浏览器从空白画布完成业务操作、模板换组及人工盲测仍待另验。
- 独立接收端丢首笔回复后只查原意向。压差核对 HTTP、写点与订阅，实时均温核对 HTTP。窗口、告警与计量沿用审计出口。计量使用真实全天班截止，可能需等待约七分钟。四服务日志及临时卷退出时由原环境清理。只保留脱敏结构化报告，不向外发布进程参数、凭据或缓存。
- `check.py` 复算十格，退出 0 只说明各格在声明的终点满足断言。验收还需补齐同源运行、业务目标和完整容量链路。任何阶段未取到的读数保留空白。旧索引、入口校准、正式服务有限原报与满载轮分别报告。
- `source.py` 复用 C72 双来源样本和 C73 负载生成器。2 分钟报文按原顺序加速写入，边界另列。10 秒轴温和 62 秒混合各 4 秒预热，按每 10 ms 一批 50 条供给。只计量测量序号，逐秒按发送返回和生产者回调时间记累计值。停发后从分区起点逐偏移、逐字节复读至 EOF。整分期望在 [60,61) 秒桶，当前曲线不含 Worker、备份及目标实效，禁止将空值按零积压处理。
