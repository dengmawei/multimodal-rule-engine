# 十分钟与分档升载复跑

[实测结论](README.md) · [脱敏样本](data/) · [单机工具准备](../../local-integration/README.md)

## 直接验算

在仓库根目录用装好 [联验依赖](../../../build-support/local-integration/requirements.txt) 的 Python 3.11 执行。只读归档，无需数据库和浏览器。

~~~powershell
$it = 'platform/build-support/local-integration'
$proof = 'platform/docs/point-load/staircase/data'
python -B -X utf8 "$it/point_staircase_report.py" $proof
python -B -X utf8 "$it/test_point_staircase.py" -v
~~~

复核程序检查各轮身份隔离、启动命令、运行版本、初始帧摘要、发送序列、每批偏移、每个采样点对应的日志前缀及目标回执。按原文独立重算两泵状态和均温，校验前驱链、效果、尝试及回执。将重建的汇总、CSV 和 SVG 与归档比较。每个命令退出码均须为 0。负例只改内存副本。

## 重建冻结版本

在获授权的隔离 Windows 测试机上使用全新的短路径私有目录。先按单机说明准备 JDK 17、Maven、Node、Chrome、Python 虚拟环境、MySQL、Kafka、MinIO、Nacos、Nginx 及联验依赖。下例的盘符和文件布局仅作示例。每一步成功后再继续。

~~~powershell
$lab = 'D:\lab'
$src = Join-Path $lab ('baseline-' + [guid]::NewGuid().ToString('N'))
$out = Join-Path $lab ('series-' + [guid]::NewGuid().ToString('N'))
$it = 'platform/build-support/local-integration'
$py = "$lab/venv/Scripts/python.exe"
git worktree add --detach $src f8b88ca4d24b6422a7df4e4a982179e6a0da4b84
Copy-Item "$it/PointIntakeProbe.java","$it/point_staircase.py","$it/point_staircase_report.py" "$src/$it/"
Push-Location $src
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -ntp -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci --prefer-offline --no-audit --no-fund
npm.cmd run build
Pop-Location
$tools = @(
  '--mysql', "$lab/mysql/bin/mysqld.exe", '--kafka', "$lab/kafka-libs",
  '--redis', "$lab/redis/redis-server-5.0.14.1-windows-amd64.exe",
  '--nacos', "$lab/nacos/target/nacos-server.jar", '--minio', "$lab/minio.exe",
  '--nginx', "$lab/nginx/nginx.exe", '--loopback', "$lab/loopback.jar"
)
& $py -B -u -X utf8 "$it/point_staircase.py" @tools --output $out
& $py -B -u -X utf8 "$it/point_staircase.py" @tools --output "$out/repeat" --repeat-2
& $py -B -X utf8 "$it/point_staircase_report.py" $out --write
& $py -B -X utf8 "$it/point_staircase_report.py" $out
Pop-Location
~~~

本机沿用 M1 已核实的 Nacos 回环限制工具，摘要见 `environment.json` 的 `loopback`。这是本机额外的运行依赖。若环境已将 Nacos 全部监听限定为 127.0.0.1，可省略 `--loopback`。启动和收尾两次核对监听，发现非回环地址即失败。Redis 程序仅用于复用环境清单校验，均温负载不启动 Redis。测试用取数探针从源码编译，只装到控制服务的联验 JVM。使用 JDK 17 内部 ASM，未验证其他 JDK。

驱动先后创建两个独立环境，通过 Nacos 加载 `gewu.run-start.point-batch-size`，分别设为 2 和 16。第三轮用 `--repeat-2` 单独复核批量 2。前两轮与补测之间不重建制品。每轮经 Nginx 用浏览器建图、发布、启动。目标 A 每笔强制落盘后原子移入，关闭故障注入。工作台启动阶段包含命令回执丢失查证，正式采样从启动确认后开始。

任一环节连接失败、来源混用、探针缺失、日志断档、60 秒无进展、停发后 600 秒仍未排空、清理失败或制品变化，均不得计为完成。采样期异常时保留 `incomplete.json.gz` 供定位，不能替代 `run.json.gz`。输出目录必须新建，原始运行目录中的配置和凭据不进入仓库。

## 负载与读数

沿用 [M1 输入生成器](../../../build-support/local-integration/point_load.py)。偏移从 0 起，D1、D2 交替，上报的事件时间从 1767225600000 ms 起每条加 1 秒。de 为 20 + 2 × (偏移 mod 18) ℃，nde 为 41。只有预热第一帧缺员，无输出。各段保持同一实例与成员状态。每段首条在起点发，之后按固定计划发送，逐条等待 Kafka 全副本回执并校验主题、分区和偏移。

- 预热 20 秒发送 100 条，完全结清后进入 600 秒、3,000 条的定速段。随后每档 30 秒，依次计划每秒 10、20、40、80 条。每档等到计划结束且全部确认才进入下一档。至少测一次升载，首次升载超限后停止。
- 每 10 秒取严格早于计划边界的最后读数。每个窗口须按计划收足，首末 broker 回执折算速率相对计划偏差不超过 1%。最后 20 秒总积压净增超过一秒的计划输入量，标记该段末尾仍在超限增长。窗口中间的积压、峰值和停发后排空另列。此判据可能漏掉早期增长后维持高位的情况。另按 M1 旧判据报告 5 条/秒段的检查点和峰值。
- `run.json.gz` 中的 `producer` 按偏移记录发送、broker 确认。`batches` 记录首次观察微秒、首偏移、实收条数。探针逐批输出实际来源和每个位置，在线核对全为本轮分区 0 且严格连续后压缩成范围。位置不是 Kafka 消费组提交点。该路径不持久化单独的取数游标，恢复依据仍是计算帧。
- `samples` 各列为单调时钟微秒、broker 已收、已取回、已提交、已预留、已确认，全轮累计。先读控制库增量再读探针完整行，共用一次观察时间，二者可能跨事务。同一采样间隔内的阶段差可为零。探针每个非空批次追加并刷新一行，数据库轮询最多休眠 40 ms。开销未扣除。
- 未接管 = 已收 − 已取回，计算中 = 已取回 − 已提交，待交付 = max(0, 已提交 − 1) − 已确认。待交付含已预留未确认。目标确认以控制库收到 A 的 APPLIED 凭据为准，最终另核对 PUT 日志和生效文件。三个差值相加为同一时刻总积压，各自峰值不可相加。
- `curve.csv` 各段独立从 0 计，`seconds` 为计划检查点，`observedUs` 为段内实际采样时刻。load 为发数期，drain 为停发追平，empty 为最终已排空。`summary.json` 中窗口计数和速率依次为 broker、取回、提交、预留、确认。含排空吞吐用该段全部确认数除以起发至排空的秒数。排空时间从计划截止算起，另列末条 broker 回执至结清。延迟分位取升序第 ⌈p × N⌉ 笔，端到端从实际发送至首次读到确认，包含停发后才完成的样本。
