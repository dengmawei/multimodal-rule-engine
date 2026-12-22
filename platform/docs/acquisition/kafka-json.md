# Kafka JSON 取样与正式解析

[接口与授权](README.md) · [来源与重读](../source-catalog/README.md) · [F1 复跑与实测](kafka-json-verification.md)

## 选择声明

外部 Kafka 与平台入口使用同一套声明。先通过 `GET /source?topic=...` 核对服务端允许的主题和分区。把示例流的 `ref.sourceInstanceId` 换成该次登记的真实实例，空间取已授权范围。报文里的租户、来源、分区和位置不参与授权或定位。以下四份声明中的修订只用于区分样例，运行端根据冻结的正文解析。

| 流及样例 | 解析修订 | D001 在 1767225600000 毫秒的手算预期，单位 MPa |
| --- | --- | --- |
| [本地 v1](../../contract-json/src/test/resources/source-catalog/v1/local/) | 1 | inlet 0.40，outlet 1.10 |
| [外部 v1](../../contract-json/src/test/resources/source-catalog/v1/hybrid/) | 2 | 按声明顺序读取 p_in 0.50、p_out 1.38 |
| [单点 v2](../../contract-json/src/test/resources/source-catalog/v2/single/) | 3 | 报文点码 inlet，数值 0.40 |
| [多点 v2](../../contract-json/src/test/resources/source-catalog/v2/multi/) | 4 | 先写出口，仍按声明输出 inlet 0.50、outlet 1.38 |

每个目录的 `stream.json` 是声明，`message.json` 是 Kafka value。v1 顶层和类型规则保持[原约束](../data-stream-contract.md)。v2 顶层为对象，必填 `layout`，例如多点配置如下。

```json
{
  "devicePointer": "/header/device",
  "timestampPointer": "/header/time",
  "valuePointers": {"inlet": "/data/p_in", "outlet": "/data/p_out"}
}
```

- 路径采用 JSON Pointer，以斜杠开始，最多 32 层、512 个字符。键内的斜杠写作 `~1`，波浪号写作 `~0`。不能重复或互为祖先。只取指定叶值，不执行表达式。额外元数据不产生候选。
- 设备必须为合法 Identity，事件时间为 int64 范围内的 JSON 整数毫秒。每条报文描述一个设备和一个事件时间。单点声明固定一个点，另需 `pointCodePointer` 读取并精确核对点码。多点用 2～32 个固定点的取值路径，不传该项。变长点数组和同一单点流内动态切换点码不在此格式内。
- `valuePointers` 的键集须与 `fields[].pointCode` 一致。字段类型、单位、输出顺序和采样子项由 `fields` 确定。`fieldPath` 继续使用目录中的逻辑路径，原文位置用于取值和报错。v2 复用 v1 的严格类型，不推断数值字符串，不补时间、零值或上一条值。

## 预览、确认与恢复

下面从 `platform` 生成多点预览请求体。环境变量由调用方取自授权主题及 `GET /source` 回执。示例使用 plant-a 的第 0 分区，线上先核对空间和可读起点。切换单点时将目录改成 `single`。

```powershell
$stream = Get-Content -Raw -Encoding UTF8 contract-json/src/test/resources/source-catalog/v2/multi/stream.json | ConvertFrom-Json
$stream.ref.sourceInstanceId = $env:SOURCE_INSTANCE_ID
@{
  topic = $env:SOURCE_TOPIC
  stream = $stream
  partition = 0
  position = '0'
  limit = 4
} | ConvertTo-Json -Depth 10
```

1. 按[接入接口](README.md)调用 `POST /preview`。主体为 `topic, stream, partition, position, limit`，其中 position 是十进制字符串。预览按请求创建独立客户端，手动定位，只读已提交报文，无消费组、自动建主题或位点提交。预览需要资产库读取权限，未登记可试，已登记的同修订异文返回 409 `STREAM_REVISION_CONFLICT`。取样不写目录、快照或运行进度。
2. 检查每条的 `partition, position, rawJson, readings, pointer`。损坏 JSON 的指针为 `/`。两个 v2 的 `missing.json` 分别定位 `/value` 和 `/data/p_out`。错误记录读数为空，即使第一项已经有效也不能部分发布。无效 UTF-8、空值、越界或来源不可用属于整次读取失败。不能把错误或空批当成运行接收成功。
3. 从成功读数提取设备和测点候选。授权管理员核对原文后通过 `POST /registrations` 显式确认设备及完整字段到采集点 ID 的映射。业务绑定另行授权，冻结时按已登记来源、版本、设备、路径和采集点校验。未经确认的同码设备不能加入快照。登记提交结果未知时先查原版本，保持批次不变再试。
4. [预览](../../control-service/src/main/java/io/gewu/platform/control/application/AcquisitionService.java)、[正式 Worker](../../worker-service/src/main/java/io/gewu/platform/worker/ingress/PointRouter.java)、[运行会话](../../control-service/src/main/java/io/gewu/platform/control/application/PointSessions.java)和原文回放均调用 [DataStreamJsonCodec](../../contract-json/src/main/java/io/gewu/platform/json/DataStreamJsonCodec.java)。布局随声明入库并进入快照摘要。修改映射要升解析修订并重新确认、冻结，运行中不能替换。旧 v1 正文不新增字段，旧读取器不能使用 v2，先升级读端。
5. Worker 遇到坏记录关闭读取器，由宿主保留最后已接管位置，查证后按同一来源重开。不可自动跳过坏记录。集群或同名主题实例变化返回 `SOURCE_INSTANCE_CHANGED`，元数据无法查证也停止。重新核准来源、选新流修订、重新确认与冻结，并显式选定新起点。不得把旧位置、缓存或绑定带给新实例。
