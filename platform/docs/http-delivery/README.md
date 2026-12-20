# 分区结果 HTTP 交付与丢回执查证

[工单 #22](https://github.com/dengmawei/multimodal-rule-engine/issues/22) · [交付契约](../result-delivery.md) · [分区提交与接管](../partition-journal/README.md) · [本次联验记录](partition-progress.json)

## C20 请求、查询与实效

2026-12-20 运行独立联验通过。另执行全量 Maven verify，20 个模块成功，729 项测试，失败、错误和跳过均为零。

本机独占 Kafka 4.1.2 保存计算和交付日志。独立 JVM 运行 [HTTP 测试目标 A](../../build-verification/src/test/java/io/gewu/platform/verification/ReceiptTargetProcess.java)，在第二个效果原子落地后关闭连接，暂时拒绝查询。来源位置 700～703 沿用分区样例映射，目标正文采用 Worker 实际冻结的 UTF-8 字节。

| 位置 | 目标 A 的观测 | 控制面进度 |
| --- | --- | --- |
| 700 | 缺少成员，无请求 | 已提交状态与位置 |
| 701 | 25 ℃ 生效一次，直接返回证明 | 已确认 |
| 702 | 30 ℃ 生效一次，原 PUT 无响应 | 保留第 1 次尝试，状态 UNKNOWN |
| 702 | GET 返回 503，独立控制 JVM 重读日志后 GET 再次返回 503 | 保持 UNKNOWN，703 仍待发送 |
| 702 | 恢复查询，同一 effectId 的第三次 GET 返回原回执 | ACKNOWLEDGED，尝试号仍为 1 |
| 703 | 35 ℃ 生效一次，直接返回证明 | 再次重开时队列为空，计算头仍为 4 |

30 ℃ 请求为 `PUT /effects/effect-84d6a9d5bb585f71f1944db65d6f6843cc4d607c19ed80453784a1f9006bf3cb`，正文为 `{"groupId":"G1","meanC":30.0}`。记录中的 `httpDelivery` 包含触发、输出、效果、尝试和回执身份，以及目标的 PUT、GET、查询受阻记录、生效顺序和原文。联验按请求日志和落地记录分别断言次数，避免目标去重掩盖重复发送。

## 宿主接入与恢复

- [PartitionCoordinator](../../control-service/src/main/java/io/gewu/platform/control/application/PartitionCoordinator.java) 在确认提交或完整回放后登记责任。控制宿主持有当前授权，按原冻结目标和版本创建 [HttpResultSink](../../control-service/src/main/java/io/gewu/platform/control/client/HttpResultSink.java)，调用 `deliverNext(grant, sink)` 处理一项。空结果表示该目标已无待办。宿主负责轮询节奏和授权，目标地址、凭据及超时由受信任的绑定提供。首次预留将端点指纹固定到该分区的绑定版本，凭据可轮换。换址须使用新绑定版本，旧责任保留原端点。
- [交付索引](../../control-service/src/main/java/io/gewu/platform/control/application/PartitionDelivery.java) 按目标 ID 排序，独立目标互不等待。预留、回执和暂停记录与授权及计算帧共用分区事务日志，不推进计算序号。预留提交后才允许一次 PUT。外部等待期间释放分区锁，写回时再核对许可、当前尝试、目标和摘要。日志写入结果不清时废弃会话，重开后通过 `delivery(effectId)` 查权威进度。
- 未决时只发 GET。超时、404、临时不可用和无法解析的证明均保留原责任。测试目标没有能排除迟到写入的否定证明，即使预留后尚未发出就中断，也不能自动补发。PUT 明确拒绝时标记 `REJECTED`，409 或回执身份、摘要矛盾时标记 `CONFLICT`。两种暂停都保留原尝试并等待人工核实，后续轮询不再请求目标。
- 新版日志读者兼容只有授权或计算帧的旧记录。旧版严格解码器不认识新增的 `delivery` 字段，部署时先升级该日志的全部读写方。继续遵循分区日志的有界运行和完整前缀保留要求。

## 复跑

按[分区联验说明](../partition-journal/README.md#适用范围与复跑)准备 JDK 17、Maven、Python 联调依赖和 Kafka libs。在仓库根目录执行以下命令。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
python -B platform/build-support/local-integration/partition_commit.py --kafka "$kafkaLibs" --http
mvn.cmd -B -ntp -f platform/pom.xml verify
```

`--http` 在原提交与接管测试后运行[交付联验](../../control-service/src/test/java/io/gewu/platform/control/persistence/HttpDeliveryCheck.java)。临时目录、凭据、端口和 Kafka 实例每轮新建，输出位于 `platform/control-service/target/partition-progress.json`。省略该参数保留原入口。全量 verify 运行离线测试，真实 Kafka 与回环 HTTP 需要单独执行上述脚本。此处验证 Java 宿主组件，未接入部署环境的调度、跨机代理或生产目标。
