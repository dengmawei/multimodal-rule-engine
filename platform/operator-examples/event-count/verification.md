# 精确事件计数与跨期统计验证 · #162

2026-12-27，北京时间。仓库 `dengmawei/multimodal-rule-engine`，分支 `dengmawei/m3-c93-event-count`。启动时工作区干净，HEAD、origin/main 和远端 main 均为 `04a4e203aac0efa2c2653b6aafc88e77526b0617`，无同名远端分支。代码及测试提交 `0aebc73303daab2c75727f04f1cc36dc41373304`，本记录和[实际输出](evidence/worker.txt)单独提交。暂无集成提交，待协调端在同一候选联调并回归主线。

## 前置及版本

gh 回读 #162 正文与以下三个已关闭前置。各合入点经 `git merge-base --is-ancestor` 检查均返回 0。

| 上游 | 合入点及使用 |
| --- | --- |
| #134 | `84d4a2b8c82e83f4c6c3c4853bf9d627791eea4c`，实现 21902e8、证据 72953a4。读取 [v2 资产](../../build-support/local-integration/pump-samples/v2/assets.json)、[跨期输入](../../build-support/local-integration/pump-samples/v2/hourly-events.json)和[手算表](../../docs/pump-samples/v2/hourly-events.csv)，Git blob 分别为 9ec51ae、7f7c3bf、7de2b4e |
| #149 | `0483a429c5294bcb56c6c62f6918910b8d8aba51`，实现 c37148d、证据 a89bb31。使用同版 ManagedTimeHost、ManagedTimeSamples.Source、可信进度及到期队列。原 ManagedTimeHostTest 13 项通过 |
| #153 | `13ab954433bf46e39108482af34e28ecc2b0dfc1`，含 23b5c92、f9291b1、6f41ac9、f59b15d。实跑 MaterialPreparer、PackageNodePlanner 和 OperatorPlanAdmission。原 ManagedPackageServiceTest 4 项、OperatorPlanAdmissionTest 10 项通过 |

Windows 11 amd64、Temurin 17.0.19+10、Maven 3.9.10、Python 3.11.9、平台 0.1.0-SNAPSHOT。包清单 1.1-candidate，规划协议 node-planning-v1，状态 public-value-json v1。[配置](package/event-count.example.json)与 [Schema](package/event-count.schema.json) 的 Git blob 分别为 8b06de6、09b6319。ZIP 1.0.0 共 28,106 字节，SHA-256 为 `3907cce89b5abc3b0ff137cedf626dad7ed18e13272685cebcb087cd99fb0b08`。影响限新模块和父 POM 登记，无服务、数据库或部署配置变更。

## 结果

实测口径依次为输入、唯一事件、触发次数、恢复次数、触发泵数。两小时节点只改分支名和周期终点，直接消费全量动作。首小时 E0R 来自期初 A0，E1 在新位置重发，整点 E5 在第二小时。期初与期末开启数由独立参考脚本核账，不由计数包推断。

| 范围 | v2 预期 | 隔离回调 local / external | Worker local / external |
| --- | --- | --- | --- |
| [10,11) | 6 / 5 / 3 / 2 / 2 | 两份均 6 / 5 / 3 / 2 / 2 | 两份均 6 / 5 / 3 / 2 / 2 |
| [11,12) | 4 / 4 / 1 / 3 / 1 | 两份均 4 / 4 / 1 / 3 / 1 | 两份均 4 / 4 / 1 / 3 / 1 |
| [10,12) | 10 / 9 / 4 / 5 / 2 | 两份均 10 / 9 / 4 / 5 / 2 | 两份均 10 / 9 / 4 / 5 / 2 |

| 预期及路径 | 实测 |
| --- | --- |
| [归档与能力](src/test/java/io/gewu/examples/eventcount/ArchiveTest.java) | 精确 ZIP 从隔离 JVM 发现与解析，端口、摘要、工厂和组合匹配。改为零散状态与旧时钟能力报 MANAGED_COMBINATION_MISSING，无可执行节点 |
| [目标准入](src/test/java/io/gewu/examples/eventcount/AdmissionCheck.java) | 精确解析节点、受控目录回执与模拟追加来源，按组 16,384 字节和 64 动作编译通过。无进度、无原子恢复、分区只有 16,383 字节分别报 TRUSTED_PROGRESS_REQUIRED、ATOMIC_RECOVERY_REQUIRED、PARTITION_STATE_LIMIT |
| [隔离恢复](src/test/java/io/gewu/examples/eventcount/EventCountTest.java) | 第二条输入后对状态和定时载荷编码解码，换加载器再收 E1，只有一笔贡献。重复唤醒无第二份输出。两组交错无串计，同毫秒及同哈希文本独立，生产者和唯一范围分别隔离 |
| 冲突与不完整 | 改动作、对象、时间、生命周期均有冲突证据，原值保留，跨期不改终版。缺对象与具名判断未知只影响对应指标，未命中恢复为 0。UPSERT、近似、滑窗、非严格结算、无身份、错误归属及时间不一致均拒绝 |
| 容量与清理 | 1 个身份满后，重发仍可识别，新身份跨窗报 MANAGED_MAP_LIMIT，保障期结束后释放。长标识在 32 条之前报 MANAGED_STATE_BYTES_EXCEEDED。原事件低于进度报 EVENT_BEHIND_PROGRESS。对象超限两次均报 EVENT_OBJECT_LIMIT，候选未安装 |
| [包服务和 Worker 探针](src/test/probes/EventCountProbe.java) | ZIP 静态校验、Schema 规范化与两阶段规划成功。真实入口按可靠顺序交接，10:05 的进度仍留一条同刻待处理，换宿主和加载器后从内存快照继续。用同一旧快照重演标记得到相同候选，终版后补送 E4 得 LATE，13:00 后动作和状态清空 |
| Worker 超限 | maxObjects 从 8 改为 1，进度精确到 10:59:58，E4 留在队列。用同一快照重试 11:00 进度两次均报 EVENT_OBJECT_LIMIT，未生成定稿，原进度和 1 条待处理均保留 |
| 原件兼容 | periodic-asset 2.0.0 原件与重建 SHA-256 同为 `369f271c604584cfd0a9d7c8c090ec802253d880cdb35bf47e0fc9746b3c4478`。发行目录原件 ENTRY_OK，修改 JAR 副本及错误 SDK 分别 JAR_INTEGRITY、SDK_BINDING，加载器均释放且残留线程为 0 |

## 复跑

从 `platform/` 执行。离线模式需 Maven 缓存。探针使用本次 Surefire 类路径，复跑前确保是本工作区产物。

```powershell
$dir = 'build-support/local-integration/pump-samples/v2'
python -B -X utf8 "$dir/reference.py"
python -B -X utf8 -m unittest discover -s $dir -p test_reference_v2.py
mvn -o -B -ntp -pl worker-service,package-service,operator-examples/field-calculation,operator-examples/group-temperature-alarm -am verify
mvn -o -B -ntp -pl operator-examples/event-count -am verify
Get-FileHash operator-examples/event-count/target/packages/*.zip
python -B -X utf8 operator-examples/event-count/src/test/probes/run.py
Get-FileHash plugin-verifier/src/test/resources/compatibility/periodic-asset-2.0.0.zip,operator-examples/field-calculation/target/packages/periodic-asset-2.0.0.zip
Push-Location plugin-verifier
java '-Dfile.encoding=UTF-8' -cp "target/runtime/*;target/runtime/lib/*" src/test/resources/compatibility/LegacyRuntimeProbe.java
Pop-Location
```

- 两份 v2 来源各 12 案例匹配，跨小时各 31 行。16 项 Python 测试通过，故意错放 E5 时定位首差到第 5 笔 P101 事件。
- 17:14:41 上游定向 verify 617 项通过，含 Worker 163、包服务 221、旧告警 8、字段计算 7。17:22:15 计数包定向 verify 224 项通过，含本包 10 项。两轮均无失败、错误、跳过，公共依赖有重叠，不能相加。
- 首次查询 GitHub 连接重置，改用 Git HTTP/1.1 成功核实远端。插件需重新认证，改用 gh。首次 PowerShell 探针启动受本机脚本策略限制，交付版用 Python 调用 javac 和 java，未改系统策略。提交时 Git 提示共享 packed-refs.lock 已存在，未操作锁，已回读本分支及父提交确认写入。

- 在代码提交上执行 `mvn -o -B -ntp -pl operator-examples/event-count -am test "-Dtest=EventCountTest,ArchiveTest" "-Dsurefire.failIfNoSpecifiedTests=false"`，仅允许不含指定类的依赖模块为空。17:23:39 实际执行本包 10 项，0 失败、错误、跳过。重建摘要一致，再执行上面的 Python Worker 探针，两次本地输出文件逐字节相同。归档文本统一为 LF。
- 交付前远端 main 推进到 `66839727a22093680fd6408e4e075812f02d9fdb`。GitHub compare 显示新增 #205，变化限 field-calculation 测试及 member-aggregation，无同名包或文件重叠。分支保留开工基线，以上测试不含 #205。

## 联调边界

实测为本地真实类和精确包，使用内存入口日志、受控进度，测试源用索引映射到 v2 事件。未运行线上服务、真实包目录、Kafka/Redis 检查点换机、分区提交未知查证、外部目标、性能压测、浏览器、代理或全仓回归。生产接线按[输入责任](README.md)核实生产者与唯一范围、冻结组归属和事件进度，确保原消息位置防重。单独用泵级流复跑上述明细，另用机组级告警核对一次触发和恢复，不虚构泵数。FE22 核对项状态和冲突，C101 在同候选复测持久化重放、超限暂停与交付。议题、工作区、集成和关闭由协调端处理。
