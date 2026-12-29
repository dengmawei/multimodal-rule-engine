# 原报分批供数的七阶段实测

2026-12-29 北京时间。基线 `5ec4457aa79b8e3e45025dd9f1f1e99f6811f75d`，实测源码 `9f9f33c953d03a177632bbea1f2ca9218658b22a`。[分批入口](../../java/io/gewu/platform/worker/ingress/backup/RawBackupSplitGroupIT.java) 单独运行一次，JUnit 发现 1、通过 1、失败 0、跳过 0、中止 0。见[脱敏原始记录](c108-split-group.txt)。

**同位 A、A、B 三行同时可见时，备份新会话收到位点 4 的 A 后自行停领。** 停领前后均逐行核对七行，备份组下一位置为 4，计算入口下一位置为 3。尾条 5 已收到生产回执，原表中没有该位点。[单请求入口上轮失败](c108-merge-control.md)保留，本轮未重跑该入口。

## 供数与断言

两个入口共用 [RawBackupGroupIT](../../java/io/gewu/platform/worker/ingress/backup/RawBackupGroupIT.java) 的七阶段流程。原入口把位点 4 的 A、A、B 一次写入。分批入口依次发出三个独立同步写请求。两者的整表预期相同，均要求前四行和冲突三行完整匹配。原 DDL、生产代码、应用权限及设置均未改变。

| 阶段 | Kafka Admin 实读组下一位置 | IngressRun 下一位置 | 原表物理行数 | 本轮检查 |
| --- | ---: | ---: | ---: | --- |
| initial | 1 | 0 | 1 | 位点 0 已归档并确认 |
| unavailable | 1 | 3 | 1 | 归档接口拒绝新批次，计算实读 0 至 3，3 解析拒绝 |
| reopened | 1 | 3 | 1 | 更高许可重开同一入口事务日志，前三批内容通过核对 |
| reply-interrupted | 1 | 3 | 2 | 位点 1 已落库，收到 HTTP 首字节后断开，本会话未确认 |
| caught-up | 4 | 3 | 4 | 同组重读 1、2、3，仅补 2、3 |
| seeded-conflict | 4 | 3 | 7 | 已发送 4 和 5，原表位点 4 有两份 A 和一份 B |
| conflict-stopped | 4 | 3 | 7 | 会话自行退出，原表七行保持，5 仍缺席 |

新会话先核对批次首条的来源、分区、位置与原文字节，记录实际位置后调用生产归档。夹具在 close 发出中断前等待 CONFLICT 和线程退出，断言本会话确认时间为空。实录中的 receivedOffset=4、alive=false、confirmed=false 对应这次检查。两次七行断言均用[独立单表查询](../../resources/mapper/RawArchiveVerificationMapper.xml)，不按位点过滤、不去重。

## 同表恢复合并后的回读

管理宿主在新库使用[原表结构](../../../main/resources/db/clickhouse/raw_kafka_message.sql)，确认空表后只暂停该表后台合并。JUnit 退出后仍在暂停条件下，用[统计 Mapper](RawMergeObservationMapper.xml)复核。随后在 finally 恢复本表合并并执行一次表级最终合并，未补写或重开消费者。

| 检查点 | 总行数 | 位点 0、1、2、3 | 位点 4 的 A | 位点 4 的 B | 位点 5 | 活跃数据部件行数 |
| --- | ---: | --- | ---: | ---: | ---: | --- |
| 停领后，合并暂停中 | 7 | 各 1 行 | 2 | 1 | 0 | 1、1、2、1、1、1 |
| 恢复并显式合并后 | 6 | 各 1 行 | 1 | 1 | 0 | 6 |

## 两个独立空表的请求级对照

在同一临时实例另建两个新空库，各自使用原表结构。两次均暂停对应表的合并，管理宿主使用同一身份、同一[写入格式](../../../main/resources/mapper/RawKafkaMessageMapper.xml)和完全相同的 A、A、B 请求体，分别在这一个 HTTP 写请求上指定 optimize_on_insert。两者均为同步写入，未改全局、用户配置或应用请求。每张表都在 finally 恢复合并，再做一次表级最终合并。

| 请求值 | HTTP written_rows | 暂停时的原表可见行 | 暂停时活跃部件（行数，层级） | 合并后可见行 |
| --- | ---: | --- | --- | --- |
| 0 | 3 | A、A、B | (3, 0) | A、B |
| 1 | 3 | A、B | (2, 1) | A、B |

管理宿主在对照前后查询到的默认值均为 1。本轮证明该设置影响单请求写入后同文副本的可见数量，即使后台合并已暂停也有差异。HTTP 报写三行不能单独证明三行同时可见。该机制与上轮现象一致，未追溯断定既往各次失败的唯一原因。对照空表没有启动备份消费者。

## 工程与回收

- 原七个检查点及整表预期与基线逐项静态比对。首次编译 `dd108fde` 在 RawBackupGroupIT 第 181 行失败，误用 offset()。按 SourceCatalog.Offset 契约改为 position() 后复核并重新编译成功。Maven 使用 -o、预热缓存、同时指向仓内 platform/build-support/maven-central.settings.xml 的 -gs 和 -s，范围为 worker-service 及其所需模块的 test-compile 和 build-classpath。
- 串行编译退出后才启动独占回环 Kafka 4.1.2、无盘 QEMU 和 ClickHouse 25.3.6.56。使用新短路径、临时身份、全新组和空库。虚机启动前可用 5106 MiB，JUnit 前可用 2826 MiB。管理命令均指定各自完整库表名，三次恢复均成功。
- 本轮 7 个受控 PID 已退出，53363、62188、62189 均无监听。临时实例和新卷已回收，旧卷未动。未运行正式服务栈、下游交付、性能或全量验证，未作冻结或签收。
