# Worker 多目标 HTTP 交付与查证

[任务 #69](https://github.com/dengmawei/multimodal-rule-engine/issues/69) · [交付身份](../../result-delivery.md) · [分区日志](../../partition-journal/worker/README.md) · [F5 联验入口](../../../workbench-ui/tests/acceptance/proxy-review/README.md)

## 可选的批量交付

已核验批量写入、原单笔写入和按原尝试查证能力的目标，可在宿主装配 `HttpTarget` 时将最后一个参数 `batched` 设为 true。旧构造器仍使用单笔协议。批量端点的身份摘要包含 `sample-http-batch-v1`，不能在已经固定了旧绑定的同一日志内直接切换。新建或迁移运行前须先清偿原端点的责任，再为新会话冻结目标。只写端点不支持批量模式。

宿主按目标分别驱动 `HttpDelivery.pollBatch(target, limit)`，每端一轮在途，limit 为 1 至 100。计算提交后即可调度下一批。每轮每个组只取队首，预留用一个 Kafka 事务提交，回执用另一个事务逐项结算，日志仍是逐条 v1 记录。空闲或已有任务时返回单元素 IDLE 或 BUSY。旧端点每轮最多一笔。单目标均温宿主也可调用 `TemperatureWorker.deliverBatch(limit)`。调用方保持各端轮询独立，遇到未知按原策略退避查证，停机先停止领取再等待在途任务。各端分别计量未结笔数和字节，任何必需端额度不足会对新计算批施加背压。

- 新写入按每个请求最多 50 笔、每轮最多两个请求并行发送。同轮原文字节合计至多 512 KiB，超过该值的单笔走原 PUT。预留提交后才发请求，HTTP 等待期间释放分区锁。
- `POST /effect-batches` 使用原 Bearer 和 `X-Gewu-Target-Id` 请求头。JSON 数组每项含 `effectId`、`attemptId`、`payloadDigest`、`payload` 四个字符串，payload 是原始字节的标准 Base64。目标按效果身份去重，验证原文摘要，保留尝试身份，并与单笔接口共享账本。
- HTTP 200 或 201 的 JSON 对象按 effectId 索引。每个值是原四字段证明，包含 targetId、effectId、payloadDigest 和 receiptId。每个响应的体积上限为请求笔数乘 8192 字节。回包顺序不影响核对。缺项或无法解析时保留未知，身份不符的项暂停，已证实的项可以单独结算。批量写入在 Worker 的操作记录中仍用 PUT 表示写入。
- 超时或换权后，未知项逐笔调用原 `GET /effects/{effectId}`，不再发布原正文。只有 FENCED_LOOKUP 提供与原尝试完全匹配且能拒绝迟到写入的否定证明，才按预算允许下一次尝试。

## 可选的连续轮与日志块

原 `pollBatch` 每次一轮。宿主可调用 `pollRounds(target, limit, rounds)`，上限为 8 轮，返回各轮逐笔状态和本机单调时钟结算时刻。同一目标在整次调用中只占一个槽位。只有完整一轮覆盖全部键、每笔证明有效、每键都有可预留的下一笔且未超正文限额时，才把前轮结算与后轮预留按序写入同一事务。分区锁内复核权限，提交成功才允许锁外发送下一轮。缺项、超时、新键加入或查证都会结束连续推进。宿主应为整次调用预留等待时间，不能因调用超时重新投递。

组合事务决定不明时停用会话，后继按实际提交前缀恢复。若事务已经提交，前轮已确认，下一轮仍为 UNKNOWN，即使尚未来得及发送，也只允许查证原尝试。单键、未知项与绑定能力仍按原规则处理。各目标独立推进。

默认 `KafkaBatchLog.open` 仍逐事件写 v1。全部接管方升级后，宿主可在新增重载末尾显式传入 `DeliveryEncoding.BLOCK`。同轮多事件共享许可、计算头和绑定，物理记录为 `worker-delivery-block-v1` 数组，单事件与计算记录保持原编码。读路径支持混合前缀，逐块核对规范字节，再按序恢复逐笔事件。启用后可切回逐事件写入，含块的历史仍须使用新版读取，禁止直接回退旧二进制、清空日志或修改已冻结的 HTTP 绑定。[容量与恢复复测](../../temperature-capacity/pipeline/README.md)

## F5 后端实测

2026-12-23，北京时间。基线 `d2c4ade`，受测代码和夹具 [73cb311](https://github.com/dengmawei/multimodal-rule-engine/commit/73cb3110f8137c1c59cae98faa089804cbcc7dae)。Windows 11 x64、Temurin 17.0.19、Maven 3.9.10，独占回环 Kafka 4.1.2 单节点。两个 [HTTP 对端](../../../worker-service/src/test/java/io/gewu/platform/worker/commit/ReceiptPeer.java) 在测试 JVM 内使用不同端口、凭据、线程池、请求日志和效果表。真实请求经过回环 TCP。Kafka 事务、换代和回放实际执行。控制许可、计算结果和错误时机由夹具提供，目标账本只在本轮内存中保留。

[联验](../../../worker-service/src/test/java/io/gewu/platform/worker/commit/HttpDeliveryIT.java)先固定 G1 的四笔正文 `25,30,35,40`，阶段位置 20～23。25、30、40 同时发 A、B，35 只发 A。独立预期是 A 的 4 笔与 B 的 3 笔分别按序生效。B 首次写入 25 后挂起响应超过 4 秒，30 的第一次 PUT 则在落地前返回 503。后者只有取得排除迟到写入的证明后，才能另行预留。

| 对照 | PUT | GET | 目标效果 | Worker 已确认 | 末尾未结 |
| --- | ---: | ---: | --- | ---: | ---: |
| [A 请求与收据](peer-A.json) | 4 | 0 | 25、30、35、40 | 4 | 0 |
| [B 请求与收据](peer-B.json) | 4 | 4 | 25、30、40 | 3 | 0 |

实测与预期一致。按 [Worker 逐轮结果](rounds.json) 的 `attempt.effectId`、`attemptNo` 和 [身份规则](../../result-delivery.md) 关联对端 `requests[].attemptId`，再核对 `effects` 中的原文、目标、摘要、实际写入尝试和回执编号。全部目标效果都与第三代重新回放后的确认逐笔相符。B 的额外一次 PUT 未产生效果。未把 8 次 PUT 计作 8 次成功。

| [积压曲线](backlog.json)采样点 | A 未结 | B 未结 | B 生效 / 确认 | 观测 |
| --- | ---: | ---: | ---: | --- |
| 两笔提交 | 2 | 2 | 0 / 0 | A 限 3 笔，B 限 2 笔，各限 1024 字节 |
| B 等待响应 | 1 | 2 | 1 / 0 | B 再轮询返回 BUSY，A 已收到第一份证明 |
| B 超时 | 2 | 2 | 1 / 0 | 同时含位置 22、23 的新批被拒，头和 A 队列未动。重新分批只提交位置 22 |
| B 查证 503 | 0 | 2 | 1 / 0 | A 已确认前三笔，B 没有越过 25 |
| 第二代查证 404 | 0 | 2 | 1 / 0 | 原尝试仍未决，重开没有补发 |
| B 查证命中 | 0 | 1 | 1 / 1 | 同一效果一次 PUT 和三次 GET 均携带原尝试 ID。释放额度后提交位置 23 |
| B 确定 30 未生效 | 0 | 2 | 1 / 1 | A 完成第四笔。B 对端已封存 30 的第一次尝试 |
| 排空后第三代回放 | 0 | 0 | 3 / 3 | 30 第二次尝试成功后才发 40。计算头仍为 3，下一位置 24 |

## 宿主接口与前端交接

1. 宿主接管同一分区后，在调度准入前为 [PartitionJournal](../../../worker-service/src/main/java/io/gewu/platform/worker/commit/PartitionJournal.java) 装配一次 [HttpDelivery](../../../worker-service/src/main/java/io/gewu/platform/worker/commit/HttpDelivery.java)。每个目标提供一份当前计划的冻结绑定、条数与原文字节限额。受信任授权接口按空间、运行、许可、绑定版本、端点摘要和已验证能力复核。外部地址只允许 HTTPS 或本机测试用的 127.0.0.1 HTTP，凭据由宿主注入。没有新增服务配置、默认地址或后台定时任务。
2. 按目标分别调用 `poll(targetId)`，宿主管理周期和退避。每目标最多一个在途任务，按业务键轮转，同目标同键只处理最早未结责任。外部等待释放分区锁。每次 PUT 前，预留在原 Kafka 分区持久化为 UNKNOWN，端点指纹、查证能力和尝试上限随原绑定固定。授权失效时拒绝请求或回写。日志决定不明时停用会话，换代回放，禁止按客户端异常自行补发。
3. 额度按整批检查。超出剩余额度返回 `DELIVERY_FULL` 和目标 ID。[调度器](../../../worker-service/src/main/java/io/gewu/platform/worker/host/PartitionScheduler.java) 保持队首输入并进入 THROTTLED，新增准入返回 FULL。宿主在确认释放额度后或定期复查时调用 `resumeDelivery(permit)`。单批自身超出上限报 `DELIVERY_BATCH_TOO_LARGE`，需调整合批或额度。不能跨过被阻塞的分区输入，也不能删去已冻结的 B 责任。
4. `status(effectId)` 返回原责任、进度和暂停原因。按 [诊断样本](rounds.json) 区分 PUT、GET、BUSY 和 IDLE。IDLE 表示没有可执行的键头，仍可能有待人工核实项。`backlog(targetId)` 返回未结笔数及字节、UNKNOWN、暂停数、累计预留和确认数。暂停和 UNKNOWN 可重叠，不能相加。保留本轮 [积压样本](backlog.json) 给 FE13 对照，`elapsedMs` 从夹具创建时开始。页面不提供重发。FE09 仍按[输出映射和发布策略](../../output-canvas/README.md)产生责任，等待周期、计算积压和已提交未确认责任分别展示。
5. 关闭时先停止领取，等待 `awaitTermination`，再关闭日志。旧日志没有 `delivery` 字段，规范字节保持不变。启用前升级该日志全部读写方，旧严格解码器无法读取新增记录。恢复沿用原分区有界运行和完整前缀保留约束。

### 外部协议与错误处理

[HttpTarget](../../../worker-service/src/main/java/io/gewu/platform/worker/delivery/HttpTarget.java) 沿用 `/effects/{effectId}`。PUT 原文、GET 查询均携带 `X-Gewu-Target-Id`、`X-Gewu-Effect-Digest` 和 `X-Gewu-Attempt-Id`。成功证明必须为 JSON，包含 targetId、effectId、payloadDigest、receiptId。超时、404、503、超限或格式异常都保留 UNKNOWN。409 或证明身份矛盾暂停为 CONFLICT，明确的写入拒绝暂停为 REJECTED。

| 已验证能力 | 未决后的动作 |
| --- | --- |
| WRITE_ONLY | 不请求，NO_LOOKUP 等待人工核对 |
| LOOKUP | 只 GET 查原效果。普通未命中和未获准的否定证明不允许重发 |
| FENCED_LOOKUP | 仅 GET 返回 200 且 targetId、effectId、payloadDigest、attemptId 全匹配、finding 为 NOT_APPLIED，且连接器保证已原子排除迟到生效时，原责任才回到 PENDING。预算含首次，耗尽则 EXHAUSTED |

[失败路径测试](../../../worker-service/src/test/java/io/gewu/platform/worker/commit/HttpDeliveryTest.java)另用内存日志和真实本机 HTTP 验证跨键隔离、撤权、错目标、换址或能力升级、过期否定、预算、丢响应、超限响应、预留及确认决定后失联、字节限额与调度恢复。

## 复跑与范围

全量 Maven verify 共 23 个模块、895 项测试，专项复测 27 项，两轮均无失败、错误或跳过。专项包含 25 项重复覆盖和 2 项显式 Kafka 联验。Python 3.11.9 独立复核 A 的 4 次请求和 B 的 8 次请求，分别对应 4 和 3 笔已确认效果。

只复核归档时可在仓库根目录用 Python 3.10 及以上执行 `python -B platform/docs/http-delivery/worker/verify_receipts.py`。[独立脚本](verify_receipts.py) 从固定样本重算触发、结果、效果与尝试 ID，逐轮核对请求、正文摘要、回执和积压。该步骤不访问 Kafka 或目标。

在仓库根目录按[分区联验准备步骤](../../partition-journal/worker/README.md#复跑)创建独立 Kafka 4.1.2 libs，设置 `GEWU_JOURNAL_KAFKA_LIBS`。使用本机已有 Maven 缓存执行下列命令，分别核对[构建与测试摘录](build-summary.txt)。联验生成的 JSON 位于 `platform/worker-service/target/http-isolation`。端口、集群、主题和耗时每次不同。连接失败或缺失对端收据均不能判通过。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn -B -o -ntp -f platform/pom.xml -pl worker-service -am test '-Dtest=HttpDeliveryTest,HttpDeliveryIT,PartitionJournalTest,PartitionSchedulerTest,KafkaBatchLogIT' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn -B -ntp -o -f platform/pom.xml verify
```

影响范围为 Worker 批日志、交付适配器和分区调度。沿用原有控制服务单帧协议和公共 SDK。F5 这里只覆盖 Worker 与受控对端，未验证生产授权装配、跨机 TLS、第三方持久化、长时压力、浏览器、代理或四场景联合验收。后续由 C67 在实际宿主和资源额度下复测，FE09、FE13 联调时核对实际服务修订与页面，不能将这些 JSON 当作页面实测。
