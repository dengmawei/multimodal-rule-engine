# 原报同位异文停领与七行断言复测

2026-12-29 北京时间。基线 `eefcdc343a55b8332b2f83293dad71dc35aee33d`，接续[首次失败记录](c108-group.md)。两个入口分别运行一次，均使用原表、原查询及基线断言，未修改代码或配置。**独立异文停领通过。原七阶段在第六阶段失败，未验证同文副本与异文同时可见时的停领。**

## 独立异文停领通过

[RawBackupConflictIT](../../java/io/gewu/platform/worker/ingress/backup/RawBackupConflictIT.java) 的 [JUnit 脱敏记录](c108-pair-recheck.txt) 显示 1 个用例通过，无跳过或中止。

- 首个消费者实写位点 0 至 3，等待提交到 4 后退出。随后生产者发送 4、5 并核对回执，夹具向位点 4 追加 A 和 B。seeded-pair 实读原组下一位置 4，整表六行。
- 同组新会话在调用生产归档前核对首条的来源、分区、位点 4 和原文 A，设置已收标记。用例要求该标记为真，状态为 CONFLICT，线程在夹具发出关闭中断前自行退出，且新会话没有确认时间。
- pair-stopped 再次从 Kafka Admin 实读原组下一位置 4。[独立查询](../../resources/mapper/RawArchiveVerificationMapper.xml) 逐行匹配相同的前四行和位点 4 的 A、B，仍为六行，尾条 5 未写。此入口未放入第二份 A，也未启动计算入口。

## 原七阶段第五步后失败

[RawBackupGroupIT](../../java/io/gewu/platform/worker/ingress/backup/RawBackupGroupIT.java) 的 [JUnit 脱敏记录](c108-seven-recheck.txt) 显示 1 个用例失败，无跳过或中止。计算入口从零消费，重开读取原事务日志。暂停由备份接口拒绝注入，写后中断由测试端读到 HTTP 首字节后断开。

| 阶段 | 备份组下一位置 | 入口下一位置 | 实读物理行 | 判定 |
| --- | ---: | ---: | ---: | --- |
| initial | 1 | 0 | 1 | 通过 |
| unavailable | 1 | 3 | 1 | 通过，备份暂停时计算独立推进 |
| reopened | 1 | 3 | 1 | 通过，入口重开 |
| reply-interrupted | 1 | 3 | 2 | 通过，位点 1 已写未确认 |
| caught-up | 4 | 3 | 4 | 通过，重读 1、2、3 后只补 2、3 |
| seeded-conflict | 4 | 3 | 6 | 组与入口断言先通过，七行有序比对失败 |
| conflict-stopped | — | — | — | 未进入 |

第六阶段同一批请求追加位点 4 的 A、A、B，写调用返回成功。[夹具](../../java/io/gewu/platform/worker/ingress/backup/RawArchiveFixture.java) 基于触发断言的同一次整表回读给出差异。前四行按序全部匹配，位点 4 的 A 和 B 各 1 行，意外位点、异来源及列数异常均为 0。第六行预期第二个 A，实际是 B，故首差为 PAYLOAD。未另查快照归因。

[原 DDL](../../../main/resources/db/clickhouse/raw_kafka_message.sql) 的 ReplacingMergeTree 排序键含原文摘要，两份 A 的排序键相同。本次证据只确定读回少一份 A，没有观察到七行曾同时存在，也没有取得合并事件，无法判定副本何时消失或确认后台合并。不能用独立用例的六行通过替代此处七行要求，也不能反推上轮失败的实际行数。

## 隔离与回收

先核工作树、离线依赖和资源，再以 JDK 17.0.19 串行执行 Maven test-compile 和 build-classpath，范围为 worker-service 及必要依赖。使用 -o、已预热缓存和同时指定仓内 platform/build-support/maven-central.settings.xml 的 -gs 与 -s。编译成功并退出后，由临时 JUnit Platform 入口每次仅选一个类。Kafka 4.1.2 的 45 包清单与[首次记录](c108-group.md)一致，QEMU 和 ClickHouse 包复核[制品校验值](c108-clickhouse.md)。每轮实查版本 25.3.6.56，复核原 DDL 的 SHA-256 后建表。

两轮使用本工位新建的短路径、独立回环 Kafka 集群及新组、独立无盘 QEMU、随机临时身份和新空库。各虚机 2 GiB、2 个虚拟 CPU，受限网络仅向宿主回环转发 HTTP，无宿主挂载。首轮回收并核验后才启动第二轮。

| 入口 | 启动前可用内存 | 宿主端口（库、broker、控制器） | 退出后复核 |
| --- | ---: | --- | --- |
| 独立异文 | 5219 MiB | 60389、51453、51454 | 7 个受控 PID 均退出，三个端口无监听 |
| 七阶段 | 5293 MiB | 59554、57592、57593 | 7 个受控 PID 均退出，三个端口无监听 |

两套实例目录及本轮临时卷均已移除，旧卷未动。两份脱敏记录保留了进程、端口、JUnit 汇总、校验结果和失败位置。未做正式服务栈、真实存储停机、下游交付、负载、性能或全量验证，未冻结或签收。
