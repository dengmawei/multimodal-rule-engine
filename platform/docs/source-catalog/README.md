# 来源目录与 Kafka 原文接口 v1

[F1 验收与复跑步骤](verification.md)

[公共契约](../../contracts/src/main/java/io/gewu/platform/contracts/SourceCatalog.java) · [JSON 编解码](../../contract-json/src/main/java/io/gewu/platform/json/SourceCatalogJsonCodec.java) · [本地样本](../../contract-json/src/test/resources/source-catalog/v1/local/) · [混合样本](../../contract-json/src/test/resources/source-catalog/v1/hybrid/) · [只读对端](../../build-support/local-integration/source_catalog_peer.py)

独立部署由本地管理员维护设备和测点目录。混合部署由外部平台维护该来源的目录，平台按授权单向拉取。两者都交付 `Page`，每行一个采集点。平台保留业务资产、模板、配对与启停决策，外部平台无权覆盖。以下数据均为合成样本。

## 身份与版本

| 结构化键 | 含义与变更条件 |
| --- | --- |
| `Source(spaceId, sourceInstanceId)` | 登记方核验物理来源。沿用 [Kafka 来源约定](../../control-service/src/main/java/io/gewu/platform/control/ingress/KafkaAcquisitionSource.java)，实例为 `kafka.<clusterId>.<topicId>`。同名主题重建或集群更换需新登记、新授权。地址、显示名、目录获取方式不参与身份 |
| `DeviceKey(source, deviceId)` | 设备 ID 在来源内唯一。名称可改，ID 不能复用给另一台设备 |
| `PointKey(device, pointCode)` | 点码在设备内唯一。跨来源、跨空间的同码点独立。读数按 `PointKey.of` 取键，`Snapshot.resolve` 还核对字段路径、类型及单位 |
| `(source, snapshotVersion)` | 来源方冻结一次目录，修订为规范非负十进制字符串，最多 128 位。内容或排序改变要升版。每次请求均核对当前授权，同版不得按用户动态过滤行 |
| `Offset(source, partition, position)` | 原始备份身份。分区是非负 int32，Kafka offset 是非负 int64 十进制字符串。原文、时间、重试次数、解析修订均不改变位置 |
| `SampleId(RecordPosition, fieldPath)` | 沿用[单值读数](../data-stream-contract.md)，除物理位置还包含逻辑流、流修订和解析修订。一个位置可有多个采样子项 |

空间、实例、设备 ID 和点码均为大小写敏感的 [Identity](../../contracts/src/main/java/io/gewu/platform/contracts/Identity.java)，不拆解或拼接业务键。设备同码且点码相同也要显式指定来源。Kafka 实例的组成段来自客户端元数据，目录和设备不自行指定授权范围。

| 模式 | 空间 | 来源实例 | 目录修订 | 流 / 解析修订 | 设备及测点 |
| --- | --- | --- | --- | --- | --- |
| 独立 | plant-a | `kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ` | 3 | pump-pressure 1 / 1 | D001、D002 各 2 点 |
| 混合 | plant-a | `kafka.gateway.BBBBBBBBBBBBBBBBBBBBBQ` | 7，空目录另用 8 | pump-pressure 1 / 2 | D001～D003 各 2 点 |
| 重建 | plant-a | `kafka.gateway.CCCCCCCCCCCCCCCCCCCCCQ` | 未登记 | 旧声明失效 | 相同设备、同分区同位置也不得沿用原绑定 |

## 本地文件

[Excel](../../contract-json/src/test/resources/source-catalog/v1/local/catalog.xlsx) 与 [CSV](../../contract-json/src/test/resources/source-catalog/v1/local/catalog.csv) 使用同一首行和列序。CSV 为 UTF-8，可带 BOM，逗号分隔，双引号转义。Excel 只含 `catalog` 表，单元格用文本，禁用公式。每个文件只含同一授权来源的一个版本，不接受空文件或只有表头。列均必填。

- `formatVersion, spaceId, sourceInstanceId, snapshotVersion` 在每行重复。文件中的版本号 `1` 转成 JSON 整数，修订保留字符串。
- `deviceId, deviceName, pointCode, pointName` 定义设备和点。同设备名称须一致，名称不参与关联。
- `fieldPath, type, unit` 与点码合成 [PointField](../data-stream-contract.md)。同一设备内路径唯一。路径是 `properties` 的直接子项。类型取 FLOAT64、INT32、INT64、BOOLEAN、STRING，单位精确比对。名称和单位均为非空文本，最长 1024，禁止控制字符。

[业务配对清单](../../build-support/local-integration/pump-samples/v1/pumps.csv) 中 `P001` 是业务泵，`D001.inlet` 是样本简写。目录不含泵、机组、直报选择、额定功率或绑定 ID。一级映射方在选定来源后才能将 `D001` 的 `inlet` 配到 `P001`。两份目录不能按该简写直接合并。

从 `platform` 运行，使用 Python 3.11。Excel 读取需 [openpyxl 3.1.5](../../build-support/local-integration/requirements.txt)，CSV 和对端只用标准库。转换器仅用于受控测试文件，输出 UTF-8 JSONL。每行交给 `readPage` 后整批校验。

```powershell
$root = 'contract-json/src/test/resources/source-catalog/v1/local'
python -X utf8 build-support/local-integration/source_catalog_file.py "$root/catalog.xlsx" --space plant-a --instance kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ
python -X utf8 build-support/local-integration/source_catalog_file.py "$root/catalog.csv" --space plant-a --instance kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ
```

## 单向读取与权限矩阵

`GET /v1/spaces/{spaceId}/sources/{sourceInstanceId}/catalog?pageNumber=1`，请求头 `Authorization: Bearer <临时令牌>`。首次取第 1 页可不传修订。重读或续页用 `?pageNumber=2&snapshotVersion=7`，固定同一修订。参数不重复，不允许附加字段。服务端冻结每页大小，样本为 2。

| 主体与动作 | 结果 | 处理 |
| --- | --- | --- |
| 匿名、无效或重复凭据 | 401 UNAUTHENTICATED | 停止读取，重新认证 |
| 已认证但跨空间、其他来源或重建实例 | 403 FORBIDDEN | 不返回目录及存在性信息，重新核准范围 |
| 受控令牌读取 plant-a 的指定混合来源 | 200 Page | 限该来源的完整设备和点，逐页检查，不能取得 Kafka 或本地导入权限 |
| POST、PUT、PATCH、DELETE | 405 READ_ONLY | 不支持回写 |
| 重复参数、非法页号、越界或续页缺修订 | 400 INVALID_REQUEST | 修正请求 |
| 修订不可用 | 409 SNAPSHOT_CHANGED | 丢弃候选，从第 1 页取新修订 |
| 来源暂不可用 | 503 SOURCE_UNAVAILABLE | 限次退避，按原页原修订重试 |
| 本地目录管理员 | 宿主另行授予该空间和实例的导入权限 | 文件内容不授予权限，转换工具不写库 |
| 接入、备份与业务映射 | 宿主分别校验主题读、原文保存与业务绑定权限 | 目录读取不能替代任一授权 |

[错误体](../../contract-json/src/test/resources/source-catalog/v1/hybrid/errors.json) 固定为 `formatVersion, code, retryable`，仅 503 标记可原请求重试。无凭据、原文或内部堆栈回显。超时或连接失败没有可用响应，保留上次完整目录并记录失败。

[成功页](../../contract-json/src/test/resources/source-catalog/v1/hybrid/page-1.json) 全字段必填。`formatVersion=1`，`source` 包含空间和实例，`snapshotVersion` 绑定冻结清单。`pageNumber` 从 1 开始，`pageSize` 为 1～100，`totalPoints` 为非负 int32，`items` 保持冻结顺序。除尾页外均须满页。总数为零只能出现第 1 页空数组。禁止未知字段、重复键、尾随内容及显式 null，单个传输对象沿用公共上限 1,048,576 字符。

1. 调用方用已认证的登记信息选择来源。核对响应与请求的页号、来源和锁定版本。每次读取都检查授权。重复响应不推进期望页号，有界重试缺少的页。
2. `SourceCatalog.assemble(expected, pages)` 只返回完整、不可变的候选快照。缺首、中、尾页报 `PAGE_GAP`，短页报 `INCOMPLETE_PAGE`。页大小、版本或总数漂移报 `SNAPSHOT_CHANGED`。同页重投逐项一致可忽略，异内容报 `PAGE_CONFLICT`。跨页重复点、重复路径、设备名冲突整批拒绝。
3. 同步方在提交前复核权限、当前版本和内容。同版同内容重读无新增，同版异内容告警，旧版不能覆盖新版。**断页、超时、空页及目录缺项均不授权删除**。保留已有资产与绑定，停用须走独立确认流程。此接口不执行持久化、差异发布或删除。

### 启动受控对端

仅监听 `127.0.0.1`。在独立 PowerShell 进程用临时令牌启动。端口可传 0 由操作系统分配。测试脚本会独立建连和回收，不依赖手动启动。

```powershell
$env:CATALOG_PEER_TOKEN = [guid]::NewGuid().ToString('N')
python -X utf8 build-support/local-integration/source_catalog_peer.py --port 0 --scenario complete
```

[固定回放顺序](../../contract-json/src/test/resources/source-catalog/v1/hybrid/replay.json) 按文件名引用成功页。`complete` 正常返回 1、2、3。`gap` 请求第 2 页时返回第 3 页。`duplicate` 首次请求第 2 页时重发第 1 页，再请求第 2 页即可继续。`empty` 只提供版本 8 的空页。`unavailable` 在第 2 页返回 503。故障模式仅用于测试，重启恢复初态。

## Kafka JSON 与重读

两种样本均以 `message.json` 内容作为 Kafka value，UTF-8，无额外业务字段。`records.jsonl` 每行是回放信封，`offset` 来自适配器，`payload` 为原文字符串，禁止解析后再序列化充当原文。`stream.json` 由控制方冻结。线上需校验真实集群与主题实例，样本位置不是实际 broker 回执。

| 样本 | 入口、出口路径 | D001 的首报 |
| --- | --- | --- |
| [本地报文](../../contract-json/src/test/resources/source-catalog/v1/local/message.json) | properties.inlet、properties.outlet | 0.40、1.10 MPa |
| [外部报文](../../contract-json/src/test/resources/source-catalog/v1/hybrid/message.json) | properties.p_in、properties.p_out | 0.50、1.38 MPa，原文先写出口，按声明顺序展开 |

两份记录都从分区 0、位置 100 开始。第 2 行原位置重读，原文与采样身份相同。第 3 行同值同时间、位置 101，是新采样。第 4 行位置 102 的 JSON 缺尾括号，原文仍可保存，解析整条失败。[外部记录](../../contract-json/src/test/resources/source-catalog/v1/hybrid/records.jsonl) 第 5 行模拟重建实例。同一物理位置若出现不同原文，备份方应报冲突并保留原记录。去重保留期、位点提交和存储由接入方管理。

```java
var codec = new SourceCatalogJsonCodec();
var stream = new DataStreamJsonCodec().readStream(streamJson);
var snapshot = SourceCatalog.assemble(authorizedSource, pages);
var raw = codec.readRecord(line);
for (var reading : codec.parse(stream, raw)) {
  var point = snapshot.resolve(reading);
  // 交给本地映射方按完整点键定位业务绑定。
}
```
