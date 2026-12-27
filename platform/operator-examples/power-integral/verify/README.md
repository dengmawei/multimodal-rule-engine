# 功率时间积分与有效覆盖 · #163

2026-12-27 北京时间。dengmawei/multimodal-rule-engine，工作区 m3-c94-power-integral，分支 `dengmawei/m3-c94-power-integral`。起点干净，HEAD 和远端 main 同为 `04a4e203aac0efa2c2653b6aafc88e77526b0617`，无同名远端分支。代码、测试和逐段预期 `247dbdb0cb8f9183c509c30e5ab52b3e47483355`。证据提交可在仓库根执行 `git log -1 --format=%H -- platform/operator-examples/power-integral/verify/gewu-power-integral-1.0.0.zip` 查得。17:29 回读远端 main 已到 `9ab5eff90dbcf04e519a948e8b879f738616951b`，新合入的 #205、#206 未修改本包或直接依赖，#206 在父 POM 的其他位置注册窗口模块。未改基线，未集成。集成提交与主线回归待协调端记录。

## 前置和材料

GitHub CLI 确认本议题开放，三个直接前置均关闭。交付与合并提交对开工基线的 `git merge-base --is-ancestor` 全部返回 0。

| 前置 | 交付 / main 合入 | 使用证据 |
| --- | --- | --- |
| #134 | `72953a43767030b94e0ab96084cbfbb4c0735378` / `84d4a2b8c82e83f4c6c3c4853bf9d627791eea4c` | [双来源原报 v2](../../../build-support/local-integration/pump-samples/v2/half-hour.json)、[独立手算](../../../docs/pump-samples/v2/half-hour.csv)和 reference.py |
| #149 | `a89bb319b6bbf08bd067d3643effbbcadc562b04` / `0483a429c5294bcb56c6c62f6918910b8d8aba51` | [受管时间](../../../docs/worker-time/verification.md)的 BranchTimeline、ManagedTimeHost、受管帧和到期动作 |
| #153 | `f59b15d08d60564bcc05c5eb1f68f37aded12b5a` / `13ab954433bf46e39108482af34e28ecc2b0dfc1` | [计划准入](../../../execution-plan/OperatorPlanAdmission.md)的 Proof.capture、OperatorPlanAdmission.compile、精确能力和预算校验 |

Windows 11 amd64，Temurin 17.0.19+10，Maven 3.9.10，Python 3.11.9，平台 0.1.0-SNAPSHOT。包格式 1.1-candidate，Java 17，SDK 与前端桥 1，节点规划 v1，公有值状态格式 1。仅新增算子模块和父 POM 登记，未调整 SDK、服务配置、数据库或 Nacos。运行参数及契约见[接线说明](../README.md)。

[精确 ZIP](gewu-power-integral-1.0.0.zip) 22572 字节，SHA-256 `e42a1e8bdf24e1c5086a1aa5bdbc46b7eb8541f52c23b524b75edf49e05824d1`。内嵌 backend/operator.jar 的 SHA-256 `adb288d75837a1e8dc0035dad459b6d4c8bbc970f49101670f2b56e9708aea92`。隔离规划、包服务和宿主测试使用相同 ZIP。重建时先比较摘要，环境变化后按新原件重验。

## 实际对照

P101 按 10:00 为相对零点，原报 D1 和 iot-801 通过 assets.json 映射。IMPORT，窗口 1800000 毫秒，偏移 0。按 [面积手算表](areas.csv) 对比每次接替和封窗时的累计面积、覆盖毫秒，再核对独立 CSV 的 power 和 short 两组输出。原夹具 primary=meter，积分单独比对，无双计。

| 试验及预期 | 实测 |
| --- | --- |
| 15 分钟，60×5/60 + 90×10/60 + 30×15/60 | 两来源累计面积 18000000、72000000、99000000 kW×ms，覆盖 1800000 ms，confirmed 和 full 都是 27.500000 kWh |
| 10 分钟，末段少 5 分钟，确认 5 + 15 + 5 | 两来源累计面积 18000000、72000000、90000000，覆盖 1500000 ms，缺 300000 ms，confirmed=25.000000，full=null，EXPIRED |
| 窗尾不反填，进度到 10:20 时不得提前发布 | 终值依据 s3 为 10:15，原截止 10:30 / 10:25。10:20 重新编解码时已计至 10:15。10:30 的 s4 只进入下窗，宿主下窗分别确认 11.250000 / 7.500000 |
| 5 分钟窗，4 分钟时实测 60，寿命 10 分钟，刷新和恢复不得续期 | 三窗分别 1、5、4 kWh，覆盖 1、5、4 分钟，均保留第 4 分钟原时刻和第 14 分钟截止。之后状态与动作释放 |
| 净功率 20 与 −60 各 15 分钟，单向负实测拒绝 | NET 为 −10 kWh，netPowerIntegral 被非负区间读取器拒绝。IMPORT 和 EXPORT 负值均失败且无状态 |
| 中断、同刻、零与精度 | 坏点截断后恢复确认 12.5，冲突重投仍缺全窗，实测零可完整覆盖。同值新报续期，挪动持有身份拒绝。3 次 1 kW 各 1 ms 累计后为 0.000001，超量拒绝。40 个 37 ms 窗按独立逐毫秒算法逐一核对有符号面积、覆盖、缺口和完整性 |
| 隔离回调失败 | 注入输出异常，原工作集重演得到同一 22.5 kWh 输出，重复投递已消费代次无输出。错键、逆序、错误偏移或缺少方向均拒绝 |

- [隔离包](../src/test/java/io/gewu/examples/power/ArchiveTest.java) 用实际 JAR 在子 JVM 发现和解析，校验清单与精确组合后由隔离加载器调用。仅给旧时钟、键和 MAP 返回 MANAGED_COMBINATION_MISSING，UPSERT 输入返回 INPUT_EVENT_INCOMPATIBLE。[计划夹具](../src/test/java/io/gewu/examples/power/PowerAdmission.java) 使用真实解析节点、模拟映射源与目录回执。编译按每键 2048 字节、64 个动作预留，缺可信进度、原子恢复、格式分别拒绝 TRUSTED_PROGRESS_REQUIRED、ATOMIC_RECOVERY_REQUIRED、STATE_FORMAT_UNSUPPORTED。
- [真实时间宿主](../src/test/java/io/gewu/platform/worker/ingress/PowerHostIT.java) 测试空间临时信任本轮摘要。MaterialPreparer 与 PackageNodePlanner 走生产静态检查、默认值补齐和两阶段子进程解析。空配置因缺方向拒绝，仅提交 IMPORT 和有效期时解析节点与显式配置完全相同。入口按 0、900、300、1800 秒乱序交接，原始进度证明由夹具提供。STRICT / VERIFIED_MARKER 在 1200 秒保留一条缓冲和一个动作，关闭后新建宿主，从同一个内存 Snapshot 推进，1800 秒只发一条。原快照重演输出一致，已消费切点重交拒绝，1500 秒迟到记录 LATE 且无输出。
- 旧包兼容。原 periodic-asset 2.0.0 的摘要 `369f271c604584cfd0a9d7c8c090ec802253d880cdb35bf47e0fc9746b3c4478`，本轮发行 SDK 指纹 `0a94a5d27b2871905b3ac8bb179dbf7339cd87a550488384a43cee6520bccbd6`。ENTRY_OK 构造 2 个入口，损坏副本和错误指纹各为 JAR_INTEGRITY、SDK_BINDING，构造 0，均关闭加载器且无残留线程。既有 meter-delta 和 time-change 1.0.0 重建与各自归档逐字节摘要一致，三份 ZIP 均通过包服务静态检查，旧计量半小时仍为 5、15、7.5。

## 复跑

在 platform 下使用本机已缓存依赖。测试选择开关只允许依赖模块没有同名测试，专项需确认 PowerHostIT 实跑两项。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$common = @('-B','-ntp','-o','-gs','build-support/maven-central.settings.xml',
  '-s','build-support/maven-central.settings.xml','-Dmaven.repo.local=D:/repo')
$dir = 'build-support/local-integration/pump-samples/v2'
$mod = 'operator-examples/power-integral'
python -B -X utf8 "$dir/reference.py"
python -B -X utf8 -m unittest discover -s $dir -p test_reference_v2.py
mvn @common -pl worker-service,package-service,operator-examples/measurement-change,operator-examples/meter-shift -am verify
mvn @common -pl $mod -am verify
mvn @common -pl $mod -am -Ppower-host test '-Dtest=PowerHostIT' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-FileHash "$mod/target/packages/*.zip","$mod/verify/*.zip"
Push-Location plugin-verifier
java -cp "target/runtime/*;target/runtime/lib/*" src/test/resources/compatibility/LegacyRuntimeProbe.java
Pop-Location
Push-Location $mod
$report = Get-Item ../../package-service/target/surefire-reports/TEST-io.gewu.platform.packages.validation.StaticPackageValidatorTest.xml
[xml]$suite = Get-Content -Raw -Encoding utf8 $report.FullName
$cp = ($suite.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
if (!$cp) { throw 'Missing package-service classpath' }
[IO.File]::WriteAllText("$PWD/target/probe.args", ('-cp "' + $cp.Replace('\','/') + '"'), [Text.UTF8Encoding]::new($false))
java '-Dfile.encoding=UTF-8' '@target/probe.args' ../measurement-change/verify/CheckPackages.java target/packages/gewu-power-integral-1.0.0.zip ../measurement-change/verify/gewu-meter-delta-1.0.0.zip ../measurement-change/verify/gewu-time-change-1.0.0.zip
Pop-Location
```

独立复算双来源 12 组通过，16 项单测通过，三类故意错误均识别首差。17:26:24 上游回归 12 模块 629 项通过，其中 Worker 163、包服务 221、计划 55、既有计量两个模块 27。17:26:27 包服务与宿主专项 2 项通过。17:28:58 新包 verify 7 模块 224 项通过，其中本模块 10 项。各轮均无失败、错误、跳过，依赖测试重叠不累加。环境异常记录：GitHub 插件要求重新认证，改用 gh 确认。一次 ls-remote 连接重置后重查成功。代码提交时 Git 提示 packed-refs.lock 已存在，未动共享锁，回读 HEAD、分支和父提交均正确。

## 仍需联调

本轮不含全仓 verify、实际部署、生产授权目录与对象存储、Kafka 持久接管、目标交付、浏览器、代理或吞吐。FE23 对照单位、方向、空值与单主路径，C101 在同候选用真实输入位置和联合进度，按包摘要、配置、原始身份和计量范围核对。复跑两档寿命及跨窗停机，验证分区日志中的状态、缓冲、动作、源位置和输出责任原子恢复，提交未知先查原批，交付端只确认一次。上述联调和主线回归完成前保留议题。
