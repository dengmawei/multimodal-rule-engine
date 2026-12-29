# 四点实测功率接入分钟积分功能回归 · #179

2026-12-29，工作区 `m3-c107-shared-load`，分支 `dengmawei/m3-c107-shared-load`。开工时仓库为 dengmawei/multimodal-rule-engine，工作区干净，HEAD、本地 origin/main 与远端 main 均为 `7d4535ee67ec6365f5b6e6f0b8ef880f1322f9ef`。代码提交 `de0c8bc527944c0e39ae9fffab5bc039e6bf6ac0`。仅交付功能子项，未集成、冻结或签收原议题。

## 接线和证据范围

旧 [PowerHostIT](../src/test/java/io/gewu/platform/worker/ingress/PowerHostIT.java) 用单点测试解码器验证半小时积分。已有工作台 `POWER` 表单的积分默认窗口为 1800000 ms，`ScenarioInputs` 推导输入契约，`ScenarioPlanning` 并未批准功率来源。现有 `WindowPublication` 与控制端入口也没有功率运行分支。未改这些接口、班日计量和积分算法。

新 [PowerGraphIT](../../../worker-service/src/test/java/io/gewu/platform/worker/ingress/PowerGraphIT.java) 以 [PowerGraphFixture](../../../worker-service/src/test/java/io/gewu/platform/worker/host/PowerGraphFixture.java) 装配两个实际 ZIP。按 [接线说明](../README.md) 冻结 v2 多角色快照，编译并回读独立功率计划，使用 Worker 正式取材、装载、入口去重、按设备重排、可信进度和积分定时回调。测试使用本机回环取材夹具、模拟目录回执与授权、内存入口日志和受控进度证明。未启动服务栈或代理。

- [原始输入](../../../build-support/local-integration/pump-samples/v2/two-minutes.json) 使用仓库 v2 样本。两种映射分开复跑，D1、D2 对应 D101、D102，iot-801、iot-802 对应 gateway-1、gateway-2。属性分别为 inlet/outlet/temp/power 和 p_in/p_out/de/kw。每轮同一分区从位置 0 顺序接管 50 报。测试使用固定接收与接管时刻以区分采样时间。
- [独立预期](../../../docs/pump-samples/v2/two-minutes.csv) 取四行 energy，按设备和窗尾逐行核销，仅核对功率。每轮 [0,120) 秒 48 报，另有 120 秒两报留在后窗。每条原报重交一次均未重复提交。两轮分别得到下表结果，不能合并计量。
- 两个包均为 1.0.0。来源包 SHA-256 为 `aa6d0a16cefc8d0ab566bf9b835c5e13aeed528e5f68158ff9a2aa9eff839c3e`，积分包为 `e42a1e8bdf24e1c5086a1aa5bdbc46b7eb8541f52c23b524b75edf49e05824d1`，与既有积分归档一致。

| 设备 | 相对窗口（秒） | 独立预期 kWh | 本地映射实得 kWh | 外部映射实得 kWh | 末笔采样 / 有效截止（秒） |
| --- | --- | ---: | ---: | ---: | --- |
| P101 | [0,60) | 1 | 1.000000 | 1.000000 | 55 / 70 |
| P102 | [0,60) | 1 | 1.000000 | 1.000000 | 55 / 70 |
| P101 | [60,120) | 1 | 1.000000 | 1.000000 | 115 / 130 |
| P102 | [60,120) | 1 | 1.000000 | 1.000000 | 115 / 130 |

全覆盖项均为 GOOD，confirmed 和 full 相同。每窗 60000 ms，无缺口。每条结果的 sampleId 等于对应设备末笔原报采样组，四个动作触发身份互异。第一个设备证明不推进另一个设备。第 115 秒迟到改值被判 LATE，无输出。

| 异常或边界 | 实得 |
| --- | --- |
| 0 秒报 60 kW，60 秒提前到报 120 kW，仅有两笔，寿命 15 秒 | 进度到 59 秒无输出，到 60 秒只确认 0.250000 kWh，边界报保留。下一窗只确认 0.500000 kWh。均缺 45000 ms，EXPIRED，full 为空 |
| 第 10 秒非实测刷新，第 66 秒实测坏点 | 第一窗只覆盖 15000 ms，确认 0.250000 kWh。第二窗从 60 秒覆盖到 66 秒，确认 0.100000 kWh，BAD_SAMPLE。两窗均 UNKNOWN，full 为空 |
| 拒绝路径 | 缺可信进度、证明无权、分支寿命变化、原文摘要不符、同位置改值、错字段和逐报标志缺失均拒绝 |

## 复跑与失败记录

Windows，Java 17.0.19，Maven 3.9.10，平台 0.1.0-SNAPSHOT。在 platform 目录使用已缓存依赖。首条命令生成当轮来源和积分 ZIP，第二条读取这两个包。选测参数仅允许依赖模块没有同名测试，需核对目标类实际运行数。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$common = @('-B','-ntp','-o','-gs','build-support/maven-central.settings.xml',
  '-s','build-support/maven-central.settings.xml','-Dmaven.repo.local=D:/repo',
  '-Dsurefire.failIfNoSpecifiedTests=false','-am','test')
$mod = 'operator-examples/power-integral'
mvn @common -pl $mod '-Dtest=io.gewu.examples.power.ArchiveTest,PowerIntegralTest'
mvn @common -Ppower-host -pl $mod '-Dtest=PowerHostIT,PowerGraphIT,BranchTimelineTest'
mvn @common -pl worker-service '-Dtest=PowerGraphIT,BranchTimelineTest'
Get-FileHash "$mod/target/packages/*.zip","$mod/verify/*.zip"
```

首轮 Worker 测试编译因新夹具遗漏 SDK StateDescriptor 导入中止。补导入后，外部迟到报误用本地字段，收到 declared property missing，Worker 当轮 13 项有 1 项错误。修正迟到报字段并保留错字段拒绝用例。最终 ArchiveTest 3 项、PowerIntegralTest 8 项、PowerHostIT 3 项、PowerGraphIT 5 项、BranchTimelineTest 8 项通过，均无失败、错误或跳过。补充来源阶段复核和冲突断言后，末轮 Worker 13 项通过，重复项不累加。

代码提交时 Git 提示共享 `packed-refs.lock` 已存在。未操作共享锁，提交返回成功，回读分支与父提交相符。

## 未覆盖

仅验证一个物理来源分区、四个 FLOAT64 点及 IMPORT 路径。无标志原报依赖来源方明确承诺为合格实测，逐报质量模式仍需与实际登记方核对。工作台发布、控制面授权及会话、真实上游证明与 Kafka 持久接管、输出原批提交和目标实效、五图共跑、55 秒故障恢复、浏览器及代理均未验证。C104 保持暂停，未执行联调、性能计时、负载、优化或全量验证。C105 候选前置及原议题联验仍待后续处理。
