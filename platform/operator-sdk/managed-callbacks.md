# 双时间域与受管状态

[组合声明](src/main/java/io/gewu/platform/sdk/ManagedProfile.java) · [回调适配器](src/main/java/io/gewu/platform/sdk/ManagedCallbacks.java) · [单键工作集](src/main/java/io/gewu/platform/sdk/ManagedFrame.java) · [运行契约](../contracts/runtime-v2.md)

## 包和计划

旧包继续使用 `OperatorContext.timers()` 和 `TimerAware`，只按事件时间触发。原 `TimerEvent`、`WatermarkAware`、规划记录及其线格式均不变。新方法 `managedTime()` 默认拒绝。旧包原文摘要与宿主 SDK 指纹分别核验，切换 SDK 后需对原包重新核验，禁止替换旧包或绕过指纹检查。

新包工厂的 `create` 返回包内具体算子类，类同时实现 `Operator` 和 `TimerAwareV2`，采样组入口使用 `SamplingGroupOperator` 和原 `@SamplingEntry`。一个实例只接受一种输入入口和一种到期接口。规划子进程通过类型检查，无需调用工厂。参考[测试包](../plugin-verifier/src/test/java/plannerfixture/ManagedPlanner.java)。

```java
var profile = new ManagedProfile(ManagedProfile.Entry.EVENT, ManagedProfile.Clocks.DUAL,
    Set.of(ManagedProfile.Storage.MAP, ManagedProfile.Storage.WINDOW, ManagedProfile.Storage.VALUE));
var required = Set.of("KEYED_STATE_V1", profile.capability());
```

| 环节 | 要求 |
|---|---|
| 包清单 | `providedCapabilities` 列出工厂实现的完整组合，例为 `MANAGED_CALLBACKS_V2.EVENT.DUAL.VALUE.WINDOW.MAP`。原 `requiredCapabilities` 声明 `KEYED_STATE_V1`。采样入口还在两处声明 `SAMPLING_GROUP_V1` |
| 解析节点 | `requiredCapabilities` 选择唯一组合，含原按键和适用的采样能力。允许 `PORT_DISCOVERY_V1`。入口为 EVENT 或 SAMPLING_GROUP，时钟为 EVENT_TIME、RUNTIME_CLOCK 或 DUAL，状态后缀按 VALUE、WINDOW、MAP 顺序由实际描述符确定 |
| 预览与装载 | 目标只在验证输入与到期都可读写、整批恢复和预算后才在 `availableCapabilities` 提供相同组合。校验器父子进程复核节点，包服务通过 `SamplingChecks.nodeMismatch` 对照清单。缺少组合拒绝，不从两个单时钟、旧 MAP 或旧定时能力推断。SDK 不为任何环境自动开启组合 |
| 发布与接管 | 宿主重新核对精确包、配置、键与时间规则、状态格式、目标组合和资源。事件时间还需可信进度，运行时钟需可靠截止动作。试算及正式 Worker 各自提供证明 |

本版采用固定的有界配置。每节点每业务键最多 16 个状态描述符，VALUE 每格 1 项，每个窗口状态预留 16 个同时打开的窗口。每个 MAP 最多 256 个字符串键，按 Java 字符串自然顺序分页。所有描述符的字节上限按预留格数相乘后合计至多 16,384 字节。只支持保留型 `public-value-json` 版本 1，业务过期和窗口释放由算子按冻结规则显式处理。LIST、带命名空间的 MAP、自定义编码、异步和混用旧定时能力均拒绝。每键最多 64 个待处理动作，每个载荷带类型编码后最多 16,384 字节，宿主还需核算整分区的动作、元数据与恢复预算。

## 宿主接线

1. 按稳定空间、运行、阶段、节点及 `RuntimeCommit.BusinessKey` 取 `ManagedFrame.Owner`，单键串行。新起点使用 `empty`。恢复前由宿主核验原包、工作集编码、摘要、输入位置、可信进度和权属。不能把缺失的恢复材料当作新起点。物理分区与写权代次不进入状态地址。
2. 构造 `ManagedCallbacks`，只将 `context()` 传给工厂。宿主实现 `Host.encodedBytes`，按 schema 校验并返回规范 UTF-8 字节数，空 schema 仅指带类型的动作载荷。参考[受控宿主](../plugin-verifier/src/test/java/io/gewu/platform/verifier/ManagedCallbacksTest.java)中的 `PublicValueJsonCodec`。窗口解析按冻结分支和业务毫秒返回原 `RuntimeWindow`，同一分支只能绑定一套窗口规则。
3. 按选定入口调用 `onEvent` 或 `onSamplingGroup`。传入原工作集和本轮固定的 `Observation`。已发布 W、候选 W 和运行时钟分别保留。按键重分区时，宿主选择实际业务键，不能直接用原事件的实体键替换它。
4. 算子可在 `open` 缓存声明的状态句柄。窗口 VALUE 声明 `ManagedTime.WINDOW_NAMESPACE`，用 `value.inNamespace(ManagedTime.namespace(context.managedTime().windowFor(eventMillis, branch)))` 取当前窗口视图。分支、起点和终点确定窗口，进度或定稿不改变地址。缺失、显式空值和数值零分开。当前视图、时间句柄、窗口句柄、分页和输出收集器仅对原线程原回调有效。
5. 以 `(slot, domain)` 替换或重复取消。用途跨窗口时槽名应包括稳定窗口身份。登记使用单键单节点递增代次，取消或消费后保留高水位。宿主按运行契约的时序交错投递，在对应位置调用 `onTimer`，适配器核对原动作和到期条件。事件时间使用当轮正在结算的候选进度或已发布进度，运行时钟使用固定观测。单次登记的 occurrence 为 1，下一次周期应按原计划重新登记。等待全部同刻读数仍须 W 严格大于该时刻，不能从窗尾到期推定业务覆盖。
6. 回调结果只是不可变候选。后续同键回调以它为输入，整批提交前不得对外发布。回调失败丢弃候选与本批输出。结果未知时冻结原批并查证，不能把内存回调成功当作已提交。生产持久化还需保存载荷和代次高水位，不能单靠 pendingActions 重建。SDK 不负责调度、存储或授予写权。
