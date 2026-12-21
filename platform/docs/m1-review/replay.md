# 候选复核与重建

[返回验收单](README.md) · [原始环境准备](../local-integration/README.md) · [联验依赖版本](../../build-support/local-integration/requirements.txt)

在隔离入站的 Windows x64 测试机上，从包含本目录的提交执行。生产候选为 `31aa572`，本次新增驱动只用于独占的测试进程。先确认与候选之间无服务生产代码、UI 源码、依赖或配置变更。准备独立可写短路径、已核实的工具和 Python 3.11 虚拟环境。所有命令从仓库根目录启动，每步退出码必须为 0。每轮新建目录，禁止接入共享环境。Maven 使用新构建目录和已预热缓存。若使用自定义缓存，统一通过 `MAVEN_ARGS` 传给驱动启动的子构建。

```powershell
$it = 'platform/build-support/local-integration'
$settings = (Resolve-Path platform/build-support/maven-central.settings.xml).Path
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:MAVEN_ARGS = "-o -gs $settings -s $settings"
$env:PYTHONUTF8 = '1'
mvn.cmd -B -ntp -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci --prefer-offline --no-audit --no-fund
npm.cmd test
npm.cmd run build
npm.cmd run test:browser
Pop-Location
python -B -m unittest discover -s $it -v
python -B "$it/verify_review.py" platform/docs/m1-review
python -B "$it/point_load_report.py" platform/docs/point-load
```

最后两条只读归档。第一条逐支核对样本、草稿、发布指纹、输入、目标、运行事件、交接、恢复和两轮服务摘要，第二条复核两档旧测量。它们都不能替代下列真实联验。

## 私有资源与实机步骤

`$lab` 是按环境说明准备的仓库外私有目录。下例中的工具路径按实际安装调整。各案例使用同一批 JAR、ZIP 和 UI 文件，期间不重新打包。四个 commission 分支可用 `--branch` 各自指定新输出根目录，最后按分支目录名放到一起核账。录像使用 Playwright 配套 FFmpeg。Nacos 内部端口可能监听通配地址，只在隔离环境运行。本次沿用 [M0 复建](../m0-review/README.md)的本机回环限制，仅给 Nacos 测试 JVM 附加本机回环绑定 agent，并检查进程监听地址。未改系统网络、业务服务和授权断言。

```powershell
$root = Join-Path $lab ([guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $root
$mysql = "$lab/mysql/bin/mysqld.exe"
$kafka = "$lab/kafka-libs"
$redis = "$lab/redis/redis-server-5.0.14.1-windows-amd64.exe"
$base = @('--mysql',$mysql,'--kafka',$kafka,'--minio',"$lab/minio.exe",
          '--nginx',"$lab/nginx/nginx.exe",'--nacos',"$lab/nacos/target/nacos-server.jar")
$services = $base + @('--redis',$redis)
python -B "$it/upgrade_rehearsal.py" --mysql $mysql
python -B "$it/point_routing.py" --kafka $kafka
python -B "$it/partition_commit.py" --kafka $kafka --http
python -B "$it/point_recovery.py" --kafka $kafka --redis $redis
python -B "$it/point_workbench.py" @services --case normal --output "$root/admission"
python -B "$it/point_workbench.py" @services --case lifecycle --output "$root/life"
python -B "$it/point_workbench.py" @services --case transfer --output "$root/switch"
python -B "$it/run_diagnosis.py" @base --output "$root/diagnosis"
python -B "$it/point_workbench.py" @services --case commission --output "$root/commission"
python -B "$it/point_accounts.py" "$root/commission"
python -B "$it/run.py" @services --private-root $root --report "$root/rounds.json"
```

- 路由、交接队列、Redis 恢复和原更新在 `worker-service/target`，事务与 HTTP 记录在 `control-service/target/partition-progress.json`。分区脚本检查生成时间、测试数和跳过数。不同测试各自使用全新的集群、主题、身份和 HTTP 目标，不能拼接为一次运行。
- [升级演练](../../build-support/local-integration/upgrade_rehearsal.py)只启动传入的 mysqld 和同目录的 mysql、mysqldump。先执行 M0 留存的 20、43、6 号边界以内脚本。包库 V002 按已有基线核对两列。资产库此时为空。插入一条 ACTIVE 旧图引用，分别备份升级前后全库，恢复到不同的全新库，再对旧备份重做升级。恢复时无需删除原库。该探针仅使用测试记录，未恢复生产备份。
- 首次直接比对导出文件时，恢复后的 MySQL 为指定排序规则的列补写显式字符集。最终逐列比较实际字符集与排序规则，在列定义中只统一与排序规则相同的字符集声明，保留数据和其余 DDL 的字节比对。任何实际差异均中止。
- 归档只保留业务回执、测试标识、清理报告、构建摘录与浏览器画面。凭据、原始进程配置、备份、全量进程日志和缓存路径不入库。`binding.webm` 为原录屏。`commission.mp4` 使用 FFmpeg 从原录屏完整转码为 H.264、10 fps，源 SHA-256 为 `adac705bb9cd4b646ee6479cf2929d1db0dcb57172173d8625de0e72d639e7fa`。
