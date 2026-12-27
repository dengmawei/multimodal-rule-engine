# SDK 双时间域与受管状态验证 · #140

2026-12-27，北京时间。仓库 `dengmawei/multimodal-rule-engine`，独立分支 `dengmawei/m3-c77-sdk-time-state`。启动时工作区干净，无同名远端分支，HEAD 与远端 main 都为 `04bd3a4ceb4551ecc1b81d8780301d3c348f6c0f`。GitHub CLI 核对 #140 开放，前置 #136 已关闭。C74 交付 `9e3e5bead381f782f3693360fcdb278b6b2bd5fd` 已通过 #187 的 `bd615e588decdce776e8d1981d8c94adc9c8ed19` 合入，祖先检查通过。代码和固定样本提交 `82d1a1c96a3a4d6bada2b156fceea2fb4b65350d`。本记录与发行包复测程序另行提交。尚无本任务集成提交，留给协调端在同候选联调后记录。

## 复跑和制品

Windows 11 amd64，Temurin 17.0.19+10，Maven 3.9.10，平台 `0.1.0-SNAPSHOT`，规划协议 `node-planning-v1`，清单 `1.1-candidate`，Java 17。无服务配置调整，无外部凭据。示例使用包内固定清单，受管测试使用 `ManagedPlanner`、`public-value-json` 版本 1 和[固定组合预算](../operator-sdk/managed-callbacks.md)。在 `platform/` 下执行，前两条范围有交集。

```powershell
mvn -pl plugin-verifier,execution-plan,operator-examples/field-calculation -am verify -B -ntp
mvn verify -B -ntp
Get-FileHash plugin-verifier/src/test/resources/compatibility/periodic-asset-2.0.0.zip,operator-examples/field-calculation/target/packages/periodic-asset-2.0.0.zip
Set-Location plugin-verifier
java -cp "target/runtime/*;target/runtime/lib/*" src/test/resources/compatibility/LegacyRuntimeProbe.java
```

- 改 SDK 前在开工基线上运行 `mvn -pl operator-examples/field-calculation -am verify -B -ntp`，08:13:39 通过。把其中一个原件固定为[周期关联 2.0.0](src/test/resources/compatibility/periodic-asset-2.0.0.zip)（25,076 字节）。SHA-256 为 `369f271c604584cfd0a9d7c8c090ec802253d880cdb35bf47e0fc9746b3c4478`，与[原包记录](../operator-examples/field-calculation/verification.md)、变更后重建包一致。隔离加载测试直接读固定原件。
- 既有 SDK 类中仅 `OperatorContext.java` 有变动。用 `git show 04bd3a4:platform/operator-sdk/src/main/java/io/gewu/platform/sdk/OperatorContext.java` 取原接口，`javac --release 17 -encoding UTF-8` 以 contracts 和 operator-sdk 的 target/classes 为类路径编译到独立目录。对新旧 OperatorContext、CallbackView、Kind 分别运行 `javap -public -s`，差异仅为新增默认方法 `ManagedTime managedTime()` 及描述符，原 TimerAccess、TimerAware 和 TimerEvent 源文件未变。
- 本轮 `target/runtime` 内 contracts、operator-sdk、plugin-verifier 三个 JAR 的 SHA-256 依次为 `f540d2310b67a310940a125a2b24a1795db6a422f1d9d74d16fa77610c1cf877`、`d95937e46a93cb8818a060e72247264b8f9c25cfddfe26e5b57152ae0de5f443`、`b684b4b00aef31248b59ff577195f2c924860d112e20bca9c588a4e51f6002b4`。发行目录 HostFingerprint 为 `sha256:2ed1eaba663ea4dd120f8d540fcc813c7b9ae890d94b6f3acd7f7b8a5c4d2030`。它绑定本轮 SDK 和 contracts 文件字节，重新打包应重新核对。
- 首次新增规划夹具编译因 JDK 与平台 Manifest 同名失败，改成显式导入 JarEntry、JarOutputStream 后复跑。08:22:35 定向构建 197 项通过，contracts 28、operator-sdk 15、contract-json 82、plugin-verifier 31、execution-plan 34、field-calculation 7。随后增加工作集入口校验与 3 项 SDK 测试，以下以补测结果为准。

- 08:32:59 首轮全量构建失败。新增默认方法 time() 遮蔽了 GroupAlarmTest 宿主调用的外层 time(long)，编译器报告第 291、296、305、320 行实参不匹配。兼容修复提交 `7ecc78ec29cea6823df264a93f9ffd340ea26b90` 把新增入口改为 managedTime()。未修改旧告警源码或测试，单独 javac 编译已通过。08:36:12 使用修复后发行目录复跑下表三种装载情形。

- 08:42:46 修复后全量 mvn verify 通过，23 个模块共 1,024 项，失败、错误、跳过均为 0。含 contracts 28、operator-sdk 18、contract-json 82、plugin-verifier 31、execution-plan 34、package-service 217、workbench-service 177、worker-service 107、旧 GroupAlarmTest 8 项和 build-verification 58 项单测及 7 项发行检查。覆盖新增 12 项用例和原有消费方，未启用外部环境专项 profile。推送前再次读取远端 main，仍为开工基线。

## 验收对照

| 验证入口及预期 | 实际观察 |
|---|---|
| [ManagedCallbacksTest](src/test/java/io/gewu/platform/verifier/ManagedCallbacksTest.java) 同名状态按节点和业务键隔离 | left、right 分别交错使用 U01、U02，得到 4 份 latest，读回 0、1、2、3。跨节点传帧和借描述符均拒绝，缺失、NullValue 和 0 可区分 |
| 窗口与 MAP 边界 | 9999 和 10000 毫秒进入不同命名空间，伪造边界、未选窗口和第 17 个并存窗口被拒绝。清除释放容量。MAP 按 a、b 分页，替换不增项，错误键、第三项和 UTF-8 编码超限均拒绝。异常后原帧未被覆盖 |
| 回调资源失效 | 当前键视图、时间、窗口、分页及输出在异线程、退出后和新一轮同键回调均抛 IllegalStateException。声明句柄可在回调间复用，但在无回调时不可读写 |
| C74 [待处理动作](../contract-json/src/test/resources/runtime/v2/commit.json) 及 [v1 采样](../contract-json/src/test/resources/runtime/v1/event-2.json) | 时钟 20000、已发布 W 10000 时仅运行时钟动作 15000 到期。候选 W 到 20000 才结算原事件动作，仍能看到上轮写入的零值。P001 采样组写 MAP 后新适配器读同一工作集，事件到期可删除并续订，代次 2 |
| 同槽双域、重设、取消、失败重演 | 运行时钟重复取消后重设，过时代次无回调。5000 时 W 仅 3000，运行时钟到期异常后以原帧重演仍读到旧值，成功后保留事件动作。运行时钟专用节点不能登记事件动作 |
| [ManagedFrameTest](../operator-sdk/src/test/java/io/gewu/platform/sdk/ManagedFrameTest.java) 工作集边界 | 外来状态、超条数、错误动作时间域、代次和进度回退被拒绝。相同窗口等待与定稿身份相同，另一个分支不共用 |
| [ManagedPlanningTest](src/test/java/io/gewu/platform/verifier/ManagedPlanningTest.java) 真实子 JVM 规划及清单复核 | 完整 `MANAGED_CALLBACKS_V2.EVENT.DUAL.VALUE.WINDOW.MAP` 通过。分拆两种时钟为 MANAGED_COMBINATION_MISSING，工厂无具体回调为 MANAGED_CALLBACK_REQUIRED，包漏声明为 MANAGED_DECLARATION_MISMATCH。LIST、预算溢出、新旧混用和多选组合均阻断，拒绝响应没有节点 |
| [VerifierProcessTest](src/test/java/io/gewu/platform/verifier/VerifierProcessTest.java) 与[发行包复跑](src/test/resources/compatibility/LegacyRuntimeProbe.java) | 原摘要返回 ENTRY_OK，构造 2 个入口。副本追加 1 字节为 JAR_INTEGRITY，错误 SDK 为 SDK_BINDING，均构造 0 个入口。三个结果均已关加载器，残留线程 0 |
| 旧包原有行为 | FieldSemanticsTest 原周期样本仍按事件时间取值，压差依次为 0.75、0.85、0.85、0.85，到 25 秒停止并报告 STALE_FIELD。业务测试使用既有示例夹具，发行包子进程仅做装载检查 |

## 范围和接线

此次仅修改 operator-sdk 和 plugin-verifier。复用 C74 原向量与公有值编码，测试内存候选、虚拟时间、隔离子进程和本机打包。采样与时间跨回调复用的是受控工作集，未声称完成持久恢复。未调整现有 Worker 状态所有者限制，未启用任何正式环境的能力令牌。

同一候选后续需由 C83 按冻结计划接入回调与真实时钟调度，按序穿插更新、取消、进度及截止标记。C84 验证存储、接管、状态编码、动作载荷和代次恢复。C87 核验实际包、目标能力、资源配额和组合准入。下游包和工作台沿用[接口说明](../operator-sdk/managed-callbacks.md)复测。未跑新组合的真实 Kafka、Redis、跨 Worker 重放、浏览器、代理或容量场景。待协调端联调、合入和主线回归后再签收。
