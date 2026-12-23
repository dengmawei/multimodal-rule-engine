# 业务资产目录与冻结范围

[#70](https://github.com/dengmawei/multimodal-rule-engine/issues/70) · F1 · [请求样本](requests.json) · [主线复测与影响记录](verification.md) · [旧目录迁移](../../asset-service/maintenance/README.md)

## 切换与数据归属

停写、备份并核对资产库。V004 库先执行[来源同步 V005](../../asset-service/src/main/resources/db/migration/V005__source_catalog_sync.sql)，再执行[资产模型 V006](../../asset-service/src/main/resources/db/migration/V006__asset_model.sql)。已完成来源同步 V005 的库只需追加 V006，新库按序执行到 V006。V003 旧正文需按迁移清单执行升级。四张新增表保存发布边界、属性定义、实例确认值和关系，原绑定表增加按空间和设备查询的索引。无新配置。不得由服务启动执行 DDL。旧版应用无法识别实例分版，不允许新旧版本混写。未写新版数据前可停写并按原清单回退。已有发布或关系记录后，旧工具拒绝降级，需保全全库并专门评估反向迁移。

HTTP 根路径为 `/api/control/spaces/{space}/assets`。每次带当前空间 Bearer 凭据，POST 使用 application/json。所有 ID、修订和确认值均为字符串，开关为 JSON 布尔。样本文件每个顶层键对应一份独立请求体，替换为本空间的真实身份和刚读出的修订后再用。控制服务复核授权，资产服务独占写入。预检允许只读账号，提交时重新授权、先锁空间再校验修订，提交前复查授权有效期。

分支早期演练中的 `V005__asset_model.sql` 与本次 V006 内容相同。若曾在隔离副本执行该脚本，请从原基线新建副本按正式顺序复跑，避免重复建表和加索引。主线 `V005__source_catalog_sync.sql` 保持原名和内容。

## 模板、实例与属性

| 操作 | 请求和返回 |
| --- | --- |
| GET 根路径 | 保持 templates、assets、groups。inheritedRevisions 按实例 ID 返回真实继承版。versions 以 templateId 和 revision 定位，pointCount 表示该版继承最新模板点列表的前 N 项。attributes 按实例 ID 给出已确认值。directoryRevision 为关系编辑基准 |
| POST /templates 与 /assets | 沿用既有模板和实例建档。新实例取指定模板当前版，R1 默认允许扩展。旧实例保留创建或上次升级时的修订 |
| POST /releases | 传 release，points、attributes 仅填追加项。每次发布可调整 allowExtensions。禁止覆盖、改单位、删点和空发布。发布不改已有实例 |
| POST /upgrades/preview 与 /upgrades/apply | 均传 upgrade，一次一台。templateRevision 指定更高的已发布版本，可跳版。points 恰好覆盖差量，业务点 ID 全空间唯一。预检返回拟写入的实例 revision、fromTemplate、toTemplate、added、retainedBindings、pendingAttributes 和 affectedGroups。apply 再校验并返回实写结果 |
| POST /attributes | 传 confirm，按实例实际版本一次确认完整属性集。类型和单位来自定义。支持 INT32、INT64、有限 FLOAT64、BOOLEAN 和 STRING。属性未确认可编辑，冻结模型时会拒绝 |
| POST /extensions | 沿用单点扩展，按实际继承版检查开关。关闭后保留既有扩展。扩展不能覆盖继承点，也不能在升级时静默转成模板点 |

升级只追加未绑定点，保留已有业务点、扩展、确认值和完整绑定。升级、属性确认及绑定会推进实例和各直属集合的编辑修订。已冻结正文及持有者保持原样。列表多选由调用方逐实例确认，失败时保留已成功的实例。

## 关系与集合

- POST /relations/preview 和 /relations/apply 均传 relation。expectedRevision 取 directoryRevision，active 为 true 时增加，false 时按原四元键移除。返回拟议或已提交的目录修订及 impacts，逐组给出 before、after 和可复核的两代快照引用。只修改关系。即便删除一条重复路径后范围相同，相关组仍可见。
- TREE 从父组指向子组，单父、无环。PART 从父实例指向直接子件，单父、无环、同父角色唯一。GET /instances/{id}/parts 返回直接角色、owner、revision 和 points。父件不能代子件写入，换绑必须使用子件自身 ID 和修订。
- GROUP_POINT 由机组指向独立测量实例，一个组对应一个点所有者，可含多个点。组级流量、功率等在该实例建模和绑定，不得同时作为本组直属成员。PRODUCTION 为有方向的生产关联，按角色区分。
- GET /groups/{group}/graph 返回当前关系、groupPoints、directoryRevision 和 scope。direct 为显式成员，subtree 合并下级，linked 再加入树内成员的一跳生产目标。按实例 ID 去重，多个集合可包含同一实例。展示口径与负载率的权重口径分别处理。
- 只有显式 POST /groups 提交完整成员列表才改变集合。需要将候选范围用于新运行时，先核对去重清单、按组修订保存、再冻结并按原发布流程复核。关系编辑不自动扩展分母，不替换运行持有的引用。

## 快照与配对

POST /model-snapshots 传 freeze，expectedRevision 为集合修订，revision 为新快照修订，roles 将角色映射到成员自身继承的模板点。服务按锁内实际成员、绑定、流和已确认属性冻结 v2，返回精确引用。角色缺绑、成员属性不齐或同一修订正文不同都会拒绝。GET /groups/{group}/model-snapshot 带 revision、contentDigest 读取原文。POST /model-differences 的 before 和 after 为同空间同组两个完整引用，返回 added、removed、memberChanges、bindingChanges 和 definitionsChanged。v1 仍用原 snapshots、comparison、differences。直接子件和组级点只做目录投影，不能代替成员继承点写入快照。

POST /bindings/preflight 传 preflight。浏览器继续负责检查 [bindings 工作簿](../../workbench-ui/public/business-bindings.xlsx) 结构，外部 catalog 工作簿不能混用。一次提交 1 至 500 行定位键，按完整流修订批取登记，核对空间、来源、设备、点码、采集点、实例、业务点和修订。返回按原顺序的 line（从 2 开始）、code、fieldPath。只有 ADD 和 REPLACE 可选，UNCHANGED 即使旧修订也不可重发。无效流或跨空间使整份请求失败。单行冲突不阻断其他有效行。现有页面继续使用本地预检及 POST /bindings 逐行事务，服务在空间锁内复核占用，同一实例以上笔回执推进修订。未选项保持不变。

## 错误与恢复

| 状态 | 处理 |
| --- | --- |
| 400 | INVALID_REQUEST 表示结构或标量类型错误。业务诊断带 code 和定位。DUPLICATE_POINT、EXTENSION_CONFLICT、EXTENSION_DISABLED、ATTRIBUTE_MISSING、INVALID_ATTRIBUTE_VALUE、DUPLICATE_ROLE、MULTIPLE_PARENTS、RELATION_CYCLE、INVALID_GROUP_OWNER 和 SOURCE_OCCUPIED 需修正后重新预检 |
| 401 / 403 | 重新认证或清除越权目录，禁止从旧缓存提交 |
| 404 | STREAM_NOT_FOUND 或 SNAPSHOT_UNAVAILABLE，核实原始引用 |
| 409 | ASSET_REVISION_CONFLICT、STREAM_REVISION_CONFLICT 或 SNAPSHOT_REVISION_CONFLICT，回读并重做差异确认 |
| 413 / 503 | 请求体不超过 512 KiB。RESULT_UNKNOWN 时先回读原身份、修订、绑定或精确快照，不盲目重发 |

清单行级错误还包括 DUPLICATE_SOURCE、DUPLICATE_TARGET、UNREGISTERED_BINDING、FIELD_MISMATCH、TYPE_MISMATCH、UNIT_MISMATCH 和 ASSET_REVISION_CONFLICT。首次绑定修订为 1，换绑加一。逐行写入遇错停止，刷新并按最新实例修订重做剩余行。
