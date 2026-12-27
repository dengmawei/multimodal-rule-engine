# #173 固定候选上的运行决策、分区换权和交付联验

2026-12-27 北京时间，分支 `dengmawei/m3-c102-run-transfer`。开工时工作区干净，HEAD 与远端分支同为 `d6cc30f949c579a44852ace3756bc4175aee08f6`。将指定 main `99672843d3920fe8ccb47d18b35fcb81b2dc9ea6` 合到本分支，候选合并提交 `319a9914157043eb13124d715ebffd7e682c57fc`，联验和修复提交 `090242bcca4c1741ab2d6da85756d78a5ee429d5`。证据提交可从仓库根用 `git log -1 --format=%H -- platform/control-service/src/test/scenarios/run-transfer/joint.md` 回读。提交时 Git 报共享 packed-refs.lock 已存在，未处理共享锁，逐次核对分支和父提交。主线集成提交及主线复测待协调端补记。

沿用[首轮记录](README.md)的七个前置合入点、配置版本和离线依赖。固定主线相对首轮增加工作台隔离试算、外置配置、证据及 Worker 试算日志测试。本次修改限 control-service，无新增配置、跨服务编译依赖、控制 HTTP 入口或数据库迁移。Windows 11 x64、Temurin 17.0.19、Maven 3.9.10、Python 3.11、项目 0.1.0-SNAPSHOT。临时 MySQL 8.0.46/InnoDB 执行原 V046，应用账号限测试库读、插入、更新。Kafka 4.1.2 单节点 KRaft，目标端为回环 HTTP，Redis 5.0.14.1 用于上游专项。

## 同一条链路

[WorkerTransferProbe](WorkerTransferProbe.java) 继承测试用 ManagedRunSample，作为受控 AuthoritySource 提供精确计划、预留和停领信号。每项命令经 ManagedRunLifecycle.execute 决策，再用 lookup 从 MySQL 查回并比较。固定会话从回读的 Grant 创建 RuntimeCommit.Authority，按冻结布局检查帧。RuntimeRecovery.Access、DeliveryJournal.Access 和 TargetDelivery.Access 在恢复、额度申请、交付记录写入或出网前调用 requireCurrent 复核运行行。计算和交付使用两个 Kafka 日志，后者有独立写权。以下是[同次实测记录](joint/joint.txt)。

| 核对点 | 预期与实测 |
| --- | --- |
| 首代提交、未知尝试 | v1 代次 1 的序号 1 提交两个效果。目标接收首个 PUT，返回 204 无确认，首个效果未知，再 SEND 无请求。 |
| 停领与拒绝换版 | 停领期间 LOOKUP 被 SOURCE_DRAINING 拦截。把落盘重载的检查点和交付锚点作为切点。申请 v2 因 OLD_VERSION_OWNS_ALARM 被拒，修订仍是 1。查回拒绝后解除停领，v1 原会话仍能核权。 |
| 整分区搬移 | 重新停领后 MOVE 到第二会话，保持 v1，修订和分区代次到 2。解除停领后原会话 SEND、LOOKUP、用合法旧前驱申请新额度都被 FENCED_WRITER 拦截。无新额度和出网。新会话持旧交付代次 31 被独立拒绝。 |
| 恢复及查证 | 交付代次 32 从原锚点开启，恢复 16 键、输入位置 1、W1、活跃告警及代际 7 的动作。SEND 无请求，GET 命中原效果、原尝试和摘要，无业务正文，确认后该效果仍只有一次尝试。 |
| 连续推进 | 新代写入无输出序号 2，从首代检查点重放到 2，位置推进到 2，告警、窗口和动作仍在。第二次 PUT 属于另一效果，保持未知。 |
| 紧急撤权 | REVOKE 持久化 INTERRUPTED，修订 3。原交付锚点、未决尝试和分区引用保留。SEND、LOOKUP 和额度申请均被拒，目标总序列 PUT、GET、PUT，无恢复事件。 |

控制侧还用[双分区 MySQL 样本](joint/mysql.txt)复核并发换权只有一方成功、重开连接池后旧代失效、2→1 转换和 1→2 回退。新许可配旧起点、同序异摘要、位置被改或后续通道倒退均拒绝。独立[班报精确包](joint/calendar.txt)在 08:00 被自然日分支拒绝，次日 00:00 四阶段切换至代次 2。两者都未把转换或跨版回退接入本次单分区 Kafka 场景。

## FE26 样本和读取边界

下列内部对象来自本轮控制库查回结果。业务名、会话、资源为测试值，许可替换为 masked-1 和 masked-2，按原类型反序列化校验。摘要仅供关联，重新签发许可时可能变化。不得直接将内部对象下发客户端。

- [拒绝换版 Decision](joint/alarm-refusal.json) 中 command.revision 是申请时修订，command.version.value 是请求的 v2。展示 result 拒绝原因及 state.plan.version.value 仍为 v1。sources 为空，grants 中的初始 origin 没有告警，不能据此判断恢复。
- [搬移 Decision](joint/move-decision.json) 的 state.revision 为 2，grants[0].epoch 为 2，origin 等于 sources[0]。其中 head.ownerEpoch 为 1、commitSeq 为 1、positions.in 为 1，表示继承的切点。此时有未结窗口、待交付和旧版本活跃实例。
- [撤权 State](joint/interrupted-state.json) 的 interrupted 为真，修订为 3。原 grants 仅作追溯，不能用于继续工作。origin 仍是序号 1 的切点。最新计算头、实例状态和在途交付以另查的已提交记录为准。

## C103 接线及未覆盖项

1. 宿主需在服务端装配 AuthoritySource.authorize、evidence、verify、access，绑定认证主体、空间、命令、修订、固定会话及权限。锁外获取正式目录、预留、冻结头、检查点、交付前缀和目标被动恢复证明，锁内复核本地权威材料。此处为受控 test.report 计划与单输入，使用同候选告警向量的触发事件构造业务状态，未在线运行完整告警算子。停领与交付租约由夹具顺序控制。
2. Worker 的 PartitionJournal 使用 PartitionCommit.Permit 和 PartitionBatch，不能直接提交 RuntimeCommit.Authority 对应的 v2 帧。探针用事务 KafkaProducer 和 RuntimeJsonCodec 写计算帧，原帧查询、状态与效果正文由进程内索引提供。真实 Worker 接口覆盖恢复、交付日志和目标交付。正式链路还需 v2 权威写入和原批查证、独立交付租约与目标授权、持久化内容及引用保留。
3. requireCurrent 只验证检查时点。正式领取或提交前需用 reserve 在同一控制库事务持久登记意向，保留请求身份，遇到未知查原命令和原尝试。需验证撤权与已在途请求竞态、失联重启、跨机持续供数及排空后回退。本次未验证 MySQL 与 Kafka 间崩溃恢复或性能时限。
4. C103 需提供鉴权后的命令、按原请求查证及状态查询，投影修订、请求版本和实际版本、拒绝原因、可执行动作、旧告警归属及交付未决状态。客户端不应持有许可或完整计划。正式服务、浏览器、代理、生产授权及主线回归尚未验证。

## 复跑和失败记录

在 platform 目录按[首轮说明](README.md)配置独立 TEMP、TMP、MAVEN_OPTS、JAVA_TOOL_OPTIONS 和 MYSQLD，按[发布联验](../../../../../docs/managed-publication/README.md)准备 GEWU_JOURNAL_KAFKA_LIBS 和 GEWU_TEST_REDIS_SERVER。使用同一候选的编译输出和测试报告。逐项检查退出码和执行类，缺失依赖、连接失败或跳过均不能判通过。

```powershell
$probe = 'control-service/src/test/scenarios/run-transfer'
mvn.cmd -o -B -ntp verify
mvn.cmd -o -B -ntp -pl control-service,worker-service -am test '-Dtest=ManagedRunLifecycleTest,PartitionExecutionTest,DeliveryJournalTest,DeliveryJournalIT,TargetDeliveryTest,RuntimeRecoveryTest,RuntimeRecoveryIT,HttpDeliveryIT,PartitionSchedulerTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 "$probe/mysql_probe.py"
python -B -X utf8 "$probe/mysql_probe.py" --worker
Get-Content control-service/target/worker-transfer/joint.txt
python -B -X utf8 "$probe/report_probe.py"
```

[全量 verify](joint/verify.txt) 29 模块成功，按模块汇总含集成测试共 1229 项。[控制与 Worker 专项](joint/joint-targeted.txt) 8 + 46 项，[临时库专项](joint/fence-final.txt) 8 + 1 项，均无失败、错误或跳过，各批有重叠。两个 Python 场景和临时库专项退出码均为 0。运行时由脚本各自建立并关闭空库，未演练存量库升级。联验样本保存在 control-service/target/worker-transfer，仅归档上述三个 JSON 和 joint.txt。

- 修复前 ManagedRunMysqlProbe.commitRaceReopenRollbackRevoke 第 90 行期望 Refused，却执行到登记回调抛出 AssertionFailedError。核权遗漏继承头，新许可可搭配过期前驱。现由 Grant.requireFrontier 同时约束源切点、reserve 和 requireCurrent。较大序号仍需日志校验完整前驱链。
- 首轮合并测试类路径，ControlPersistence.sessions 扫入 Worker 的 RawKafkaMessageMapper.xml，MyBatis 抛出 SAXParseException，mapper 根与空 DOCTYPE 不匹配。探针改为仅打包 Worker 原编译类并复用其测试依赖，控制侧仍加载正式 Mapper。未修改生产扫描或跳过断言，修正后重复联验通过。
