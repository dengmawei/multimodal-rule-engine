# 持续告警与精确计数交接复测 · #162

2026-12-27 北京时间。在原分支 `dengmawei/m3-c93-event-count` 核对干净 HEAD 和远端均为 `7384e025034cdb4d63ab9f50245f2e9f60e955cb`。指定告警提交与远端 C92 分支均为 `07f9f0c3a53204df28fbd706e6d924dcb5cb663e`。合入提交 `a2c0eb7d7e333d2b68a2a03fd66f58b3e85ca886`，仅父 POM 冲突，condition-routing 后按顺序各保留一份 sustained-alarm、event-count。交接探针提交 `360de28040ac26ee24b54ffec4374fb05dc5d1e4`。Git 提示共享 packed-refs.lock 已存在，未改锁，提交与父引用已回读。未修改持续告警模块或两包生产代码。

## 交接结论

[实际宿主探针](src/test/probes/AlarmHandoffProbe.java) · [精确摘要和输出](evidence/alarm-handoff.txt) · [原始中断样本](../../build-support/local-integration/pump-samples/v2/alarm-interruption.json) · [独立业务表](../../docs/pump-samples/v2/alarm-interruption.csv) · [唯一事件表](../sustained-alarm/package/events.csv)

**原端口直接相连会被拒绝。** 实际 PackageNodePlanner 对 alarm-event → business-event 返回 INPUT_EVENT_INCOMPATIBLE，未产生节点。前者以 entityKey 表示对象，缺少后者要求的 groupId、producerId、scopeId、objectId。未放宽计数包的输入校验或把 DERIVED 改成 GOOD。

本次只验证显式测试映射。先核对命名空间、运行、节点、键域和机组，对实际宿主输出做事件编解码与原契约检查。用冻结告警节点作为生产者、运行作为唯一范围、实体键作为组。按原样保留 eventId、episodeId、transition、effectiveTime、追加语义和质量。传输号随入口位置变化，原宿主触发标识只作追溯。机组事件没有泵级依据，objectId 明确为空。映射后契约经精确计数包重新规划，交接记录通过该契约和宿主两次检查。

| 核对项 | 预期与实测 |
| --- | --- |
| 告警输出 | 实际具名判断包提供完整变化，实际告警包在 ManagedTimeHost 上运行两遍，发出序列相同。U01 第 110 秒 TRIGGERED、第 200 秒 RECOVERED，依据 s4、s8，与唯一事件表 8 个字段逐个相同。一个 episodeId、两个 eventId |
| 各接管一次 | 计数宿主只在窗尾给出一份 FINAL，输入 2、唯一 2、触发 1、恢复 1、重发 0、冲突 0 |
| 各接管两次 | 新位置各重发一份。输入 4、唯一 2、触发 1、恢复 1、重发 2、冲突 0。计次项均 COMPLETE |
| 泵数不可推断 | 两轮均为 pumps=null、pumpsStatus=MISSING_OBJECT、整行 UNKNOWN。没有把机组或两个参与成员当成触发泵 |
| 独立泵级复测 | 原探针的 12 行输出与[合入前记录](evidence/worker.txt)逐行一致。两来源首小时 6 份、5 事件、3 触发、2 恢复、2 泵。第二小时 1 触发、3 恢复、1 泵。两小时独立直算 4 触发、5 恢复、2 泵 |
| 冲突、恢复和容量 | [原计数测试](src/test/java/io/gewu/examples/eventcount/EventCountTest.java)及归档测试通过。关键内容冲突保留首笔、冲突副本与诊断，不改终版。重开重发、键隔离、迟到拒绝、到期清理均通过。身份、字节、对象上限分别报 MANAGED_MAP_LIMIT、MANAGED_STATE_BYTES_EXCEEDED、EVENT_OBJECT_LIMIT。原宿主 E4 超限两次均停在原进度，无近似终版 |

## 复跑

Windows 11、Temurin 17.0.19+10、Maven 3.9.10、Python 3.11.9、平台 0.1.0-SNAPSHOT。三个 ZIP 均为 1.0.0，校验固定 SHA-256 与摘要文件，使用各包内原示例配置，静态校验及隔离子进程规划后由各自独立加载器实例化。以下从 `platform/` 执行。指定测试允许不含所选测试的依赖模块为空，需核对执行数。

```powershell
mvn -o -B -ntp -pl operator-examples/sustained-alarm,operator-examples/event-count,worker-service,package-service -am test "-Dtest=AlarmArchiveTest,AlarmLifecycleTest,ManagedTimeHostTest,ManagedPackageServiceTest,OperatorPlanAdmissionTest,ConditionTest,ArchiveTest,EventCountTest" "-Dsurefire.failIfNoSpecifiedTests=false"
$dir = 'build-support/local-integration/pump-samples/v2'
python -B -X utf8 "$dir/reference.py"
python -B -X utf8 -m unittest discover -s $dir -p test_reference_v2.py
$module = 'operator-examples/event-count'
python -B -X utf8 "$module/src/test/probes/run.py" --alarm
python -B -X utf8 "$module/src/test/probes/run.py" | Set-Content -Encoding utf8 target/handoff-pumps.log
Compare-Object (Get-Content "$module/evidence/worker.txt") (Get-Content target/handoff-pumps.log) -SyncWindow 0
```

17:30:23 定向 Maven test 成功，共 56 项，计划 10、包服务 4、Worker 时间 13、判断 7、持续告警 12、事件计数 10。失败、错误和跳过均为 0。独立复算本地与外部中断各 8 笔，跨期各 31 笔。Python 测试 16 项通过。两种探针独立退出 0。

## 范围

两段均经真实入口夹具和受管宿主，使用内存日志、虚拟相对毫秒和可信进度，计数节点按整小时对齐。沿用原告警夹具的 120 秒有效期与 D1.D2 冻结成员假设，整数通道的 -999 在判断前还原为空。上游推进到窗尾并排空后才将该范围交给计数探针。中间用来源位置和记录索引指向真实输出，未部署正式交换、发布宿主或持久化。后续接线需冻结并授权映射、校验唯一范围与真实成员有效期，验证同批交接责任、进度、故障恢复和重放。主线合并与关闭另行协调。
