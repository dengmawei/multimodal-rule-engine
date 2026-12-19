# G1 机组实时均温 · v1

[逐步预期表](src/test/resources/group-temperature/v1/expected.csv) 记录 7 个独立分支共 35 步。温度单位为 ℃，年龄单位为毫秒。每行最后一列只列本步新增的目标效果，`-` 表示无新增，`A=35|B=35` 表示 A、B 各生效一次。

## 复跑

在仓库根目录使用 JDK 17 和 Maven 3.9.x 执行以下命令。无需启动服务或连接中间件。

```powershell
mvn -f platform/pom.xml -pl build-verification -am test '-Dtest=GroupTemperatureReferenceTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```

上游依赖模块没有同名测试，因此只在定向运行时允许它们无匹配项。检查输出中的 `GroupTemperatureReferenceTest` 已执行 5 项、失败和跳过均为 0。常规 `mvn -f platform/pom.xml verify` 也会执行这组测试。

[复算逻辑](src/test/java/io/gewu/platform/verification/GroupTemperatureReference.java) 只使用 JDK。[JUnit 入口](src/test/java/io/gewu/platform/verification/GroupTemperatureReferenceTest.java) 加载以下输入，将复算表写到 `platform/build-verification/target/group-temperature-v1-actual.csv`，再逐行比对独立保存的预期表。复算不调用算子或引擎，也不会重写预期。

- [原始报文](src/test/resources/group-temperature/v1/readings.jsonl) 每行一条。位置 100 的毫秒时间戳为相对零点。
- [资产快照](src/test/resources/group-temperature/v1/assets.json) 将 P101、P102 分别绑定到 D1、D2 的 `properties.de`。误用 `nde` 时首个均值为 (41 + 42) / 2 = 41.5，校验会失败。
- [场景](src/test/resources/group-temperature/v1/scenarios.json) 的 `positionByLine` 与报文逐行对应。每个分支从空状态按 `arrivals` 顺序读取，位置别名只在分支内标识原记录。

## 手工核对

每次新采样先覆盖对应泵的读数，再用本条时间戳减去各泵最近读数的时间戳。缺泵（`MISSING`）或任一年龄不满足 `0 ≤ age < 15000`（`EXPIRED`）时等待。全员有效时取两台泵最近读数的算术平均值。

| 分支 | 关键步骤 | A 依次生效（℃） | B 生效（℃） |
| --- | --- | --- | --- |
| normal | 100 等待。101、102、103 分别用 10、20、30 与 40 求均值 | 25、30、35 | — |
| replay | 重读 103（`REPLAY`）无新增。第 10 秒的 104 同值但位置新 | 25、30、35、35 | — |
| beforeExpiry | 105 到达时 D2 年龄为 14999，(32 + 40) / 2 = 36 | 25、30、35、36 | — |
| expiryRefill | 106 到达时 D2 年龄为 15000，保留 D1 的 32。第 16 秒 107 补齐，(32 + 42) / 2 = 37 | 25、30、35、37 | — |
| lostSecond | 第 2 次交付（102）丢回执，重试无新增，再处理 103 | 25、30、35 | — |
| lostThird | 第 3 次交付（103）丢回执，重试无新增 | 25、30、35 | — |
| addB | 102 各阶段完成后 V3 切到 V4，沿用两泵状态，B 从 103 开始接收 | 25、30、35 | 35 |

`loseAckOnDelivery` 从首次产生均温的交付开始计数。样本假定目标已生效（`ACK_LOST`），随即按相同目标和位置重试（`RETRY`）。`activateV4After` 约定切换边界。这里仅验证样本预期，真实交付恢复和运行时版本切换需另行验证。

## 测点契约验证

[数据流与单值测点](../docs/data-stream-contract.md)和[资产绑定快照](../docs/asset-binding-snapshot.md)共用上面的 G1 输入，独立复算逻辑保持不变。[契约样例目录](src/test/resources/point-contracts/v1)包含流声明、展开后的读数、两个版本的快照及拒绝用例。

- [生产方测试](src/test/java/io/gewu/platform/verification/PointContractProducerTest.java) 从原始报文和资产清单生成 JSON，逐项比对样例，并区分重读、同值新采样和来源实例变更。
- [消费方测试](src/test/java/io/gewu/platform/verification/PointContractConsumerTest.java) 直接读取样例，核对两条绑定路径、非驱动端过滤、越权拒绝、冲突定位和历史版本。旧版与新版的预期引用独立保存。

在仓库根目录复跑双方测试和原有复算测试。

```powershell
mvn -f platform/pom.xml -pl build-verification -am test '-Dtest=PointContractProducerTest,PointContractConsumerTest,GroupTemperatureReferenceTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```

定向运行应执行生产方 4 项、消费方 7 项和复算 5 项，失败、错误、跳过均为 0。全量 `mvn -f platform/pom.xml verify` 也包含这些测试。
