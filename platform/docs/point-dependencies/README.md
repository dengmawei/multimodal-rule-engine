# 点级依赖和并发换版

[同机多 Worker 自动调度、故障接管和浏览器对账](automatic.md)

[双 Worker 接管、浏览器权限和换版环路联验](joint.md)

[议题 #88](https://github.com/dengmawei/multimodal-rule-engine/issues/88) · F3 发布预检及写权 · F4 影响查询和权限 · [验证记录](verification.md)

## 从计划到依赖

控制宿主先核实当前空间的发布授权、图修订、冻结计划和目标目录。[PointDependencyGuard](../../control-service/src/main/java/io/gewu/platform/control/application/PointDependencyGuard.java) 使用 `Proposal` 接收图 ID、图修订、空间目录修订、冻结计划、按输出节点索引的选择及可选前任请求号。每个 `Selection` 包含本次核权的完整目标 JSON、排除资产和待建点资产。沿用工作台的[写入范围](../../config-examples/README.md#虚拟点的写入范围)，服务端核对目标身份、空间、原始范围摘要、实际输入集合和全部 POINT 节点。范围内的输入种类只供画布预检，正式发布按计划独立推导。HTTP 输出不产生业务点写入边。

[依赖推导](../../control-service/src/main/java/io/gewu/platform/control/domain/PointDependencies.java) 以空间、资产 ID 和业务点 ID 定位顶点。逐个输出按来源节点、端口、源字段和目标字段反向遍历。相同来源和目标可同时具有多种影响，重复的同类同角色边去重。图名、算子类型、模板点码相同都不能连接两条独立路径。

| 种类 | 判定依据 |
| --- | --- |
| VALUE | 输出映射选中的字段，按四则表达式的实际操作数或保留字段回溯。常数和静态属性没有点值边 |
| TRIGGER | 关联默认任一角色变化触发。指定角色时只保留该角色的触发，周期关联由定时器触发 |
| STATE | 经过持有状态描述的算子，输入会更新对应业务键的状态 |
| REQUIRED、VALIDITY | 同资产关联的其他角色也必须有值且在时效内。未被公式选中的角色仍可能阻断输出 |
| MEMBER | 组聚合按冻结成员表展开，不沿当前资产树猜测。成员时效同时参与判定 |

拒绝未知算子或缺失角色证明，返回 `POINT_DEPENDENCY_UNRESOLVED`。缺少采样计划为 `POINT_PLAN_REQUIRED`。目标范围、摘要或选择不一致为 `POINT_SCOPE_MISMATCH`。跨空间和无写权拒绝访问。控制宿主必须使用获准的原始计划与目录，不能使用浏览器上传的计划签发写权。

## 空间修订和决定

1. `guard.preview(access, proposal)` 只读。正式发布用 `guard.prepare(access, requestId, proposal)` 取得 `PointProduction.Publication`。保存该原命令，包括 `change.plan` 及列表次序、`previousRequest` 和 `frozenDigest`。旧 Java 调用方仍可用三参数 Plan 构造器及 `plan()`。历史原文和两个空列按原身份查证。
2. 在 [PointProduction](../../asset-service/src/main/java/io/gewu/platform/asset/PointProduction.java) 调用 `reserve(access, owner)`。资产库继续独占发布边和来源，同一空间锁内按 `directoryRevision` 复核实际点、写权和环路。该空间编辑计数也是依赖视图修订，预留、释放、绑定均推进，其他目录编辑也可能使预检失效。按请求 ID 每页 100 条读取在用计划，一致性视图内构建上下游邻接表。已绑定和待决边共同阻断回路。
3. 换版只允许同一图完整替换前任的写点集合，图修订及每个绑定修订都须递增。前任必须在本空间处于 BOUND。待决期间旧写权仍可用，拟建点尚未落地。旧边、待决边和候选边一并检查。跨版本合在一起会成环时保守拒绝。换版暂不支持拆分、合并写点集合。
4. 未知结果调用 `query(access, owner)` 或 `decide(access, owner, Decision.UNKNOWN)`，不可按超时撤销。提交或中止必须有原控制决定。中止只释放新预留。确认提交时复核依赖，原绑定置为 SUPERSEDED 与新请求置为 BOUND 同事务完成。前任仍可查证，不能再取得 `boundWrites` 或提交观测。独立目录变更不单凭修订差异阻断在途结算。其余语义见[原命令协议](../point-binding/README.md)。
5. 在 V008 资产库停写并备份后按[维护步骤](../../asset-service/maintenance/README.md)执行 [V009](../../asset-service/src/main/resources/db/migration/V009__point_dependency_change.sql)。保留原表，新增可空的前任请求 ID 和冻结计划摘要，无新配置。禁止混用旧写入程序，尤其是已有待决换版时。回退前先停写、查证和保全历史，旧版本无法正确核对换版请求。

## 前端接口与失败语义

沿用 `/api/control/spaces/{space}/assets`。预检和查询均不改变目录或持有写权。

- `POST /point-preflight` 保持[原请求格式](../../control-service/src/test/resources/point-binding/preflight.json)。换版追加查询参数 `?previousRequest=base.outlet`，示例见[换版请求](preflight.json)。调用者须有本空间资产写权限。HTTP 200 仍须检查修订与 issues。STALE_DIRECTORY 要重新读目录和预检。DEPENDENCY_CYCLE 的 cycle 是首条闭合路径，含来源、目标、角色、种类、节点、字段、绑定版本和阶段，见[实际报告](cycle.json)。无效前任、越权替换或不递增的版本会引发 POINT_PRODUCER_CONFLICT。原命令异文为 REQUEST_CONFLICT。
- `GET /instances/{asset}/points/{point}/dependencies` 返回同一目录修订下的上游和下游。已绑定来源优先于待决来源。只读身份收到 restricted 及空路径，无观测。尚未建点返回 POINT_NOT_FOUND。参见[写权限回读](writer.json)和[只读回读](reader.json)。
- HTTP 400 处理请求或业务诊断，403 清除未授权内容，503 RESULT_UNKNOWN 撤回过期结论。只有受信宿主可执行预留和决定。预检不能通过重传决定字段执行正式发布。
