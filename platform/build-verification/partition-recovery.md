# 分区中断与交付查证 · C06

[分区恢复与可靠提交契约](../docs/partition-commit.md)和[业务结果、交付与回执契约](../docs/result-delivery.md)共用[机组实时均温样本](README.md)。[固定 JSON](src/test/resources/partition-recovery/v1/lost-second.json)给出位置 102 的帧、完整引用、派生身份、原尝试及目标回执，适合双方独立比对。

## 故障处置表

| 故障或观察 | 查证人及依据 | 此时停止什么 | 恢复条件和动作 |
| --- | --- | --- | --- |
| 提交中断，响应未知 | Worker 交原帧引用，控制服务查提交记录及在途请求 | 暂停本阶段受影响分区，保留原输入，不派发候选输出 | 未决只查证。无记录但不能排除迟到提交时仍未决 |
| 明确未提交 | 控制服务核实许可、前驱和原请求已终止，Worker 核实输入与前驱状态 | 不允许旧许可、当前最新值或新输入替代 | 四项都成立才按原输入重做，追加时再次核权 |
| 接管后旧持有者迟到 | 控制服务在写边界核对分区、ownerEpoch 和 permitId | 拒绝旧提交和派发，即使前驱未变 | 新持有者继承已查实的前缀和原交付责任 |
| 已提交，Redis 落后 | 控制服务给出原帧确认，Worker 对照检查点、应用序号、前驱和摘要 | 暂停依赖旧投影的新计算，禁止再次执行业务回调 | 按序补齐原增量，状态和已应用边界一起推进，追平后再读 |
| 快照失配、增量缺失或有间断 | 控制服务按原清单寻找可验证材料 | 停在最后可证明边界。起始快照也不可证则不能启动 | 取回同版本原材料或从更早的完整检查点连续重建，禁止越过缺口 |
| 目标已写入但响应丢失，查询暂不可用 | 输出适配器查询原绑定的 effectId，控制服务保留 UNKNOWN 与尝试号 | 不盲发，不放行该目标有序后继，不阻塞独立目标 | 查询命中后核对内容，只补回执，不回滚计算 |
| 当前尝试确定未生效 | 输出适配器排除迟到写入，控制服务比对尝试号 | 不接受旧尝试的否定结论 | 原责任转待发，获准后沿用 effectId 和内容，分配新尝试 |
| 同身份异内容或回执错配 | 目标比对原登记，控制服务核实绑定、身份、摘要及回执 | 报冲突，保留原记录并暂停该责任 | 人工核对，恢复时沿用已验证证明。禁止覆盖、换身份或重算 |

## 复跑与测试结果

在仓库根目录使用 JDK 17、Maven 3.9.x 执行。无需启动服务或访问外部存储。

```powershell
mvn -f platform/pom.xml -pl build-verification -am test '-Dtest=PartitionCommitContractTest,ResultDeliveryContractTest,GroupTemperatureReferenceTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```

上游模块没有这些定向测试，故只在定向命令中允许上游无匹配项。须核对以下三个测试类均已执行，报告在 `platform/build-verification/target/surefire-reports`。全量入口为 `mvn -f platform/pom.xml verify`。

2026-12-19 在 Windows 11、Temurin 17.0.19、Maven 3.9.10 本地定向执行 18 项，失败、错误、跳过均为 0。随后全量 `verify` 的 18 个模块均构建成功。Surefire 和 Failsafe 共 132 份测试报告，合计 617 项，失败、错误、跳过均为 0，已包含下列 18 项。

| 可执行样例 | 通过数 | 覆盖的正反判定 |
| --- | ---: | --- |
| [GroupTemperatureReferenceTest](src/test/java/io/gewu/platform/verification/GroupTemperatureReferenceTest.java) | 5 | 独立复算七分支 35 步，检查误选字段、错算、多发、漏发 |
| [PartitionCommitContractTest](src/test/java/io/gewu/platform/verification/PartitionCommitContractTest.java) | 6 | 生产候选与控制查证、原输入重做限制、旧许可拒绝、阶段及分区隔离、错误前驱和重复责任、按序恢复与缺口 |
| [ResultDeliveryContractTest](src/test/java/io/gewu/platform/verification/ResultDeliveryContractTest.java) | 7 | 固定 JSON 对照、两次独立丢回执、确定未生效重试、同值新采样、内容冲突、双目标与接管 |

[样例生产器](src/test/java/io/gewu/platform/verification/RecoverySamples.java)读取原始报文和场景，用独立复算生成输入与均温结果。两条丢回执分支均从空目标独立开始。测试同时核对实际命中位置、发送次数、生效记录和确认次序。

| 分支 | 写入后丢响应 | 查询恢复前 | 查询恢复后 | A 的发送 / 生效 / 确认 |
| --- | --- | --- | --- | --- |
| lostSecond | 第 2 次，102 的 30 ℃ | 原尝试 UNKNOWN，拒绝再发 | 只补第 2 次确认，再处理 103 | 3 / 3 / 3，依次 25、30、35 ℃ |
| lostThird | 第 3 次，103 的 35 ℃ | 原尝试 UNKNOWN，拒绝再发 | 只补第 3 次确认 | 3 / 3 / 3，依次 25、30、35 ℃ |

这里的 RETRY 步用于恢复原交付。已生效时只查证，另有确定未生效才再次发送的独立用例。以上结果来自 Java 契约和内存目标，模拟偏移与 Redis 应用边界不代表真实持久化。真实引擎中断、跨进程接管、基础设施故障及正式版本切换留待 M1 验证。
