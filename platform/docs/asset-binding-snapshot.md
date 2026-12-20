# 资产绑定快照契约 v1

[两泵快照](../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json) · [三泵快照](../build-verification/src/test/resources/point-contracts/v1/snapshot-2.json) · [拒绝样例](../build-verification/src/test/resources/point-contracts/v1/invalid-snapshots.json) · [双方测试与复跑](../build-verification/README.md#测点契约验证)

资产方按空间和机组为一次规则选点冻结完整成员及绑定。控制方随运行保存完整引用，工作台对比已授权的版本，接入方传递[单值读数](data-stream-contract.md)。v1 每份快照选择一个模板测点，每个成员恰好贡献一个业务点。

## G1 选取驱动端温度

| 设备字段 | 采集点 | 业务点 | 资产实例 | 机组 | 起始快照修订 |
| --- | --- | --- | --- | --- | --- |
| D1.properties.de | cp1de | bp101de | P101 | G1 | 1 |
| D2.properties.de | cp2de | bp102de | P102 | G1 | 1 |
| D3.properties.de | cp3de | bp103de | P103 | G1 | 2 |

这些泵共用模板测点 `pump.driveTemperature`，点码为 `de`。每台泵有独立的业务点，设备字段和资产测点之间的对应关系由绑定维护。示例 ID 只用于对照，消费方不得从编号推断关系。

| 字段 | 语义与约束 |
| --- | --- |
| `formatVersion` | 整数 1，独立于资产快照修订和流修订 |
| `ref.spaceId`、`groupId`、`revision`、`contentDigest` | 快照引用。空间内机组、该机组的精确修订和内容摘要必须全部相符。标识沿用 Identity，修订沿用 Revision |
| `stream` | 冻结的完整流声明，空间必须和快照一致。历史回放无需查询最新字段表 |
| `template` | 模板测点 `templatePointId` 和选中的 `pointCode`、`type`、`unit`。点码必须存在于流中，类型与单位必须完全匹配 |
| `members` | 机组的资产实例 ID 清单，非空且无重复，独立于绑定及已到报文。全员规则以此作为分母依据 |
| `bindings[assetId]` | 键集合与成员清单严格相同。每项含 `acquisitionPointId`、`deviceId`、`fieldPath`、`businessPointId`、`bindingRevision` |
| 采集点 | 在所引流中标识设备字段。路径必须对应模板选中的点码。同一选点下设备和采集点均不得重复 |
| 业务点和绑定修订 | 业务点标识资产上的模板测点实例，全组唯一。换绑时资产方发布新的绑定修订及新的快照，保留原修订供旧运行解释 |
| `ReadScope(spaceId, groupIds)` | 宿主按当前授权给出的可读空间和机组集合。快照、请求参数和历史授权均不能给自身授予权限 |

## 生产、读取与历史解释

1. 资产方调用 [AssetBindingSnapshotJsonCodec](../contract-json/src/main/java/io/gewu/platform/json/AssetBindingSnapshotJsonCodec.java) 的 `freeze`，传入机组、修订、已授权流、模板、成员和绑定。任一绑定缺失或歧义都会拒绝整份快照。用 `write` 输出 JSON，控制方单独保存 `snapshot.ref()`。同一修订禁止覆盖。
2. 消费方以运行保存的 `expected` 和当前的 `scope` 调用 `read(json, expected, scope)`。先校验请求权限，再检查正文空间、机组和精确引用，最后校验成员、字段及摘要。无权时统一返回 `SCOPE_DENIED`，位置为空，不返回成员、数量或具体绑定错误。不得使用待读正文中的引用自证版本。旧版缺失或冲突时停止解析，禁止改取最新版。
3. 对每个单值读数调用 [AssetBindingSnapshot.resolve](../contracts/src/main/java/io/gewu/platform/contracts/AssetBindingSnapshot.java)。完整声明一致时，非选中点 `nde` 返回空，选中点返回原读数、绑定、资产实例、模板测点及快照引用。缺少设备绑定则拒绝，不能视为非选中。采样身份独立于分组，按机组路由时保留泵的身份。
4. 对两份已授权的同空间同机组快照调用 `before.diff(after)`，得到成员集合的新增与移除。修订 1 到 2 新增 P103，无移除。修订 1 仍只包含 P101、P102。以修订 1 回放 D3 的选中点时报告缺绑，修订 2 可解析为 bp103de。

摘要复用 `PlanningFingerprint`。对以下数组按平台稳定 JSON 编码，递归按键名排序，数组保序，UTF-8 无额外空白，取 SHA-256，结果为 `sha256:` 加 64 位小写十六进制。摘要覆盖成员和绑定，可检出同一修订下同时删除成员和对应绑定的情况。

```text
["asset-binding-snapshot-v1", [1, spaceId, groupId, revision, stream, template, members, bindings]]
```

## 拒绝结果

样例文件中每一行操作都单独作用于修订 1。按 `path` 指定的 JSON Pointer 删除或替换一个字段，预期返回该位置与 `code`。授权通过后优先报告具体的字段或绑定冲突。

| 变化 | 拒绝码 | 定位 |
| --- | --- | --- |
| P102 缺绑 | BINDING_MISSING | `/bindings/P102` |
| P102 指向非驱动端 | FIELD_MISMATCH | `/bindings/P102/fieldPath` |
| 两台泵复用业务点 | DUPLICATE_BINDING | `/bindings/P102/businessPointId` |
| 模板要求 INT32 或 K | TYPE_MISMATCH / UNIT_MISMATCH | `/template/type` 或 `/template/unit` |
| 运行要求修订 1，取得修订 2 | SNAPSHOT_MISMATCH | `/ref` |
| 同时删去 P102 及其绑定，沿用旧引用 | SNAPSHOT_MISMATCH | `/ref/contentDigest` |

本文描述契约、校验和离线样例。[资产维护与快照联验](asset-management/README.md)说明模板继承、绑定、成员编辑、空间授权、持久保存和引用释放。运行切换由运行宿主负责。
