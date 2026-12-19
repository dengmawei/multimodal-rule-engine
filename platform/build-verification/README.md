# G1 机组实时均温 · v1

[逐步预期表](src/test/resources/group-temperature/v1/expected.csv) 记录 7 个独立分支共 35 步。温度单位为 ℃，年龄单位为毫秒。每行最后一列只列本步新增的目标效果，`-` 表示无新增，`A=35|B=35` 表示 A、B 各生效一次。

[旧版一分钟窗口复测](legacy-window/README.md)列出单分区、单 Worker 的小样本与万设备分段计时、积压、原始记录和复跑命令。G1 实时均温沿用本页预期，独立对账。

[分区恢复与交付查证](partition-recovery.md)复用这些样本，提供两份契约、故障处置表、生产消费双方样例和复跑结果。

[四节点执行计划与准入](../docs/group-temperature-plan.md)列出三类端口事件、八种发布与启动判定、固定计划和真实发布计划的比对命令，以及当前协议缺口。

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

## 原始 JSON 回放与独立对账

在仓库根目录执行。常规测试使用合成位点、两个独立的本机 HTTP 进程和临时持久目录，无需 Kafka。它会重跑七个分支，并检查旧入口、重启、幂等、内容冲突、误选 `nde` 得 41.5、漏发、多发、乱序、故障未命中和目标离线。

```powershell
mvn -f platform/pom.xml -pl build-verification -am test '-Dtest=GroupTemperature*Test' '-Dsurefire.failIfNoSpecifiedTests=false'
```

### 用本机 Kafka 复跑七个分支

使用已授权、支持 topic ID 的隔离 Kafka，允许创建主题。将示例端口改为实际值。每个分支新建一个 `gewu-run-<UUID>` 主题，另建一个主题检验完全相同的报文。默认保留主题供后续读取，按本机试验环境的保留策略回收。每次使用新目录，`group.run` 相对 `platform/build-verification`，也可用绝对路径。目录父级须存在。

```powershell
$tool = @('-f','platform/pom.xml','-pl','build-verification','-am','test',
  '-Dtest=GroupTemperatureToolIT','-Dsurefire.failIfNoSpecifiedTests=false')
$source = @('-Dgroup.broker=127.0.0.1:9092','-Dgroup.partition=1','-Dgroup.rate=10')
mvn @tool @source '-Dgroup.command=exercise' '-Dgroup.run=target/group-temperature-evidence'
```

`group.broker` 必填，只支持 IPv4 回环地址。`group.partition` 选择 0（默认）或 1，同一分支保持单分区到达顺序。`group.rate` 为每秒发送上限，默认 10，取正整数。逐笔等待 broker 确认，实际速率受确认和回读耗时影响。事件时间来自原始报文，与墙钟发送间距无关。

- `positions.jsonl` 按到达顺序记录别名、动作、集群、主题名、主题实例、分区、offset 和发送确认时间（Unix 毫秒）。`SEND` 只发送原行 UTF-8 字节，无换行、信封或别名。`REREAD` 由旁路消费者定位原 offset 读回，保留原确认时间，不修改平台消费组。所有新消息也逐条读回核对。根目录 `identical-payload.jsonl` 单独证明 103 重读沿用原位置，原字节再次生产（`RESEND`）取得新 offset。
- `expected.json` 由冻结的 CSV 和真实位点生成。`exercise` 使用 01a 独立复算值发送 HTTP 请求。对账重新读取 CSV，不信任发送方的结果或导出的预期文件。
- 每个分支的 `A/`、`B/` 拥有独立进程、端口、令牌和 `effect-target-store/`。其中 `put-requests.log` 记录效果与尝试 ID，`applied.log` 按生效顺序记录身份，`*.effect` 保存原内容。`lost-receipt` 记录落盘后断开连接的身份，`blocked.log` 和 `lookup-requests.log` 记录禁查和查询。无对应事件时可无日志。旧构造入口继续使用第一次 502、挂起回执或不可查且追加写入的既有配置。
- `blocked-report.json` 保留故障期间的失败快照。A 重启仍禁查，恢复后按原 ID 查询，B 独立可查。`report.json` 按目标列出尝试数、实际生效数、未决数、每笔的预期与实际身份、内容、顺序、查证状态和首次差异。未决按已有尝试但未获有效证明的身份计数，未尝试的漏发另报 `MISSING`。同身份同内容的重试只增加尝试数，异内容返回 409 并记冲突。故障未命中、未观察到原身份禁查、端点不可达、未决或差异均不能验收。

### 单独发报、运行目标和查证

两个终端都在仓库根目录设置上面的 `$tool` 和 `$source`。以下命令用新目录，`group.branch` 取表中任一分支，默认 `normal`。

```powershell
$run = '-Dgroup.run=target/external-second'
mvn @tool @source $run '-Dgroup.command=send' '-Dgroup.branch=lostSecond'
mvn @tool $run '-Dgroup.command=targets'
```

`targets` 前台运行直至收到停止标记。出现 `ready` 后，外部发送方从各目标目录的 `effect-target-private.properties` 读取本机端口、目标 ID 和临时令牌。端点为 `http://127.0.0.1:<port>/effects/<id>`。PUT、GET 均带 `Authorization: Bearer <token>` 和 `X-Gewu-Target-Id`。PUT 另带每次独立的 `X-Gewu-Attempt-Id`（小写字母、数字或连字符）和 `X-Gewu-Effect-Digest`（`sha256:` 加请求体摘要的小写十六进制）。私有文件不要提交或分享，正常停止后自动清除。

工具约定的业务 ID 为 `effect-` 加 `G1\n目标ID\n集群ID\n主题实例ID\n分区\noffset` 的 UTF-8 SHA-256 小写十六进制，各项以一个 LF 分隔，末尾无换行。请求体按 UTF-8 字节比较，例如 `{"groupId":"G1","version":"V3","celsius":30}`。丢回执按 A 的实际首次生效序号触发，重试不占用序号。先观察原身份 GET 返回 503，在第二终端恢复查询，再由发送方查证原 ID 并完成后续交付。待停止写入后运行对账。

```powershell
$run = '-Dgroup.run=target/external-second'
mvn @tool $run '-Dgroup.command=resume'  # 仅故障分支命中并观察到禁查后执行
mvn @tool $run '-Dgroup.command=check'
New-Item -ItemType File -Path platform/build-verification/target/external-second/stop
```

`TOOL_OFFLINE` 和 `TOOL_KAFKA` 仅验证独立工具。`EXTERNAL` 记录外部发送方对应的目标证据，查证成功只能证明目标状态。正式联验仍须单独记录引擎输出、原记录重试、发送方确认状态和版本切换，不能从旁路重读或工具模拟推断。
