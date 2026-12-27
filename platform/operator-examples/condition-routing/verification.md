# 条件判断与独立分流验证 · #155

2026-12-27 北京时间。仓库 `dengmawei/multimodal-rule-engine`，分支 `dengmawei/m3-c89-condition-routing`。工作区启动时干净，HEAD、origin/main 与远端 main 同为 `fea59ddb1da4c3a4efe5d4c1932c99a5e7363b80`，远端无同名分支。代码和样本提交 `586610702379efa34a34bae79c953bb65dff7b59`，此记录独立提交。集成提交尚无，待协调端在同候选联调和主线复测后补记。

## 上游与环境

| 前置 | 合入与使用 |
| --- | --- |
| #134 已关闭 | `21902e8`、`72953a4` 经 #186 的 `84d4a2b8c82e83f4c6c3c4853bf9d627791eea4c` 合入。读取 [v2 中断输入](../../build-support/local-integration/pump-samples/v2/alarm-interruption.json) 和 [两分钟逐笔表](../../docs/pump-samples/v2/two-minutes.csv)，不改参考程序 |
| #140 已关闭 | `82d1a1c`、`7ecc78e`、`fdbc947` 经 #190 的 `f05d052f527fe799f65860e6b61eaa3cc96ed526` 合入。使用同版 SDK、PlanningProcess、PluginClassLoader、SamplingChecks 和原件兼容探针 |

两个合入提交的 `git merge-base --is-ancestor <提交> HEAD` 均返回 0。GitHub 插件需要重新认证，改用 gh issue view 核实三份正文和状态。提交代码时 Git 报共享 packed-refs.lock 已存在，未改动锁文件。分支引用和 HEAD 均回读到上述代码 SHA，父提交为开工基线，工作区干净。

Windows 11 amd64，Temurin 17.0.19+10，Maven 3.9.10，Python 3.11.9，平台 0.1.0-SNAPSHOT。清单 1.1-candidate，规划协议 node-planning-v1，配置取两个 1.0.0 包内的 gewu:example，见[判断](package/named-condition.example.json)及[分流](package/condition-route.example.json)。没有服务配置、存储或外部凭据变动。

## 复跑

从 `platform/` 执行。包服务静态探针读取本轮测试类路径，独立运行，不启动服务。

```powershell
mvn -B -ntp -pl operator-examples/condition-routing,operator-examples/group-temperature-alarm,operator-examples/field-calculation,execution-plan -am verify
mvn -B -ntp -pl operator-examples/condition-routing -am test "-Dtest=ConditionTest,ArchiveTest" "-Dsurefire.failIfNoSpecifiedTests=false"
Get-FileHash operator-examples/condition-routing/target/packages/*.zip
$dir = 'build-support/local-integration/pump-samples/v2'
python -B -X utf8 "$dir/reference.py"
python -B -X utf8 -m unittest discover -s $dir -p test_reference_v2.py -v
Get-FileHash plugin-verifier/src/test/resources/compatibility/periodic-asset-2.0.0.zip,operator-examples/field-calculation/target/packages/periodic-asset-2.0.0.zip
Push-Location plugin-verifier
java -cp "target/runtime/*;target/runtime/lib/*" src/test/resources/compatibility/LegacyRuntimeProbe.java
Pop-Location
mvn -B -ntp -pl package-service -am test "-Dtest=StaticPackageValidatorTest" "-Dsurefire.failIfNoSpecifiedTests=false"
Push-Location .
$report = [xml](Get-Content -Encoding utf8 -Raw package-service/target/surefire-reports/TEST-*StaticPackageValidatorTest.xml)
$classpath = ($report.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
Set-Location operator-examples/condition-routing
[IO.File]::WriteAllText((Join-Path $PWD 'target/validator.args'), '-cp "' + $classpath.Replace('\','/') + '"')
java '@target/validator.args' src/test/resources/ValidateArchives.java
Pop-Location
```

未筛选测试的定向 verify 于 16:16:48 通过，contracts 28、operator-sdk 18、contract-json 82、plugin-verifier 31、execution-plan 45、field-calculation 7、group-temperature-alarm 8、condition-routing 7，共 226 项，失败、错误、跳过均为 0。包服务另跑 StaticPackageValidatorTest 35 项通过。两条指定测试的命令只允许未含选中类的依赖模块为空，核对实际执行数。16:17:45 代码提交后重跑新增 7 项通过，重建摘要相同。C72 独立脚本本地与外部两份冻结来源各 12 例一致，中断各 8 笔，两分钟各 116 笔。Python 16 项通过，串泵、漏一笔再重复另一笔、错窗均报预期首差。

| target/packages 制品 | 字节 | SHA-256 | 静态校验 |
| --- | ---: | --- | --- |
| named-condition-1.0.0.zip | 30906 | `d4d70c753b9fbe597a5ec6efaa1745fc7b2e3334eb5607d9b84114ab7bc00d75` | STATIC_OK |
| condition-route-1.0.0.zip | 16100 | `f2bfef9016c87b9c1173258967b4fdb125f07e33fd044e9c593703d54a247bc9` | STATIC_OK |

## 预期与实测

[回调断言](src/test/java/io/gewu/examples/conditions/ConditionTest.java) · [精确包与隔离加载](src/test/java/io/gewu/examples/conditions/ArchiveTest.java) · [静态探针](src/test/resources/ValidateArchives.java)

| 预期 | 实测 |
| --- | --- |
| [边界表](package/boundaries.csv) 使用严格高于 85、低于等于 80，缺测不得当成正常 | 85 两项假，85.04 高温真，80.01 两项假，80 和 0 可恢复。缺测两项 UNKNOWN。75 且成员不足时温度均未知，shortage 真。重开两套隔离加载器，每轮 11 笔主路、11 笔各唯一旁路，重演逐笔相同 |
| 同值、同刻更新和窗口、质量、版本不丢 | U01 两次 90 均保留，U02 独立。完整流保留原 payload 字段、键、时间、质量、UPSERT 版本，旁路保留来源键和版本，逐条通过 EventRecordJsonCodec。第 75 秒 84.5 和 79 依次得到假/假、假/真 |
| 旧关联与缺测、过期、组合 | 用原 LatestAssociation.Planner 的输出契约和受控缺测记录，质量 UNKNOWN 时成员不足仍真。截止点等于事件时间报 EXPIRED/end，晚一秒有效。假与未知为假，真或未知为真，未知取反仍未知 |
| 中断时须保留两次取消依据 | 按 v2 的 8 条采样，0、50、100 秒高温真，40、150 秒双未知，120 秒双假，130、170 秒恢复真。110、200 秒为告警计时动作，不向无状态判断伪造采样 |
| 配置与连线失败可定位 | K 常量定位 /conditions/0/all/0/unit，K 输入契约报 FIELD_UNIT_MISMATCH 和 meanTemperature。错误判断名报 FIELD_MISSING 和 condition_absent。完整输入要求对 out 匹配，对 matched、unmatched、unknown 均报 EVENT_INCOMPATIBLE。改选 cool 后 80 走 matched。使用真实 PlanningContractChecks 与受控告警输入要求 |
| [静态重叠](package/static-conflict.json) 拒绝，[动态冲突](package/dynamic-conflict.json) 保留证据 | 85 两侧均包含时报 /exclusive。开区间 (85,86) 对 INT32 无重叠，对 FLOAT64 拒绝。t=86、limit=87 双真时输出 hot/cool 和一次 CONDITION_CONFLICT，不在本节点更改开关 |
| 仅接受支持的组合 | 两包各自从 ZIP 提取 JAR，在子 JVM 发现和解析成功。显式 PORT_DISCOVERY_V1、STAGE_EXCHANGE_TIME_V1，无状态。仅有按键状态与旧定时能力不能替代阶段时间，返回 PLANNING_CAPABILITY_MISSING 且无节点。删除、撤回、不完整 UPSERT、互引和重名均拒绝 |
| 旧包兼容 | periodic-asset 2.0.0 固定原件和重建 SHA-256 同为 `369f271c604584cfd0a9d7c8c090ec802253d880cdb35bf47e0fc9746b3c4478`。发行目录 SDK 指纹 `070831e7cba1bb7c73339eefa3638fd4c4ae84d33784952a8d4ed9cd7ec0c2e1`。原件 ENTRY_OK，副本改字节 JAR_INTEGRITY，错 SDK 为 SDK_BINDING，各次均释放加载器且残留线程 0 |

## 联调缺项

范围为新模块及父 POM 的模块登记。隔离子进程只做节点规划，回调在本地隔离加载器或单测中执行。静态核验没有上传或发布。未跑全量 reactor、实际 Worker、持久化接管、浏览器、代理及性能场景。

同候选需 C92 按[接线说明](README.md)从 out 接收完整变化，误接 matched 须在真实预览定位受阻边。用 v2 中断案例核对 40 秒取消、50 秒重计、110 秒触发、150 秒仅取消恢复、170 秒重计、200 秒同告警恢复，并核对双真保持开关、重放去重。FE22 复看错误单位、具体边、未知原因和时间轴。目标宿主另需核验精确包和时间能力并做中断恢复，等待协调端集成与主线回归，议题保持开放。
