# 实时均温负载复核

[结果和差距](README.md) · [单机联调环境](../local-integration/README.md) · [旧网格原始记录](../m0-review/legacy.md)

## 只读复核

从仓库根目录运行。使用 Python 3.11 和[验证依赖](../../build-support/local-integration/requirements.txt)，不连接外部服务。脚本按冻结序列重新推导输入、成员、结果、尝试和目标回执，对照两个运行的制品摘要、连续帧链、逐笔正文、提交时间、未决峰值和浏览器读数。负例只修改内存副本。

~~~powershell
$it = 'platform/build-support/local-integration'
python -B -X utf8 "$it/point_load_report.py" platform/docs/point-load
python -B -X utf8 "$it/point_load_report.py" platform/docs/point-load/sustained
python -B -X utf8 "$it/test_point_load.py" -v
python -B -X utf8 "$it/test_point_accounts.py" -v
python -B -X utf8 "$it/test_runner.py" -v
~~~

## 在授权的隔离测试机复跑

按单机联调说明准备测试机、依赖和已核实来源的本地工具，不接入现有数据库或桶。下例使用该文约定的本机目录布局，输出目录必须新建。使用本机 Chrome，前端依赖由锁文件固定。

~~~powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -ntp -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci
npm.cmd run build
npm.cmd test
npm.cmd run test:browser
Pop-Location

$lab = 'D:\lab'
$it = 'platform/build-support/local-integration'
$output = Join-Path $lab ('point-load-' + [guid]::NewGuid().ToString('N'))
python -B -X utf8 "$it/point_workbench.py" --case load `
  --mysql "$lab/mysql/bin/mysqld.exe" --kafka "$lab/kafka-libs" `
  --redis "$lab/redis/redis-server-5.0.14.1-windows-amd64.exe" `
  --nacos "$lab/nacos/target/nacos-server.jar" --minio "$lab/minio.exe" `
  --nginx "$lab/nginx/nginx.exe" --output "$output"
python -B -X utf8 "$it/point_load_report.py" "$output" --write
~~~

每条命令须成功退出。默认按 2、16 串行启动两套新环境，单档定位可加 `--batch 2` 或 `--batch 16`，联合复核要求两档完整。运行期不重建制品。每套使用新身份、主题、独占库、桶前缀和回执目录。驱动退出时关闭子进程并回收临时目录。输出仅选取 `run.json`、`backlog.json`、`drained.json`、对应视口截图及汇总，保留真实运行标识用于交叉检查。

## 配置和计量

控制服务通过本轮 Nacos 的 `gewu.run-start.point-batch-size` 设置均温每轮每分区的读取上限，启用生命周期时生效。默认 16，允许 1～32，超出范围启动失败。128 KiB 的读取上限不变。重启加载，保留原有行锁、逐帧授权和提交责任。历史基线每轮每目标最多推进一笔，优化后每个目标独立使用同一批量上限。工作台不提供修改正式批量的写入口。关注阈值只影响界面排序。

新版 `--case load` 在原三段之后保留同一实例和成员状态，再按每 200 ms 一条持续发送 300 条。归档用 `profile=sustained` 区分，禁止混合两档负载。脚本要求首末 Kafka 回执折算速率在 4.95～5.05 条/秒，每 10 秒边界前累计收到 50、100、150、200、250、300 条。检查点按严格小于边界的时间计，已收但未确认最多 2 笔，全部采样点最多 5 笔。最终逐条核账。该判据用来识别持续积压，允许末尾请求仍在途。旧归档按原三段原样复算。

[负载驱动](../../build-support/local-integration/point_load.py)按单调时钟计时。每段起发为相对零点，按固定计划逐条发送并等待 Kafka 全副本回执，逐条检查主题、分区和偏移。每段先完全结清再开始下一段。每段截止为计划持续时间加 90 秒，超时保存当时的曲线并报错。代理启动和规则配置用时不计入，首条业务数据计入。故障期的只读观测与计时并行。

- `run.json` 的 `samples` 每行依次是读完日志的微秒、Kafka 已确认输入数、已提交帧数、已预留尝试数、A 实效文件数、控制库已确认笔数。均为本轮累计数。读完库再数文件，两读数可能跨事务。首次观察值有采样误差。
- `timings` 按偏移依次列出发送、broker 回执、首次读到提交、预留、确认的微秒时间。首帧缺员，无交付。端到端为发送至控制库确认，包含受阻等待和查证。以升序第 ⌈0.99 × 样本数⌉ 个值为 P99。原三段各不足百笔，P99 即最大值。持续段取第 297 笔。段内分位数不能相加。相邻两次轮询之间完成的步骤可落在同一采样点，差值 0 表示无法分辨。
- 未提交输入为 Kafka 确认数减已提交帧，待结清为已生成的目标责任数减已确认笔数。本序列仅首帧无输出，责任数为已提交帧减一，最小为零。正式运行页按分区锁内的真实责任队列计数，包括回执未知，不从帧数外推。旧段另看交接记录。
- 实际输入速率按首末 broker 回执间的间隔数除以秒数。提交速率从该段起发算到最后一帧提交，确认吞吐从段起发算到全部结清。停发追平从末笔 broker 回执算起。故障恢复分别从放开查证算到原效果确认和该段排空。
- [离线核账](../../build-support/local-integration/point_load_report.py)复用[逐帧复算](../../build-support/local-integration/point_accounts.py)，独立检查实际 PUT、目标落盘及回执。回执丢失时只能按原效果查询，新增尝试、重复生效、缺失帧或身份错配均报错。两档结果分别核对，禁止借用另一运行的目标或监控证据。
