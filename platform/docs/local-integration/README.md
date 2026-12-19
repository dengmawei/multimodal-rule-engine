# 单机多进程联调与复建

[验证程序](../../build-support/local-integration/) · [构建日志摘录](build.txt) · [两轮脱敏记录](rounds.json) · [验收结果](results.md)

用于 [#7](https://github.com/dengmawei/multimodal-rule-engine/issues/7) 的 C07 环境交接。每轮从空目录启动 MySQL、MinIO、两个 Redis、Kafka、Nacos、四个服务、Nginx 和两个独立回执目标。第一轮进程退出且卷已删除，才开始第二轮。每轮更换凭据、目录、集群和资源标识。无需现有数据库、共享桶或开发人员的 Nacos 配置。

## 复建前提

使用已获授权、隔离入站访问的 Windows x64 测试机和普通本地用户。所有客户端访问 IPv4 回环地址。Nacos 2.5.2 的 HTTP 端口绑定回环，其内部 gRPC、Raft 监听可能使用通配地址。需在隔离主机运行，禁止向外开放端口。Nacos 单机实例使用内嵌存储和新生成的鉴权材料。不要将此配置用于共享部署。

在仓库外准备专用、仅授权测试用户可读写的目录。以下用 `D:\lab` 作示例，可更换盘符和目录。无需注册系统服务。使用 JDK 17、Maven 3.9.x、Node.js ≥ 24.12、npm 和 Python 3.11。将以下文件放入测试目录，核实来源与摘要。每个工具保留原有依赖目录。

| 文件或目录 | 本轮来源及版本 |
| --- | --- |
| `mysql\bin\mysqld.exe` | [MySQL Community Server 8.0.46 Windows ZIP](https://downloads.mysql.com/archives/community/)，保留 `lib`、`share` |
| `nacos\target\nacos-server.jar` | [Nacos 2.5.2 ZIP](https://github.com/alibaba/nacos/releases/tag/2.5.2)，保留同版 `conf/application.properties` |
| `nginx\nginx.exe` | [Nginx 1.31.10 Windows ZIP](https://nginx.org/download/nginx-1.31.10.zip)，前缀、日志和配置均在每轮新目录 |
| `redis\redis-server-5.0.14.1-windows-amd64.exe` | 本轮使用 [Redis Windows 原生移植版 5.0.14.1](https://github.com/tporadowski/redis/releases/tag/v5.0.14.1)。下方从测试依赖提取，使用两个进程隔离。仅供封闭环境验证 |
| `minio.exe` | Go 1.26.5 编译的 `github.com/minio/minio@v0.0.0-20250907161309-07c3a429bfed`。可使用 `go version -m` 核对模块版本，`--version` 显示 DEVELOPMENT.GOGET |
| `kafka-libs\` | [独立依赖清单](../../build-support/local-integration/broker.xml) 中的 Kafka 4.1.2 及运行依赖。使用空目录，避免混入其他版本 |

## 操作步骤

从仓库根目录使用 PowerShell 运行。每个命令都应以退出码 0 结束，失败时先处理该步。已有同版工具可复用。下面拉取依赖的命令需要可用的 Maven、Go 和 Python 包源。示例不写全局配置。

~~~powershell
$lab = 'D:\lab'
$support = 'platform/build-support/local-integration'
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
java -version
mvn.cmd -version
node --version
npm.cmd --version
python --version

mvn.cmd -B -ntp -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci --prefer-offline --no-audit --no-fund
npm.cmd test
npm.cmd run build
Pop-Location

python -m venv "$lab\venv"
$python = "$lab\venv\Scripts\python.exe"
& $python -m pip install -r "$support/requirements.txt"
& $python -B "$support/test_runner.py" -v
mvn.cmd -B -ntp -f "$support/broker.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DoutputDirectory=$lab\kafka-libs"
mvn.cmd -B -ntp -f "$support/broker.xml" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:unpack '-Dartifact=com.github.codemonstur:embedded-redis:1.4.3' '-Dincludes=redis-server-5.0.14.1-windows-amd64.exe' "-DoutputDirectory=$lab\redis"
$env:GOBIN = $lab
go install github.com/minio/minio@v0.0.0-20250907161309-07c3a429bfed
~~~

若使用仓库的 [Central 设置](../../build-support/maven-central.settings.xml)，将其同时传给 `-gs` 和 `-s`。离线构建还需预热相应仓库 ID 的依赖缓存。本次使用预热缓存完成 Maven 验证。普通 `verify` 和前端构建不需要联调实例。

~~~powershell
$report = Join-Path $lab ("integration-" + [guid]::NewGuid() + ".json")
$arguments = @(
  '--private-root', $lab,
  '--mysql', "$lab\mysql\bin\mysqld.exe",
  '--minio', "$lab\minio.exe",
  '--redis', "$lab\redis\redis-server-5.0.14.1-windows-amd64.exe",
  '--nginx', "$lab\nginx\nginx.exe",
  '--nacos', "$lab\nacos\target\nacos-server.jar",
  '--kafka', "$lab\kafka-libs",
  '--report', $report
)
& $python -B "$support/run.py" @arguments
if ($LASTEXITCODE -ne 0) { throw "联调阻塞，查看 $report" }
Get-Content -LiteralPath $report -Raw -Encoding utf8
~~~

报告文件必须是新文件。总状态 `PASS` 要求两轮都通过，检查 `rounds[].stage`、`cleanup` 与前后集群身份。失败时返回非零，`BLOCKED` 下查看已完成项目、当前阶段和异常类型。连接超时、缺少文件及权限不足均保留为阻塞，未执行项没有通过结论。重新运行使用新报告和新目录。

## 权限、所有权与回收

| 资源 | 所有者与授权范围 | 拒绝检查与清理 |
| --- | --- | --- |
| MySQL | 引导用户在全新目录离线初始化，启动时设随机口令。仅引导阶段建库、应用仓库 DDL、创建测试表和账号。`package`、`control`、`workbench` 分别只获 `gewupackage`、`gewucontrol`、`gewuworkbench` 库的 SELECT、INSERT、UPDATE、DELETE | 每个账号操作本库探针表，分别对另外两库执行读写，必须返回 1142。停库后回收新卷，含账号和测试表 |
| MinIO | 引导用户建本轮桶与 IAM。包账号仅在该桶读位置及版本策略，在 `packages-<轮次>/` 下 GetObject、PutObject、DeleteObject。工作台不持有存储密钥 | 同轮兄弟前缀的真实对象读写均须 AccessDenied。删除前缀内探针。停服务后连同包材料、哨兵和策略销毁本轮卷 |
| Redis | 两个所有者各有专用进程、端口、认证口令与数据目录，只在本轮键 `gewu:<轮次>:state` 验证 SET、GET、DEL，INFO 和 DBSIZE 用于核验 | 交叉口令必须被拒绝。同名键可持有不同值，单侧删除不影响另一侧。逐键删除并检查各实例空库，禁用持久化 |
| Kafka | 独占单节点 KRaft、本机明文监听，无共享用户。测试程序建两分区主题，固定分区 1，拥有独立事务 ID 和两个不提交位点的旁路消费者 | 核对主题实例、各次 ACK 和两个消费视图，要求中止记录被过滤。停止 broker，回收独占卷及内部事务日志。没有验证共享集群 ACL |
| Nacos | 单机新建管理员限该测试实例，用于本轮引导与四服务接入。每轮独立 Group，发布一份公共和四份服务配置，私有路径及业务凭据由各进程外置文件提供 | 匿名读取被拒，四个实例均须按发布端口注册并下线。按原值核对后删除五个 Data ID，逐一确认不存在，回收内嵌存储和客户端缓存 |
| Nginx、工作台、包服务 | 仅代理 `/api/`，清除外部传入的服务授权头。工作台仅有 DELEGATE，writer 有 UPLOAD 和 READ，reader 只有 READ，other 属另一租户。隔离测试身份一小时失效 | 缺用户身份 401，只读上传和跨租户读取 403。包服务下线后读取 503。日志仅保留方法、响应码、上游码。先停调用方再清理存储 |
| Worker、控制服务 | 本轮只验证启动、导入配置、注册与下线。控制库独立迁移，Worker 无业务库账号 | 不开放正式运行或恢复权限，停进程并回收工作目录 |
| 目标 A、B | 复用 [ReceiptTargetProcess](../../build-verification/src/test/java/io/gewu/platform/verification/ReceiptTargetProcess.java)，各自持有目标 ID、口令、监听端口和独立目录，按效果 ID 写入及查证 | 对端口令 403，同键异内容 409。分别保留原目录重启并核对原回执、字节和唯一落地记录，验证后随卷销毁 |

本轮 Nacos 使用独占实例的管理员身份。迁入共享环境时，配置发布方需要本组 Data ID 的读写与删除权，服务身份只需读公共及本服务配置、注册与注销自身、发现依赖。未验证共享 Namespace 的细粒度角色策略。Redis 两份实例口令分别控制整个专用实例，不能当作同实例键前缀 ACL 的证明。

包库 V001 已含 `holder_id` 和 `purpose`。按[历史迁移说明](../WP01-T02-admission.md)确认两列齐备才跳过仅供旧表的 V002。其余脚本按各服务自身版本顺序执行。旧环境升级需独立评估，禁止将本脚本指向已有数据。

程序只跟踪自己创建的进程句柄，按逆序停止，逐轮清理新建的 `gewu-integration-<随机值>` 子目录。私有目录内含短期凭据、数据库文件和原始日志。系统强制中断后，先按本轮路径、启动时间、可执行文件和监听进程核实归属，确认进程已退出、目录无链接后仅清理该子目录。不要批量终止同名进程或清空父目录。归属存疑时保留现场，禁止复制私有目录到仓库。
