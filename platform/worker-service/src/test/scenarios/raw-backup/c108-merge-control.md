# 暂停单表后台合并时的原报回读对照

2026-12-29 北京时间，基线 `0e2ae11636b2517fb0207e2126b8b79fc840f413`。承接[原七阶段失败及独立异文停领复测](c108-group-recheck.md)。本轮只运行一次原样的 [RawBackupGroupIT](../../java/io/gewu/platform/worker/ingress/backup/RawBackupGroupIT.java)，另在同一临时实例的两个新空库做写入对照。见[脱敏实录](c108-merge-control.txt)。

**暂停后台合并仍未得到七行。** 在此次配置下，一次请求供入两份同文和一份异文，首次可见的数据部件只含两行。分三次供入时，两份同文与异文同时可见，恢复并显式合并后同文只留一份，异文仍在。后两组仅验证存储行为，未启动消费者，三行共存时的停领仍未覆盖。

## 原七阶段结果

管理宿主在建表后确认无行、无活跃数据部件，暂停这张表的后台合并后才启动原用例。JUnit 发现 1、失败 1、跳过 0、中止 0。临时宿主退出码 27 表示预期的七行到六行对照未成立。

| 阶段 | 备份组下一位置 | 计算入口下一位置 | 物理行 | 结果 |
| --- | ---: | ---: | ---: | --- |
| initial | 1 | 0 | 1 | 通过 |
| unavailable | 1 | 3 | 1 | 通过 |
| reopened | 1 | 3 | 1 | 通过 |
| reply-interrupted | 1 | 3 | 2 | 通过 |
| caught-up | 4 | 3 | 4 | 通过 |
| seeded-conflict | 4 | 3 | 6 | 两处位置先通过，整表七行断言失败 |
| conflict-stopped | — | — | — | 未执行 |

[原夹具](../../java/io/gewu/platform/worker/ingress/backup/RawArchiveFixture.java) 在一个同步写请求中供入位点 4 的 A、A、B，收到成功响应。[原独立查询](../../resources/mapper/RawArchiveVerificationMapper.xml) 的同一次读回显示前四行依序完全匹配，A 和 B 各一行，意外位点、异来源、列数异常均为零。首差为 PAYLOAD，预期第二份 A 的位置已读到 B。此次写入没有记录 HTTP 的 written_rows，以下独立对照的响应计数不回填给原用例。

第六阶段尚未启动冲突消费者。此时组在 4、入口在 3、尾条 5 缺席，均不能证明消费者已自行停领或停领后尾条未写。上一轮独立 A、B 停领通过的结论保持原边界。

## 同库合并前后与独立写入对照

每一行对照使用各自的同一张表，前后没有补写。管理宿主在暂停期间记录一次快照，在 finally 中恢复该表后台合并，随后对该表执行一次显式最终合并并重新读取。表中部件用（行数，层级）表示，来自当前临时库 system.parts 中该表的活跃记录，按最小块号排序。此处的部件数不等于解析请求时的内部块数。

| 供数条件 | HTTP written_rows | 暂停时物理行与位点 4 | 暂停时部件 | 合并后物理行与位点 4 | 合并后部件 |
| --- | --- | --- | --- | --- | --- |
| 原七阶段，含前四行 | 未采集 | 6 行，A、B | (1,1) × 2，(2,1) × 2 | 6 行，A、B | (6,2) |
| 新空表，单次请求供三行 | 3 | 2 行，A、B | (2,1) | 2 行，A、B | (2,2) |
| 新空表，三次请求各供一行 | 1、1、1 | 3 行，A、A、B | (1,1) × 3 | 2 行，A、B | (2,2) |

两组新空表均沿用[原 DDL](../../../main/resources/db/clickhouse/raw_kafka_message.sql)和[原写入 Mapper](../../../main/resources/mapper/RawKafkaMessageMapper.xml) 的 TabSeparated 格式。相同合成来源、分区、位点、内容及顺序，仅改变请求分批。HTTP 计数来自各自的 X-ClickHouse-Summary。管理宿主调用[单表统计 Mapper](RawMergeObservationMapper.xml)，不带 FINAL 或位置过滤。实录数组依次为总行数、空间与来源及分区组合数、位点 0 至 3 各自行数、位点 4 的 A 与 B 各自行数、位点 5 行数。原表前四个位点在合并前后各一行，位点 5 均为零。

管理会话实读 async_insert=0、final=0、insert_deduplicate=1、optimize_on_insert=1。原夹具与对照的供数请求均显式关闭异步写入。单次请求在暂停期间已经出现写三行、落一个两行部件的现象，说明本轮少一份同文无需等到后台跨部件合并。分批对照另复现了恢复合并后同文收敛、异文保留。没有单独切换写入优化设置或跟踪内部执行步骤，不能把某个设置认定为唯一原因，也不能据此确定既往各轮的根因。

## 隔离与复核

- 先核实原工位干净，按[上轮依赖与离线构建条件](c108-group-recheck.md)串行执行 test-compile 与 build-classpath。Maven 使用 -o 及预热缓存，-gs 和 -s 均显式指定 platform/build-support/maven-central.settings.xml。编译通过，RawBackupGroupIT 和 RawArchiveFixture 的 class 文件 SHA-256 与上轮一致。
- 使用新短路径、独占回环 Kafka 4.1.2、新组和受限网络的无盘 QEMU，实查 ClickHouse 25.3.6.56。启动前可用内存 5270 MiB，JUnit 前 2988 MiB。应用身份沿用原权限，管理宿主使用独立临时身份，未向应用传入管理凭据。
- 三次控制都只针对各自全新临时库中带完整库名的 raw_kafka_message。发出 SYSTEM STOP MERGES 前已限定表名，三次 SYSTEM START MERGES 均返回成功，三次 OPTIMIZE TABLE 均指定该表及 FINAL。未使用全局操作，未修改引擎、生产配置、业务逻辑、原测试或断言。
- 7 个受控 PID 均退出，65044、53110、53111 无监听，本轮实例和卷已回收，旧卷未动。未启动正式服务栈、负载或全量验证，未做冻结或签收。
