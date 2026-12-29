# 窗口接管 HTTP 400 回归

原运行 `run-d309aaf8-c55d-4c4c-b681-fa28388b2a83` 的 prepare 已取得 source、window、equal 三个 p0，随后首次 /channel 返回 `400 WORKER_REQUEST_INVALID`。只读核对主工位留存的失败记录，两个原件的 SHA-256 如下。未复制请求、凭据或日志正文。

| 原件 | SHA-256 |
| --- | --- |
| windowch2.log | 72d573494d62e979c093ac600198331fa5d41f8ad195c72bdae346b530e7c5cc |
| windowch2.err | 9faec0f2a0cc5cfe77574fb2dc0a99515613691716c7138e063bf790bca03a22 |

本工位从 `0b4049c` 快进到 `2cabda9`，再快进到主工位已补齐字段和脱敏日志的 `d247e991e43da810d8105081693fbf8ae3b4f2fb`。本次仅补测试与验证记录。

## 定位

原独占 Kafka 用例仅声明 de，并直接调用 RuntimeEventSession。新增 [httpDualPointContract](../../java/io/gewu/platform/worker/commit/EventGraphKafkaIT.java) 声明 de 和 nde 两个摄氏 FLOAT64 字段，资产只选 de。按主工位脚本的顺序写入前三报，核对 Kafka 偏移 0、1、2 后按两个成员签发截止，再写入第四报。每组使用独立主题、原点和会话资源。

在固定命令槽准备后，经 MockMvc 调用 PreparationController 的 `/internal/worker/event/reserve` 和 `/internal/worker/event/advance`。沿用 HttpWorkerPreparationClient 的 WorkerPreparationCodec.write(start) 和固定会话授权头。Start 使用预留回读的三分区原点、包格式、真实主题身份和受控许可。检查解析后对象与授权回调收到的整份派发一致，独立区分以下结果。

| 输入 | HTTP | 首个拒绝位置或结果 |
| --- | ---: | --- |
| 无固定会话头 | 403 | 尚未调用控制回调 |
| JSON 截断 | 400 | Jackson 解码失败，未核权 |
| nextOffset 等于起点 | 400 | Start 构造校验 INVALID_EVENT_CHANNEL，未核权 |
| 正确 Start，原报缺 nde | 400 | 已核权。SharedIngress.Read 调用 DataStreamJsonCodec.parse 抛 WireException，指针 /properties/nde。控制登记 0，三个计算日志独立回读均为空 |
| 正确 Start，原报补 nde=18.0 | 200 | 回执摘要匹配。nextOffset=4，阶段 6/6/2，14 次登记，late=1，唯一同窗均值 26 ℃ |

WireException 继承 IllegalArgumentException，现有异常映射统一返回 WORKER_REQUEST_INVALID。冻结流要求整报中包含两个字段。非驱动端也需要通过解析，但没有进入窗口均值。无需放宽 Worker 准入。原始 400 日志只记录外部错误，内部抛出位置由本轮对照实测。

## 验证边界和复跑

本机使用真实 Kafka、三个精确 ZIP 与 Worker 生产处理路径。包服务、授权、截止签发和当前分区权威由受控夹具提供，HTTP 边界为 MockMvc。四服务联验由主工位负责，本轮未启动四服务。沿用[窗口复测准备](README.md)，从 platform 目录执行下面的命令。[脱敏运行摘要](http-tests.txt)保留失败对照与通过结果。

```powershell
mvn.cmd -o -B -ntp -pl worker-service -am test '-Dtest=EventGraphKafkaIT#httpDualPointContract' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl worker-service -am test '-Dtest=EventGraphKafkaIT,EventSessionIT,SharedIngressTest,BranchTimelineTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 worker-service/src/test/scenarios/runtime-event/reconcile.py worker-service/target/event-proof/events.txt
```
