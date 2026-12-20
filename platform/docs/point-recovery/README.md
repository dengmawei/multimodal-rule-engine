# 机组检查点恢复与缺帧暂停

[工单 #21](https://github.com/dengmawei/multimodal-rule-engine/issues/21) · [分区契约](../partition-commit.md) · [本机联验记录](point-recovery.json)

2026-12-20 在 Windows 上完成独立 Redis、Kafka 和 HTTP 目标联验。另跑 Maven 全量 verify，20 个模块通过，738 项测试，失败、错误和跳过均为零。

## C18 回退后接续

第一进程用 G1 的 100～102 提交三帧，另存第 1 帧检查点。实读 Redis 已到第 3 帧，用过期前驱尝试替换被拒。随后模拟数据回退，将镜像替换为第 1 帧并退出。第二进程重新打开 Kafka 分区，核对集群、主题实例、授权和已提交前缀后恢复。

| 采样 | 来源 offset | 提交序号 | 阶段下一位置 | 恢复或接续动作 |
| --- | --- | --- | --- | --- |
| 100 | 700 | 1 | 21 | 检查点只有 P101 的 10 ℃，缺员无输出 |
| 101 | 701 | 2 | 22 | 补回 P102 的 40 ℃ |
| 102 | 702 | 3 | 23 | 替换 P101 为 20 ℃，保留 P102 的原时间和位置 |
| 103 | 703 | 4 | 24 | P101 更新为 30 ℃，与 P102 的 40 ℃ 得到 35 ℃ |

第一进程通过[控制服务的 HTTP 交付链路](../http-delivery/README.md)顺序交付 101、102。第二进程补齐状态后，旧责任已经确认，队列为空。103 使用恢复后的成员计算，与无中断路径比较原输入、增量、交付身份和正文。重复提交同一帧后再重开日志，头仍为 4。按原帧责任交付 103 后再次重开，回执编号不变，无待发责任。

联验另向独立目标 A 重复一次 103 的相同请求并查询，所得回执与控制日志一致。核对目标持久化的正文和生效日志，三个不同输出依序各生效一次。原始记录中 `replayed` 对应 Redis 补写序号，`restored` 是接续前读回的状态，`putsBeforeRetry` 是人工重复请求前的全部写入请求，`receipt` 和 `applied` 来自目标。

## C19 缺口与处置

同一临时主题的另一个物理分区用于故障副本，写入相同授权和原第 1、3 帧，刻意缺少第 2 帧。第 3 帧仍引用原第 2 帧。第二进程先尝试打开这个副本，控制服务拒绝开放该分区，返回如下暂停记录。Redis 原字节不变。随后独立验证完整日志，故障副本不会自动切换到其他分区。

| 空间 | 运行 | 版本 | 阶段 | 分区 | 缺失序号（含两端） | 原因 |
| --- | --- | --- | --- | --- | --- | --- |
| plant-a | run-g1 | V3 | mean | G1 | [2, 2] | `PARTITION_REPLAY_GAP` |

宿主应保留输入、最后确认的镜像和原交付责任。先核对暂停记录中的分区和完整前驱，恢复原日志或检查点材料，再重开并重新查证当前授权。不得以最新采样代替缺帧。连接失败、写响应丢失或授权变化也会中断恢复，不能据此判定未写入或释放原输入。

## 使用边界

- [控制服务](../../control-service/src/main/java/io/gewu/platform/control/application/PartitionCoordinator.java)在原分区锁内为当前持有者提供固定头的历史视图。原始检查点由受信任宿主在 Redis 之外独立保管。新运行的零号边界用固定机组计划摘要登记，后续检查点只能取自已追平的恢复结果。宿主保留原日志中的输入切点和全部交付责任。
- [Worker](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/PointRecovery.java)核对计划、状态编码、完整边界、快照摘要及组内序号。先从原检查点推导镜像所在前缀，逐字节核实 Redis。镜像缺失、领先或不符时从已核实的检查点重建。原检查点缺失时停止。验证和补齐只替换成员贡献，禁止重跑历史均温或输出。
- [Redis 适配器](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/RedisPointStore.java)按完整分区身份派生单键。宿主提供已授权的 Jedis 客户端并负责关闭。每步以 Lua 比较原值并替换整份快照和边界。追平后回读镜像并重新核对分区头和许可，才开放下一次采样。来源 offset 与阶段位置分别保留。
- 本次沿用[有界分区日志](../partition-journal/README.md)，控制服务重开需要完整前缀。恢复验证成本随检查点后的帧数增长。联验按 Java 宿主组件执行，未启用跨机 RPC、日志回收或生产环境自动调度。HTTP 目标用来核对一次生效和回执，不涉及生产交付重试调度。

## 复跑

Windows 上使用 JDK 17、Maven 3.9.x、Python 3.11 和[联调依赖](../../build-support/local-integration/requirements.txt)。在仓库根目录将 `$kafkaLibs` 指向 Kafka 4.1.2 的 libs 目录，`$redisServer` 指向 Redis 服务端可执行文件。本次使用 Redis 5.0.14.1 Windows 版。脚本启动独占回环进程、随机端口和临时凭据，结束时回收。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
python -B platform/build-support/local-integration/point_recovery.py --kafka "$kafkaLibs" --redis "$redisServer"
mvn.cmd -B -ntp -f platform/pom.xml verify
```

[脚本](../../build-support/local-integration/point_recovery.py)编译并运行[联验程序](../../build-support/local-integration/PointRecoveryProbe.java)。成功后核对 `platform/worker-service/target/point-recovery.json`。每次新建集群、主题和写许可，帧摘要会变化。相同运行和绑定下，103 的输出身份、交付身份、目标正文和回执应保持一致。
