# 虚拟点身份、来源预留与发布决定

[F3、F4 事务与并发验收记录](verification.md)

资产库拥有业务点身份、来源预留和绑定。控制宿主持有原命令和发布决定。画布只提交建点意图。正式发布时，宿主须按空间授权、冻结图、目标绑定修订和实际输入重新生成计划，不能把浏览器的预检正文或通过结论当成写权。

## 画布与资产侧

以下路径相对 `/api/control/spaces/{space}/assets`。修订都是十进制字符串。业务点 ID 在空间内唯一，点码在实例内唯一。输入和输出都要带准确的实例和业务点 ID。

| 请求 | 结果与处理 |
| --- | --- |
| `POST /extensions` | 写权限，核对实例修订、扩展许可、ID、点码和在途预留。只创建未绑定点。已有的未绑定继承点也可作为目标 |
| `POST /point-preflight` | 写权限，只读。[混合请求样本](../../control-service/src/test/resources/point-binding/preflight.json)复用 P001 的 spare 并拟建 P002.dp。用当前目录修订替换示例值。HTTP 200 后还须检查 `issues`、`edges`、`cycle` 和 `directoryRevision` |
| `GET /instances/{asset}/points/{point}/dependencies` | 来源为 UNBOUND、DIRECT、RESERVED 或 BOUND。未落地的拟建点还没有详情。只读角色隐藏路径和观测。BOUND 不代表上游已经启动 |

预建示例使用 `POST /extensions`。业务点名称可修改展示，不参与来源匹配。

```json
{"id":"P001","expectedRevision":"4","point":{"businessPointId":"spare","name":"备用","pointCode":"spare","type":"INT32","unit":"个"}}
```

预检时 `create=false` 要求点已存在，且点码、类型、单位一致、未直报、未被占用。`create=true` 要求点尚不存在，所属实例继承版本允许扩展。两者在同一计划中一起核对输入来源、重复写入和依赖环。任一失败阻断整批。

| 诊断 | 下一步 |
| --- | --- |
| STALE_DIRECTORY、POINT_MISMATCH、CREATE_CONFLICT | 刷新目录，核对身份、扩展许可、类型、单位及拟建清单，重新确认 |
| DIRECT_SOURCE、POINT_PRODUCER_CONFLICT | 已有来源、占位或待决输入保护。核对来源和原发布，不能换请求号抢占 |
| UNBOUND_INPUT、DEPENDENCY_CYCLE | 补齐来源或消除回路，按实际影响路径重新预检 |
| HTTP 400 INVALID_REQUEST、403 FORBIDDEN、503 RESULT_UNKNOWN | 分别检查请求字段、重新核权、保留未知状态并查证原命令。预检失败撤回旧结论 |

## 受信宿主调用

[PointProduction](../../asset-service/src/main/java/io/gewu/platform/asset/PointProduction.java) 通过 `AssetManagement.production()` 在控制进程内调用。没有向浏览器开放预留、决定或投影写接口。原宿主调用点迁移到 `Publication(spaceId, requestId, plan)`，保存原计划及列表顺序。既有 V007 正文和 V008 观测可原位使用，无新增配置或 DDL。

1. 只在正式发布时调用 `reserve(access, owner)`。空间锁内按目录修订再验，返回 RESERVED 才表示预留。拟建点尚未入目录，预建点仍无规则写权。直报不能抢占目标或在未决期间替换实际输入。批量建档、手工扩展、升级和其他发布不能占用拟建身份。升级也不能撤销待建点所需的扩展许可。
2. 用持久化的原命令决定替代旧布尔参数。决定未知时只调用 `query(access, owner)` 或 `decide(access, owner, Decision.UNKNOWN)`。查到 RESERVED 仍需查控制决定。REQUEST_NOT_FOUND 也不能推断为失败。没有按超时自动释放的路径。
3. 确认中止时调用 `decide(access, owner, Decision.ABORTED)`。RELEASED 保留原文，拒绝反向决定。中止先到会记录该请求终态，迟到的同文预留只能查回 RELEASED。释放不删除预建点、历史快照或已有来源。
4. 确认提交时使用 `Decision.COMMITTED`。锁内复核受保护的实际点和依赖，其他实例编辑或独立预留不会单凭目录计数变化阻止结算。追加点、推进实例及相关机组修订、置为 BOUND 同事务提交。结算失败后查原记录，确认仍为 RESERVED 且控制决定已提交时才重试原决定。提交响应丢失时不可发起新发布。
5. `boundWrites(access, owner)` 仅返回原发布已绑定的输出集合。正式观测使用 `observe(access, owner, key, window)`，省略 owner 的旧重载只接受直报。另行检查运行代次、运行门及正式事件提交凭据。试算只能使用只读预检，不得进入正式发布或写入流程。

同空间同请求异文返回 REQUEST_CONFLICT，终态反向决定返回 DECISION_CONFLICT。未绑定或目标越权返回 POINT_WRITE_DENIED，来源或绑定修订不符返回 POINT_SOURCE_CHANGED。原请求同文重放返回当前阶段。BOUND 不允许用取消预留释放。旧版回退遇到活动预留或绑定会返回 MODEL_MIGRATION_REQUIRED，保留原数据。升级和回退边界见[资产目录维护清单](../../asset-service/maintenance/README.md)。
