# 受控试算代理联验

仅用于本地演练。运行前在当前分支核对 C98 的 [服务契约](../../../../workbench-service/isolated-trials.md) 和 [四个批准包的摘要](../../../../docs/isolated-trials/verification.md)。不连接部署环境。下列步骤在仓库根、Windows PowerShell 中执行，需 Java 17、离线 Maven 依赖、Node 24、Chrome 和本机批准的 Nginx。使用全新私有临时目录，保留运行证据。

~~~powershell
$lab = Join-Path $env:TEMP ('trial-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $lab -ErrorAction Stop
$ui = (Resolve-Path platform/workbench-ui).Path
git archive --format=tar -o "$lab/source.tar" HEAD platform ':!platform/docs' ':!platform/evidence' ':!platform/workbench-ui'
if ($LASTEXITCODE) { throw 'Archive failed' }
Push-Location $lab
tar -xf source.tar
if ($LASTEXITCODE) { throw 'Extract failed' }
Set-Content -Encoding ascii pom.xml '<project><modelVersion>4.0.0</modelVersion><groupId>io.gewu</groupId><artifactId>journal-lab</artifactId><version>1</version><dependencies><dependency><groupId>org.apache.kafka</groupId><artifactId>kafka_2.13</artifactId><version>4.1.2</version></dependency></dependencies></project>'
mvn.cmd -B -ntp -o -f pom.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies '-DoutputDirectory=libs'
if ($LASTEXITCODE) { throw 'Kafka libraries unavailable' }
Set-Location platform -ErrorAction Stop
mvn.cmd -B -ntp -o -am -pl operator-examples/window-aggregation,operator-examples/sustained-alarm,operator-examples/condition-routing test '-Dtest=ArchiveTest,AlarmArchiveTest,WindowTest,AlarmLifecycleTest' '-Dsurefire.failIfNoSpecifiedTests=false'
if ($LASTEXITCODE) { throw 'Operator tests failed' }
$env:GEWU_JOURNAL_KAFKA_LIBS="$lab/libs"
mvn.cmd -B -ntp -o -am -pl workbench-service test '-Dsampling.trial.joint' '-Dtest=TrialReplayIT,TrialJournalIT,IsolatedTrialTest' '-Dsurefire.failIfNoSpecifiedTests=false'
if ($LASTEXITCODE) { throw 'Upstream tests failed' }
Pop-Location
Push-Location $ui
npm.cmd ci --no-audit --no-fund
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- isolated-trial.spec.mjs rule-trial.spec.mjs window-evidence.spec.mjs workspace.spec.mjs
Pop-Location
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$ui/tests/acceptance/isolated-trial/joint.ps1" -Lab $lab -Nginx $env:NGINX_EXE
if ($LASTEXITCODE) { throw 'Proxy checks failed' }
node "$ui/tests/acceptance/isolated-trial/verify.mjs" $lab
~~~

`NGINX_EXE` 指向本机核准的 nginx.exe。脚本使用独立 prefix、日志、临时目录和回环端口，停止本轮实例。Node 使用 Vite 在新 prefix 构建独立 Vue 入口，静态文件和试算 API 经同源代理。令牌每轮生成，经子进程环境传递至内存，不写入投影、URL、脚本或截图。仅由父进程管道切换图头与撤权。

在临时归档中从原 TrialJournalIT 派生 BrowserJournalIT，替换试算触发点，保留原 Kafka 前后断言并保存中间快照。独立目录中的 BrowserTrial 复用 TrialFixture 和 TrialReplayIT，按原样本生成审批投影。每种配置新建独立受控服务及报告库。原始输入、ZIP、材料目录与凭据均不通过 UI 下发，页面只取得本次可见字段和步骤投影。输出在 `$lab` 下，含 timely、strict、alarm 对应的 JSON 与截图，以及 journal.json。只有本轮 Maven、浏览器断言和前后快照全部成功才可采用该轮材料。
