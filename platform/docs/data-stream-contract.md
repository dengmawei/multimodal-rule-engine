# 数据流与单值测点契约 v1

[来源目录与 Kafka 原文接口](source-catalog/README.md)说明跨来源身份、本地文件、外部快照分页与重读验证。

[可配置 Kafka JSON](acquisition/kafka-json.md)在流声明 v2 中提供原文路径映射，继续输出本文的单值读数。下文的三字段限制只适用于 v1 报文。

[流声明](../build-verification/src/test/resources/point-contracts/v1/stream.json) · [原始报文](../build-verification/src/test/resources/group-temperature/v1/readings.jsonl) · [展开后的单值读数](../build-verification/src/test/resources/point-contracts/v1/readings.jsonl) · [拒绝样例](../build-verification/src/test/resources/point-contracts/v1/invalid-messages.json)

接入方持有来源实例和真实位点，控制方固定流声明及解析版本。设备只上报三个字段。下面是位置别名 100 的原文。

```json
{"deviceId":"D1","timestamp":1767225600000,"properties":{"de":10,"nde":41}}
```

## 字段与所有者

| 字段 | v1 约束 | 来源与含义 |
| --- | --- | --- |
| `formatVersion` | 整数 1 | 流声明的传输格式 |
| `ref.spaceId` | Identity | 平台授权空间，隔离来源及设备身份 |
| `ref.sourceInstanceId` | Identity | 接入方登记的物理来源实例。Kafka 应稳定映射集群和主题实例，重建同名主题必须换身份 |
| `ref.streamId`、`streamRevision`、`parserRevision` | Identity、Revision、Revision | 空间内的逻辑流、流声明修订及解析修订。变更字段、类型、单位或解析语义时冻结新版本 |
| `fields[]` | 非空有序列表 | 每项由 `fieldPath`、`pointCode`、`type`、`unit` 组成。路径与点码各自唯一 |
| `source.stream`、`partition`、`position` | 完整的流引用、非负 int32、非负 int64 | 单值读数继承同一条来源记录的元数据。位置由适配器提供，样例以分区 0 和 100～107 模拟，线上使用真实位置 |
| `deviceId` | Identity | 来源内设备标识，原样携带。业务点、泵和机组由[资产绑定快照](asset-binding-snapshot.md)解析 |
| `timestamp` → `timestampMillis` | 原始 JSON 整数 → int64 十进制字符串 | 设备事件时间，Unix 毫秒。禁止用处理时间补值或按时间合并 |
| `field` | 原样携带一项字段声明 | v1 支持 `properties.<直接子键>`，键由 1～128 个字母、数字、下划线及非首位短横线组成。点码由解析声明给出 |
| `value` | 与 `field.type` 完全匹配的 PublicValue | 一项一个值。示例中 `de` 为驱动端、`nde` 为非驱动端，均为有限 FLOAT64，单位 `℃` |

沿用[公共契约](public-contracts.md)的 Identity、Revision 及 int64 表示。类型和结果值沿用平台带标签的 JSON。原始属性按声明解码，FLOAT64、INT32 使用 JSON 数，INT64 使用规范十进制字符串，BOOLEAN 和 STRING 分别使用布尔值和字符串。单位必填且精确匹配，不做转换。设备无需附加质量码或资产身份。

## 采样身份与重读

[DataStreamJsonCodec](../contract-json/src/main/java/io/gewu/platform/json/DataStreamJsonCodec.java) 的 `parse(stream, partition, position, payload)` 依次展开所有声明项，未声明的属性不产生读数。顶层只允许上述三个字段。缺项、显式 null、类型不符、重复 JSON 键或尾随内容会拒绝整条报文。比如 `nde` 为字符串时返回 `WIRE_INVALID`，位置为 `/properties/nde`，不会先发出 `de`。

[DataStreamContract](../contracts/src/main/java/io/gewu/platform/contracts/DataStreamContract.java) 以结构化值比较身份，不拼接字符串。

- `RecordPosition = (StreamRef, partition, position)`，限定在冻结的流和解析版本下。
- `Reading.sampleId() = (RecordPosition, subItem)`。v1 每条报文的每个字段只有一次采样，直接使用 `field.fieldPath` 作子项。JSON 对象重排不改变身份。时间、值、投递次数、绑定修订均不参与。
- 同一身份下应有相同内容。遇到异内容应报告来源冲突，禁止覆盖旧值。识别重投所需的持久状态和保留周期由运行协议负责。设备重发为另一条来源记录时，当前报文没有额外的业务去重依据。

| 场景 | 结果 |
| --- | --- |
| 100 的 D1 与 101 的 D2 同毫秒上报 | 两个位置，驱动端分别为 10、40 ℃ |
| 100 的 `properties.de` 和 `properties.nde` | 同位置两个子项，值为 10、41 ℃。均可解析，规则只选前者 |
| 原 103 重读，104 又报 30 ℃ | 重读 103 保留原采样身份，104 产生新身份。相同内容发到新位置也产生新身份 |

消费方用 `readReading` 读取单值 JSON，再通过 `requireReading` 或快照的 `resolve` 核对冻结声明。来源、解析修订、路径、点码、类型和单位冲突均拒绝，校验先于规则选点。
