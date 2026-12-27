# 机组告警事件映射与计数接线 · #162

2026-12-27，分支 `dengmawei/m3-c93-event-count`。本地和远端起点 `0dc5b09b30c85aeabd1009c87fcaf1933bb5264e`，已含持续告警 `07f9f0c3a53204df28fbd706e6d924dcb5cb663e`。本次实现 `db276e4f663214ea78b25628301014aac6086573`。提交时共享 packed-refs.lock 已存在，未操作锁文件，已核对提交和父引用。[上次交接](alarm-handoff.md)记录的是测试代码换约，本次由独立算子承担转换。原计数包与持续告警包的源码和 ZIP 摘要均未变。

## C101 接线要求

接线顺序为 `named-condition.out → sustained-alarm.in`、`sustained-alarm.out → alarm-event-mapping.in`、`alarm-event-mapping.out → event-count.in`。四包均为 1.0.0，精确 SHA-256 见[实测输出](evidence/alarm-mapping.txt)。新包入口为 `statistics.alarm-event-mapping`，本模块生成 `target/packages/alarm-event-mapping-1.0.0.zip` 与摘要。声明 `PORT_DISCOVERY_V1`、`MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME`，需要 `KEYED_STATE_V1`。本包无持久状态、不注册定时器、每次输出一条追加事件。去重、冲突、容量及定稿仍归原计数包。

1. 按[示例](package/alarm-event-mapping.example.json)和[配置约束](package/alarm-event-mapping.schema.json)冻结唯一上游节点、定义与定义版本、规则版本、STRICT 策略。节点名可配置，须与实际输入边的源节点一致。只接受 out 上完整的非窗口 `alarm-event` 契约。准入方还需将源节点绑定到已核对的精确包、配置指纹与计划版本。单个 `InputContracts.Binding` 只描述边、节点、端口和契约，不携带上游包摘要。
2. SDK 的 `InputEvent` 没有独立的可信来源句柄。交接方须从已验证的上游提交和冻结边核对空间、运行、版本、来源阶段、节点、端口、键域与成员。用实际输出所有者和端口写入保留的 `trace.sourceNodeId`、`trace.sourcePortId`，不接受外部自报或透传同名值。缺少这种来源证明时禁止接线。探针使用同一分区下独立宿主的实际 `Emission`，检查 owner 后重建这两个传输字段。算子复核二者，不把 trace 用作认证。
3. 范围取自宿主冻结的 `runScope`，必须与告警载荷相同。当前 `groups` 键、实体键与计数组保持一致。生产者取冻结来源，业务编号采用告警 `eventId`，重投可换传输号。保留全部原告警字段、追加语义、毫秒事件时间、DERIVED 质量及依据。核对生效时刻、依据顺序、质量来源和稳定编号。恢复动作可能跨窗到达，只能从本条校验实例编号格式及其与恢复编号的关系，原触发依据与跨期实例归属由精确来源负责。
4. 按可信进度顺序交接，不得让进度越过未交接的动作。按原计数包的[保障期限与资源约束](README.md)规划容量，失败时放弃候选并保留原位置。机组动作无泵级依据，`objectId=null`。泵级不同对象统计只能使用有独立对象证据的源。

## 复测

Windows 11、Temurin 17.0.19+10、Maven 3.9.10、Python 3.11.9、平台 0.1.0-SNAPSHOT。使用包内示例，计数窗口锚点按中断样本的相对秒改为毫秒区间 [0,3600000)。从 `platform/` 运行。

```powershell
mvn -o -B -ntp -pl operator-examples/sustained-alarm,operator-examples/event-count,worker-service,package-service -am test "-Dtest=AlarmArchiveTest,AlarmLifecycleTest,ManagedTimeHostTest,ManagedPackageServiceTest,OperatorPlanAdmissionTest,ConditionTest,ArchiveTest,EventCountTest,AlarmEventMappingTest" "-Dsurefire.failIfNoSpecifiedTests=false"
$dir = 'build-support/local-integration/pump-samples/v2'
python -B -X utf8 "$dir/reference.py"
python -B -X utf8 -m unittest discover -s $dir -p test_reference_v2.py
$module = 'operator-examples/event-count'
python -B -X utf8 "$module/src/test/probes/run.py" --alarm
python -B -X utf8 "$module/src/test/probes/run.py" | Set-Content -Encoding utf8 target/handoff-pumps.log
Compare-Object (Get-Content "$module/evidence/worker.txt") (Get-Content target/handoff-pumps.log) -SyncWindow 0
```

17:46:04 定向 Maven test 通过，计划 10、包服务 4、Worker 13、判断 7、持续告警 12、计数模块 13，共 59 项，无失败、错误或跳过。独立 Python 复算本地和外部的中断样本各 8 笔、跨期样本各 31 笔，16 项测试通过。两条 Java 探针退出码均为 0。

| 检查 | 预期及实测 |
| --- | --- |
| 端口与计划 | 原计数包直连告警拒绝 INPUT_EVENT_INCOMPATIBLE。错误源节点拒绝 NODE_REJECTED，指向 /sourceNodeId。四个精确包经 PackageNodePlanner 和 OperatorPlanAdmission 通过，映射状态 0 字节、计数状态 16384 字节 |
| 身份与时间 | [真实输出](evidence/alarm-mapping.txt)与[冻结事件表](../sustained-alarm/package/events.csv)一致。U01 第 110 秒触发、第 200 秒恢复，实例相同、事件不同。所有告警字段、时间、键、变更和质量逐项相等 |
| 重投与恢复 | 在映射前对每个动作投递一份或两份。两宿主在两时刻间均重开加载器和宿主，利用内存快照续算。计数只在窗尾定稿，输入分别 2、4，重复 0、2，唯一均 2，触发和恢复各 1，冲突 0。泵数为空且 MISSING_OBJECT，计次完整，整行 UNKNOWN |
| 强制拒绝 | 来源所有者不符在转发前拒绝。trace 缺失、节点或端口错，运行范围、定义版本、动作、业务编号、依据来源、依据时间或生效时间不符均在真实宿主回调失败。缺配置、覆盖范围、缺字段、多边和缺能力另有单元反例 |
| 原包兼容 | [泵级输出](evidence/worker.txt)12 行逐行无差异。首小时 6 份、5 事件、3 触发、2 泵，两小时 4 触发、5 恢复。原冲突、重开、迟到、清理和身份、字节、对象超限反例通过，无近似降级 |

[受管探针](src/test/probes/AlarmHandoffProbe.java)从独立 ZIP 加载。判断包由隔离回调执行，持续告警、映射和计数分别由 ManagedTimeHost 执行。转发夹具经事件编解码传递原文，未构造业务事件。受控输入、目录回执外壳、预算、可信进度和内存快照覆盖本地计划准入与分段执行。尚未验证生产图自动路由、真实授权、持久化与故障提交，集成提交及主线回归由协调端记录。
