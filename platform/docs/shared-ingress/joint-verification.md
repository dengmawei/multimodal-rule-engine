# #144 与 #145 同候选复测

2026-12-27 北京时间，分支 `dengmawei/m3-c81-shared-ingress`。干净的远端同版 `b5349b38208c8ded363e1126495bb21b710f8c5f` 以 `--no-ff` 合入 main 的 `7b6dc061432ad235b2d6dd41af00d2dd9921a860`。候选 `198a15ac88176dcbef5d67b64f88af95d1eea41e`，树 `edb313ead97feb97884508dccaaecd48a352d8ea` 与预合树一致。以下各轮串行，计数有重叠。

| 验证 | 预期与实测 |
| --- | --- |
| C72、C74 | 双来源各 12 案例、278 行逐笔一致，Python 16 项通过，三组故意改错均检出。Java 直接比对两分钟四点同报及 v2 迟到向量，120 秒内 48 报加边界 2 报共 50 次独立触发。及时与完整分支分别接纳 3、4 条，窗口向量独立复算 26、28 ℃ |
| 15:25:13 共享入口 | 28 项通过。SharedIngressIT 双集群 5 条唯一来源、15 条逻辑输入、11 个唯一效果，入口及慢目标丢确认后均查到 COMMITTED。BranchIngressIT 位置 0 两运行共读，早关记迟到、另一分支接纳。位置 1 过滤，位置 2 解析失败，换代恢复停在 2。计算停止后备份独立提交到 3，三条原文字节一致，摘要与[原分支对账](branch-ingress.txt)一致 |
| 15:26:40 事务与交付 | 60 项通过，含 KafkaBatchLogIT 2 项和 HttpDeliveryIT 4 项。STANDARD 与 REUSE_CANONICAL 的 read_committed 三笔摘要逐一相同，旧写者未混入，代次 5 均恢复到 seq=3、next=24。回环 HTTP A、B 各 4 次 PUT，分别 4、3 个预期效果。B 慢响应后查原尝试，503 和 404 不触发盲重发，另一次写前中断取得未生效证明后按原效果重试 |
| 15:32:14 全量 verify | 23 个模块通过，Surefire 与 Failsafe 汇总 1059 项，含 control-service 184、worker-service 125、build-verification 58+7。三轮 Maven 均为 0 失败、0 错误、0 跳过 |

### 本轮来源、分发与独立备份

```text
source=kafka.IHbJ46A5RSmrb5IsFw4kRA.4WHX4rlGSVisRtCYGKKKEw partition=0 appendMillis=[1798356305719, 1798356305748, 1798356305763]
offset=0 subscribers=2 dispatches=2 fastLate=true fullLate=false points=[Identity[value=inlet], Identity[value=outlet]] receipt=1798356305719
primaryNext=2 peerNext=1 fetched=3 filteredOffset=1 filteredDispatches=0 rejectedOffset=2
backupNext=3
backupOffset=0 matched=sha256:e45af22bd6c0a55134d38f1ffc6e7cb4271a8a40711c7a4cc1ed4f55594da11a
backupOffset=1 matched=sha256:dc6f0895f3d08532ffd231d81cb171bb7e35691501860a2bcb5ba8af5abbf62a
backupOffset=2 matched=sha256:44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a
recoveredNext=2 W=10 cutoff=10
```

### 复跑范围

在该候选使用 Windows 11、Temurin 17.0.19、Maven 3.9.10、Python 3.11.9。按[事务协议](../commit-latency/protocol.md#复跑)设置 MAVEN_OPTS、JAVA_TOOL_OPTIONS，用 broker.xml 将 Kafka 4.1.2 和 slf4j-jdk14 1.7.36 准备到本工作区 `platform/target/joint-198a15a/kafka-libs`，将 GEWU_JOURNAL_KAFKA_LIBS 指向该目录。使用独占临时卷和随机回环端口。

1. 按[入口复跑步骤](branch-verification.md#复跑)运行 v2 Python 两条命令与入口 8 类专项，复用上述 Kafka 依赖。
2. 按事务协议运行含 HttpDeliveryIT、KafkaBatchLogIT 的 11 类专项。核对 `worker-service/target` 中两份 journal 日志及 `http-isolation/peer-*.json`。
3. 清除本次进程的 GEWU_JOURNAL_KAFKA_LIBS，在 platform 执行 `mvn.cmd -o -B -ntp verify`。

真实验证范围包括本机 Kafka 来源、事务日志、组位点及回环 HTTP。归档存储为内存替身，未接 ClickHouse、真实宿主授权、外部首收与进度证明或生产目标。未重跑独占性能轮，未验证主线合入后的版本。
