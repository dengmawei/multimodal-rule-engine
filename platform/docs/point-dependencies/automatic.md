# 同机多 Worker 自动分配与故障接管

2026-12-24，北京时间。基线 [9842a69](https://github.com/dengmawei/multimodal-rule-engine/commit/9842a69b8f9e27b86a6f5fa1a8e5446e05e1359b)，受测提交 `e47f2314bbc21e71834666c06aca74af8f9507dc`。关联 [#88](https://github.com/dengmawei/multimodal-rule-engine/issues/88)。本轮使用同一台 Windows 11 的独立 JVM，单节点 Kafka 4.1.2 KRaft、MySQL 8.0.46、鉴权 Nacos 2.5.2、Nginx 1.31.10 和 Chrome。跨主机与独立故障域仍待授权环境。

## 实测结果

两轮各启动两个 Worker 进程，使用独立的数据库和 Kafka 主题。槽位按 `pressure-1`、`pressure-2` 的顺序列出。首轮使用默认容量，第二轮显式互换。首个持有者随容量改变，接管由控制进程自动完成。

| 轮次 | 可用槽位 | 初始持有者 → 接管者 | 暂停次数 | 首次暂停至取得新许可 | 原始记录与截图 |
| --- | --- | --- | ---: | ---: | --- |
| `c1f7a2a6183b` | 1、2 | pressure-2 → pressure-1 | 5 | 1160 ms | [调度](automatic/12/workers.json) · [浏览器](automatic/12/browser.json) · [资产管理](automatic/12/assets.png) · [受限用户](automatic/12/viewer.png) |
| `209f23492421` | 2、1 | pressure-1 → pressure-2 | 5 | 1142 ms | [调度](automatic/21/workers.json) · [浏览器](automatic/21/browser.json) · [资产管理](automatic/21/assets.png) · [受限用户](automatic/21/viewer.png) |

两轮失联宽限期均为 1000 ms。表内耗时仅覆盖首次暂停派发到控制进程拿到新许可的区间，未度量进程退出至恢复提交的端到端时延。故障记录中的退出码 1 来自联验脚本主动终止持有者进程。

- **写权与恢复**　原持有者对位置 1 的候选在换权前查证为 `UNKNOWN`，换权后迟交得到 `PARTITION_FENCED`，再次查证为 `NOT_COMMITTED`。接管者从位置 0 的已提交状态恢复，重算位置 1 的输入和增量摘要均与原候选一致。Kafka 日志重新打开后两轮均仅有两次提交，`epoch`、`commitSeq`、`nextPosition` 均为 2。
- **数据与权限**　两轮 `P101.dp` 均依次提交 0.70、0.65 MPa，资产端拒绝旧窗口写入并返回 `STALE_POINT_WINDOW`。通过 Nginx 访问的 Chrome 159.0.8154.113 页面显示最终值 0.65 MPa，事件 ID 和采样时间与第二次提交一致。受限用户看不到活动明细，两次越权请求均返回 HTTP 403。
- **回归与复核**　[全量构建摘要](automatic/build.txt)记录了 23 个模块、933 项测试，失败、错误和跳过均为 0。本机联验工具的 `test_runner` 和 `test_review` 共 8 项测试通过。[离线核对脚本](automatic/check.py)逐轮校验容量、进程、换权、迟到候选和提交，再跨轮比对计划、提交内容和去除观测时间 `observedAt` 后的浏览器记录，结果为 `PASS`。

## 调度和写权

[分区调度](../../control-service/src/main/java/io/gewu/platform/control/application/PartitionPlacement.java)负责为单个已授权分区选择 Worker。候选必须匹配受信名单中的 Worker、会话和 SDK 摘要，并具备本次冻结计划所需能力。调度读取固定地址的 `point-admission`，先比较可用命令槽位，平局按 Worker ID 排序。已有匹配会话时保持原归属，避免刚占用最后一个槽位就被迁走。没有可用接管者时暂停派发。

探活不占分区锁。连续失联越过宽限期后，[分区协调器](../../control-service/src/main/java/io/gewu/platform/control/application/PartitionCoordinator.java)复核预期代次、完整前驱和写权，再把新许可写入同一条事务日志。单次探活失败不推断提交结果。迟到计算仍须用原帧查证。重开日志后继续使用已提交的归属和前沿。

## 复跑与边界

在 `platform` 按[上轮工具准备](joint.md#复跑)设置路径并构建 Maven 制品与前端 dist。两个命令各自创建全新环境和输出目录。

```powershell
$tools = @('--mysql', $mysqld, '--kafka', $kafkaLibs, '--nacos', $nacosJar, '--nginx', $nginx)
& $python -B -X utf8 build-support/local-integration/point_dependencies.py @tools --automatic --slots 1 2 --output target/slots-12
& $python -B -X utf8 build-support/local-integration/point_dependencies.py @tools --automatic --slots 2 1 --output target/slots-21

# 不传目录时核对仓库内已归档的两轮记录
& $python -B -X utf8 docs/point-dependencies/automatic/check.py
& $python -B -X utf8 docs/point-dependencies/automatic/check.py target/slots-12 target/slots-21
```

- [联验脚本](../../build-support/local-integration/point_dependencies.py)核对 Nacos 里的两个实例及不同会话，提供本轮地址、临时凭据和受信名单。它只读取实际被选中的 Worker ID，终止该子进程。没有向接管者写入许可、代次或切换指令。保留无 `--automatic` 的[原有手动换权联验](joint.md)。
- [控制进程联验入口](../../build-support/local-integration/PressureDispatch.java)在控制服务 JVM 中驱动调度节拍。它构造两次合成采样，在第一次提交后暂扣第二次计算候选，模拟结果延迟。[隔离数据通道](../../build-support/local-integration/PressureChannel.java)用本轮主题分区 1、2 投递任务，分区 3 回传候选。只有控制日志写分区 0。两次计算使用[真实算子加载与状态恢复](../../build-support/local-integration/DependencyWorker.java)，通过已提交增量恢复同资产关联和点发布状态。
- 控制层调度策略和 Kafka 事务日志为服务代码。调度节拍、演练授权、数据通道、合成输入、故障切点和资产观测转交由联验入口提供。未在生产环境启用后台调度。单分区演练没有覆盖多分区全局槽位预留、并行扩缩容、动态加入的新会话、生产身份、长断网或多副本容灾。
