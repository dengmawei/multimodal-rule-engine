# 调度短测复核与复跑

[结论](README.md) · [C35 采样方法](../staircase/replay.md) · [独占单机环境](../../local-integration/README.md)

## 复跑阻塞和换代样例

在完整 Git 检出中，使用 JDK 17、Maven、Python 3.11。仓库根目录执行以下命令。Maven 运行 [控制服务测试](../../../control-service/src/test/java/io/gewu/platform/control/application/)，包括换代、队列满载、查证和拒绝路径。第二条命令只用 Python 标准库，读取前一步的测试类路径，从 Git 提取旧调度器，仅重命名类以便在同一 JVM 中比较。

~~~powershell
mvn.cmd -B -ntp -f platform/pom.xml verify
python -B -X utf8 platform/build-support/local-integration/point_scheduling_probe.py
~~~

[探针](../../../build-support/local-integration/PointSchedulingProbe.java)为每轮绑定两个独立的 IPv4 回环临时端口。输出按调度时刻、目标、方法、效果 ID、尝试请求头排列。GET 按效果地址查证，请求头一列为短横线。放开 A 前读取 B 的已确认数。任一连接失败、先后顺序不符、查证改变原效果、提前查询、重复 PUT、日志不一致或仍有积压，退出非零。首次编写探针时从已结清状态读取开放尝试触发 DELIVERY_NO_OPEN_ATTEMPT，改为从冻结输出独立推导尝试并与原始日志核对后重跑。

## 复核已有记录

在仓库根目录使用 Python 3.11 和 [联验依赖](../../../build-support/local-integration/requirements.txt)。无需启动服务。

~~~powershell
$it = 'platform/build-support/local-integration'
$data = 'platform/docs/point-load/scheduling'
$old = 'c212a9482c0f002c477b5296e0e5bbd645b948e6'
$new = '274f69fd7311201f4845d3b759cbc5ed24427427'
python -B -X utf8 "$it/point_staircase_report.py" "$data/before" --short-commit $old
python -B -X utf8 "$it/point_staircase_report.py" "$data/after" --short-commit $new
python -B -X utf8 "$it/test_point_staircase.py" -v
~~~

各命令须退出 0。两份 run.json.gz 按偏移保留 Kafka 原文、取数批次、采样、分区日志、目标请求与效果。样本列依次是相对微秒、broker 确认、取回、提交、预留、确认的累计量。receiver 逐笔保存目标收到的效果、尝试和实际生效内容。fault 的 lookups、denied 分别来自 GET 日志和 503 日志。GET 使用原效果地址，尝试身份由控制日志的预留和确认核对。时间为采样时刻，不能由两个采样差值推算 HTTP 净耗时。

独立预期来自固定 D1、D2 交替序列和 G1 双泵快照。按偏移重建两泵最新值，首帧缺员，之后每帧一笔均温。逐笔重算效果、载荷、尝试、回执，检查前驱、目标顺序和全部采样前缀。第 552 笔对应偏移 552，目标已落盘，控制库仅确认 551 笔。必须在查询仍被阻塞时完成第 600 帧，之后只能以原效果查证，最终总计 599 次 PUT、599 笔生效和 599 次确认。跨键、换代和退避边界由 Java 测试核对。

## 重建两轮

在获授权的隔离 Windows 主机按 C35 说明准备工具和私有目录。下例沿用该文的 `$lab`、`$py`、`$tools`，从仓库根目录执行。先运行上文变量定义。每步须成功后再继续。

~~~powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
foreach ($sha in @($old, $new)) {
  $src = Join-Path $lab ('src-' + [guid]::NewGuid().ToString('N'))
  $out = Join-Path $lab ('out-' + [guid]::NewGuid().ToString('N'))
  git worktree add --detach $src $sha
  if ($sha -eq $old) {
    Copy-Item "$it/point_staircase.py","$it/point_staircase_report.py" "$src/$it/"
  }
  Push-Location $src
  mvn.cmd -B -ntp -f platform/pom.xml verify
  Push-Location platform/workbench-ui
  npm.cmd ci --prefer-offline --no-audit --no-fund
  npm.cmd run build
  Pop-Location
  & $py -B -u -X utf8 "$it/point_staircase.py" @tools --output $out --short-commit $sha
  & $py -B -X utf8 "$it/point_staircase_report.py" $out --short-commit $sha --write
  & $py -B -X utf8 "$it/point_staircase_report.py" $out --short-commit $sha
  Pop-Location
}
~~~

两轮各自通过 Nginx 建图、发布、启动，Nacos 批量 2。预热 5 条/秒 20 秒，定速 5 条/秒 30 秒，升载 10 条/秒 30 秒，再以 5 条/秒注入故障 10 秒。每段排空再进入下一段。故障段第三笔落盘后关闭交换，查证返回 503。全部输入提交且观察到至少两次被阻查证后放开查询。升载超限仍继续故障段，不再提高速率。

任一服务未连接、监听越界、输入速率偏差超过 1%、十秒窗口未收足、60 秒无进展、错序、额外请求、日志断档、放开查询前越过未知队首、校验不一致、进程或目录未清理均为失败。不得把 incomplete.json.gz 当作完成记录。仅存档脱敏产物，不复制运行凭据和私有配置。
