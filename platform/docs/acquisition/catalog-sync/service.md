# 多来源采集目录预览与确认

[工作项 #67](https://github.com/dengmawei/multimodal-rule-engine/issues/67) · [来源契约 v1](../../source-catalog/README.md) · [控制入口](../../../control-service/src/main/java/io/gewu/platform/control/api/CatalogSyncController.java) · [资产事务](../../../asset-service/src/main/java/io/gewu/platform/asset/CatalogSync.java) · [F1 验证记录](verification.md)

## 启用与兼容

1. 部署方按[迁移清单](../../../asset-service/maintenance/README.md)完成资产库 V001～V004，再依次执行[来源同步 V005](../../../asset-service/src/main/resources/db/migration/V005__source_catalog_sync.sql) 和[资产模型 V006](../../../asset-service/src/main/resources/db/migration/V006__asset_model.sql)，已有旧目录须在切换前完成迁移核验。新增来源候选表和已确认身份表，原流、设备、点、绑定和快照表保留。运行账号需要 SELECT、INSERT、UPDATE。MySQL 使用支持插入行别名的 8.0.19 及以上 8.0 版本。
2. 沿用[采集模块](../README.md)及其授权主题。Nacos 中 `gewu.acquisition.catalog-sources` 是 JSON 字符串，默认 `[]`。将[双来源示例](sources.json)压缩成一行，替换为实际主题、空间、物理实例、流声明和只读 HTTPS 源站。只允许一个实例对应一个主题。多个外部来源逐项增加。每个来源的流 ID、流修订、解析修订组合须在空间内唯一，主题重建需要新实例、新授权和新的流声明键。修改配置后重启控制服务。
3. 本地来源的 `origin` 为空，`scheduled=false`。外部只接收源站，路径由服务按 v1 构造，HTTP 明文只允许 127.0.0.1 联验。主机通过 `CONTROL_CATALOG_CREDENTIALS_FILE` 提供[只读凭据文件](../../../config-examples/catalog-credentials.properties.example)路径。普通 Properties 不解析 Spring 占位符。每页独立校验采集权限并重读该实例的对端凭据。用户令牌不发往外部，禁止重定向。
4. 外部 `scheduled=true` 需另配该实例的定时委托。Nacos 的 `gewu.acquisition.catalog-interval-seconds` 默认 300 秒，允许 30～86400 秒。首次执行等待一个间隔，后续从本轮结束计时。单进程串行轮询，失败保留上次候选并记脱敏日志。多副本会重复拉取，发布候选由资产库来源行锁串行化。定时任务没有确认步骤。
5. 外部主题拒绝本地发现、文件覆盖和原 `/registrations`。未启用同步的主题沿用原登记流程。回退前停止轮询和写入，保留 V005 及已登记点，隔离旧版手工入口对外部主题的写权。旧服务不核对来源版本。重新启用时从已保存的版本继续。

## 工作台调用

前缀为 `/api/control/spaces/{space}/acquisition/catalog-sync`。每次均传 `Authorization: Bearer …` 和查询参数 `topic`。GET 需要采集读权。其余请求会持久化候选或登记点，需要采集写权。发起请求前从现有 `/acquisition/source` 核对主题实例。所有方法均由控制服务重查 Kafka 实例，服务端只使用登记的流声明。

| 调用 | 请求体与结果 |
| --- | --- |
| `POST /discover?topic=plant-local` | JSON `{"snapshotVersion":"9","partition":0,"position":"0","limit":3}`。按既有解析器读取 1～32 条，按完整点键去重。设备名、点名暂用设备 ID、点码。空采样或任一解析失败均不更新候选。采样范围外保留原点 |
| `POST /file?topic=plant-local&format=CSV` | `application/octet-stream` 原始[UTF-8 CSV](../../../contract-json/src/test/resources/source-catalog/v1/local/catalog.csv)。改为 `format=XLSX` 可直接提交[Excel](../../../contract-json/src/test/resources/source-catalog/v1/local/catalog.xlsx)。单表 catalog、文本单元格，禁止公式。文件上限 4 MiB，Excel 解压上限 16 MiB、128 个部件 |
| `POST /pull?topic=plant-gateway` | 无请求体。外部 GET 全量分页，首查最新，续页固定来源与修订，503 或相同旧页重投时每页最多补读一次。单页遵循 v1 限制，总响应上限 4 MiB，连接和读超时分别 3、5 秒，循环期限 60 秒 |
| `GET /preview?topic=plant-gateway` | 读取持久候选及当前差异。外部来源重新读取全部页核对授权和内容。对端不可用或撤权时不回显缓存。已登记点仍由本地权限和原 `/acquisition/catalog` 管理 |
| `POST /confirm?topic=plant-local` | JSON [完整示例](confirm.json)。回传原 `stream`、`snapshotVersion` 和 `devices`。每台新增设备提交全部字段和点号，允许仅有改名或保留时传空数组。整批提交，JSON 请求上限 512 KiB。外部确认再读全量，任何失败都不能用文件回退 |

成功均返回 200 和 `{stream,review}`。复用原始流 JSON 作为下一次确认依据。以下是本地样本首行的响应节选，确认后核对 `confirmed`，并按完整流身份重查登记点。

```json
{
  "spaceId": "plant-a",
  "sourceInstanceId": "kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ",
  "snapshotVersion": "3",
  "method": "CSV",
  "confirmed": false,
  "rows": [
    {
      "deviceId": "D001", "deviceName": "本地泵 1",
      "pointCode": "inlet", "pointName": "入口压力",
      "fieldPath": "properties.inlet", "type": "FLOAT64", "unit": "MPa",
      "acquisitionPointId": null, "state": "ADD"
    }
  ]
}
```

- `ADD` 待填写点号，`MATCH` 保留已有映射，`RENAME` 只更新来源显示名称，`RETAIN` 表示本地登记未出现在此次清单。未提供删除、自动解绑或停用操作。候选不供绑定使用。
- `method` 为首次保存本版的 HTTP、CSV、XLSX 或 DISCOVERY。文件和本地发现共用该实例的版本序列，显式升版。版本按最多 128 位规范十进制数比较。换分页、JSON 成员换序或相同文件跨格式重读不改变版本，测点排列、名称和字段参与核对。
- 以空间、物理来源、设备、点码及设备内字段路径核对历史。每个来源累计最多 3200 个已确认点，单次差异含保留项最多 3200 行，规范化候选最多 4 MiB。最多 32 个声明字段，单设备缺字段整批拒绝。既有点按精确流声明回读，初次同步前的历史修订未批量回填名称。若上游将完全相同的设备 ID、点码及字段语义分配给另一实体，v1 无独立硬件身份可判别，须由来源方换 ID。
- 确认先锁来源，再按流声明、设备、采集点顺序核对。全部通过后同事务写入点身份和确认标志。候选只保存最新完整版本。重发同一版本和点号返回当前已确认差异，改号拒绝。

## 失败处置

| HTTP | 典型 code 与处理 |
| --- | --- |
| 400 | INVALID_CATALOG_FILE、INVALID_DISCOVERY_SAMPLE、NO_DISCOVERY_SAMPLES、POINT_SET_MISMATCH、契约字段或分页诊断。修正整批后重读 |
| 401 / 403 | UNAUTHENTICATED、FORBIDDEN。停止重试，清空显示的候选和点号，复核空间、主题与对端授权 |
| 404 | PREVIEW_NOT_FOUND。先完成预览 |
| 409 | PAGE_GAP、PAGE_CONFLICT、SNAPSHOT_CHANGED、STALE_SNAPSHOT、SNAPSHOT_CONFLICT。丢弃当前操作，重查版本。同版异文须来源方解释并升版 |
| 409 | SOURCE_INSTANCE_CHANGED、STREAM_REVISION_CONFLICT、POINT_CODE_REUSED、FIELD_MISMATCH、ACQUISITION_POINT_CONFLICT。核对实例、声明、历史点身份和本地点号，禁止静默换绑 |
| 413 | REQUEST_LIMIT、DIRECTORY_LIMIT。调整来源及声明规模，不分次覆盖同一全量版本 |
| 503 | SOURCE_UNAVAILABLE 时稍后重读。RESULT_UNKNOWN 或客户端断连时冻结原批，从预览和登记目录查证，必要时重发原确认，不自动换号、换版 |

[原页面验证](README.md)使用浏览器会话和旧登记接口。联合验收需前端改用上述服务，按主题隔离显示、切换时清理旧请求、撤权清屏、结果未知查证。启用外部主题前先完成页面和代理切换，核准文件大小与代理超时。
