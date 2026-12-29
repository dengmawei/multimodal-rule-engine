# v2 交付跨 JVM 恢复与原尝试查证

2026-12-29 北京时间，基线 `38369b59a39c5f4b1b9dbfef9fd1f6ec6f6a1178`，实测源码 `d568b19267c7f4e430132dc80d0b1616895d21a2`。新增 [DeliveryKafkaRestartIT](../../java/io/gewu/platform/worker/commit/DeliveryKafkaRestartIT.java) 与回归 [DeliveryJournalIT](../../java/io/gewu/platform/worker/commit/DeliveryJournalIT.java) 各独占运行一次。两次 JUnit 各发现并通过 1 项，无失败、跳过或中止。[脱敏记录](c108-delivery-kafka-restart.txt) 包含合成身份、摘要、请求、回执号、两种隔离视图和退出结果。

**第 42 批的 A、B 各实际写入一次。B 已生效但未返回回执，重启后只有三次针对原尝试的 GET。第二代未能结算，第三代凭原回执提交后，释放前沿从 41 到 43，第四代重放后仍为 43。**

## 组合覆盖

- [DeliveryRestartTest](../../java/io/gewu/platform/worker/commit/DeliveryRestartTest.java) 有子进程和双 HTTP 目标，交付前缀用文件模拟。[HttpDeliveryIT](../../java/io/gewu/platform/worker/commit/HttpDeliveryIT.java) 使用 HttpDelivery、分区日志与内存接收器。两者本轮只做源码核对，未修改或重跑。
- DeliveryJournalIT 使用真实事务日志和样本回执。本轮仅将其中的独立消费者读法开放给同包测试。原用例回归中，子进程在 B 确认发送成功、提交前以 74 退出。位置 14 的确认仅在 read_uncommitted 中，位置 18 的第三代确认已提交。
- 新用例父进程保管独占 Kafka 和两个 [DurableReceiptPeer](../../java/io/gewu/platform/worker/commit/DurableReceiptPeer.java)。每端用独立目录，首次 PUT 以 CREATE_NEW、SYNC 创建效果文件，逐请求同步记录身份、方法、字节数和响应状态。GET 从磁盘取证。重复写入、身份不符、正文变化或额外请求均会使测试失败。测试结束前逐端核对效果号、尝试号、目标、摘要、实际字节和落盘回执号。

## 新用例实际读回

| 代次 | 实际 HTTP 与日志结果 | 释放条件 |
| --- | --- | --- |
| 1 | A PUT 12 字节返回 200，确认在位置 8。B PUT 12 字节已落盘，返回 204 无回执，预留在位置 10。子 JVM 32476 在验证未决后以 77 退出 | 锚点序号 8，已扫描零输出批 43，B 首个未决仍为第 42 批序位 1，只释放到 41 |
| 2 | 原尝试 GET 返回 503，锚点不变，再预留被 QUERY_ORIGINAL_ATTEMPT 拒绝。第二次 GET 返回 200，确认发送至 Kafka 后在提交前复核时撤权 | 返回 DELIVERY_LEASE_DENIED，旧会话再取水位及领取均被 DELIVERY_REPLAY_REQUIRED 拒绝 |
| 3 | 从同一交付日志重放，B 仍未决。第三次 GET 返回 200，回执与失权确认及目标原件一致，位置 22 确认提交 | 再次查证前只释放到 41，确认后到 43 |
| 4 | 同一锚点重新打开，A、B 各一笔尝试和确认，无待领或待查项 | 两端均释放到 43，积压归零 |

恢复端读取待发送原文次数为 0，三次 GET 请求体均为空。独立消费者从位置 0 读取，read_uncommitted 有 13 条业务事件，read_committed 有 12 条。只有位置 18 的第二代 CONFIRM 存在于前者，去除此条后两份事件逐条相等。已提交序号连续，只有两笔 RESERVE，只有第一代 A 与第三代 B 各一次 CONFIRM。物理位置间隔包含 Kafka 事务标记。两次测试使用不同集群，位置只在各自日志内比较。

## 范围与资源

- 先核仓内设置及预热缓存，Maven 离线，-gs 和 -s 均指定 platform/build-support/maven-central.settings.xml，对 worker-service 及所需依赖执行 test-compile 与 build-classpath。构建退出后由临时 JUnit Platform 入口分别选类，串行运行。Kafka 4.1.2 单节点使用新短路径和回环端口，测试仅令自行创建的交付子 JVM 在断点退出。
- 退出后两组各 8 个受控 PID 均无存活。新增用例 64525、64528、64523、64524 和回归 57763、57764 均无监听，本轮实例目录已回收。脱敏记录 SHA-256 为 `ecdf2204fc6d7797d29a58bb925b3928a9ce1947ca5d6ec0493ec99324cc3514`。
- 实际执行生产 DeliveryJournal、TargetDelivery 和 HttpTarget，Kafka 事务、HTTP 请求及目标落盘均实测。合成计算帧、可信锚点交接、写权与撤权由夹具控制。204 模拟无回执，503 模拟查证不明。未演练正式控制服务接管、网络断链、接收器或 broker 重启、掉电和跨机恢复。未做性能、全量或签收验证。
