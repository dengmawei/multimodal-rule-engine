# 第 55 秒中断后跨首窗重开 · #179

基线 `75448c94`，隔离回归源码 `2b8335b2`。本轮仅做源码与静态检查，**未编译，未执行重开测试**。[上次通过的九项](pump-time-verification.md)只覆盖中断前的版本，不能作为本次回归通过的依据。

M3《五大业务场景联验与性能验收》第 67 行要求在第 55 秒提交后中断 Worker，跨第 60 秒按原顺序恢复，再独立验证一次触发回执丢失。本次只覆盖其中可以在隔离宿主观察的缓冲恢复和回调顺序，先把提交、进度和外部回执的缺口列清。

## 切点和状态所有权

| 层次 | 在 s24 后、第 25 行 progress 前核对的内容 |
| --- | --- |
| 接管 | [清单](../../build-support/local-integration/pump-samples/v2/two-minutes.json)前 24 报共 12 个同刻对。s23、s24 均在第 55 秒。按[资产](../../build-support/local-integration/pump-samples/v2/assets.json)映射，本地分区 0 的 D1、D2 最后位置为 23、24，next 为 25。外部分区 2 的 iot-801、iot-802 最后位置为 823、824，next 为 825 |
| 缓冲 | 同一原报在窗口分支各泵排队 12 条，在机组分支排队共 24 条。两份视图来自同一组 24 个原位置。没有通过截止或联合进度，节点尚未消费，未登记动作、未生成均温或告警。此处恢复的是待处理读数，不能声称恢复了已经运行 55 秒的计时器 |
| 提交 | 临时卷只保管原输入和候选镜像，索引由测试持有。没有控制库原意向、固定会话写权、Kafka 事务日志或原批查证，无法认定 s24 已提交 |

## 重开用例待验证的行为

[PumpTimeReopenTest](../../worker-service/src/test/java/io/gewu/platform/worker/host/PumpTimeReopenTest.java) 的 localAfterS24 和 externalAfterS24 分别执行三次独立装配。每次重新读包及配置，取独立单角色温度快照，创建时间线、插件加载器、算子和宿主。中断组关闭全部资源后只传临时目录。重开组结束后才运行同版不中断对照组。

1. 每个位置只归档一条含完整原文的 EventIngress.Taken。RuntimeArchive 按摘要保存实际编码字节。两个分支由 EventStateCodec.of 编码工作集。测试摘要绑定机组快照、分区、有效期、节点包、配置与资源上下文，不能用作正式计划指纹。
2. 重开时按原索引逐条读回并检查规范编码。[PumpTestTimeline](../../worker-service/src/test/java/io/gewu/platform/worker/ingress/PumpTestTimeline.java) 用原物理位置、初收、接管时间和原文恢复 BranchTimeline。核对两分支重新派生的帧，不再向计算宿主投递前 24 报。缺件时不从清单重建缺失输入。
3. [PumpTimeOperators](../../worker-service/src/test/java/io/gewu/platform/worker/host/PumpTimeOperators.java) 用 EventStateCodec.read 和 Image.restore 还原镜像，校验归属、分支、队列、控制前沿、每条待处理帧及计入的字节数。两个候选都一致后才安装。反例涵盖索引少一条、同为第 55 秒的两份原件交换顺序、告警误用窗口镜像、原索引完整但 s24 正文不可读。均要求新宿主保持空状态且没有输出。
4. 测试时钟移到第 61 秒，仍无设备进度。按独立测试表分别推进两台设备，第一台不能排空机组。第一个逻辑前沿仍为 60 秒。不中断组在 60002、60003 毫秒记录进度，60007 毫秒记录两泵截止。重开组分别在 61000、61001 毫秒记录进度，61001 毫秒记录截止。两组窗口计划时刻均为 60004 毫秒。时间均相对原样本起点，所有记录均为测试输入。没有现场签发，也不从设备采样时间、空轮询或中断时长推算进度。
5. 两组使用[同一组业务断言](../../worker-service/src/test/java/io/gewu/platform/worker/host/SharedPumpTimeTest.java)，按第 25 行起的原顺序处理余下动作和报文。比较全部前缀摘要、50 个机组快照和判断、4 个成员输出、2 个同窗输出、2 个告警转换、每次控制后的待执行动作和终态。要求窗口结果身份和触发身份唯一，告警沿用同一 episodeId、不同 eventId。第 60 秒依据 s24 触发，第 75 秒保留 84.50 和 79.00 ℃ 两次过渡，第 105 秒依据 s42 恢复，均在同刻下一报前结算。两窗预期 90 和 81.75 ℃，s49、s50 仍属下一窗，135 秒告警证据到期。详见[独立预期](../pump-samples/v2/two-minutes.csv)。

## 正式路径和最小缺口

- EventPartition 重开从 RuntimeJournal 的已确认头逐一核查计算帧、布局、镜像、动作与输入、交接原件。EventPump.run 先走 EventIngress.restore，然后通过 remaining 校验已消费原批并仅补未消费交接。本测试没有这些提交和交接凭证。
- AlarmPump.run 按 AlarmIngress.Taken 重建位置，AlarmSource.take 的 replay 路径逐条还原机组最新读数与未决队列，再对齐进度标记和各阶段已消费的原批。正式告警在来源层缓存未封闭原报。本测试将告警队列留在有序 ManagedTimeHost 的测试适配层，复用真实算子和时间回调，没有进入要求已确认交接的 confirmed。
- 正式验证需要相同原图、原命令、分区、会话代次、绑定和写许可下取得 s24 提交头及原件，再以独立可信设备证明和合法截止续读。前段未知只查原段。原 32 报跨度和窗口单截止限制仍在，整份 48 加 2 跨段运行还需[已列出的续段边界](pump-time-boundaries.md)。本轮未改协议或放大限额。
- **进程退出**需要独立 Worker 进程、真实持久日志和许可隔离验证。本次是测试内有序释放对象后重新装配。**触发回执丢失**需要另一路独立目标记录、原尝试查证和生效去重，还要核对实际接收时间。未注入该故障。真实缺测、告警计数、五图联验及性能均未覆盖。

## 静态核对和待放行复跑

已用 Python 标准库只读核对 JSON、CSV、原位置及控制顺序，原件摘要与[来源记录](pump-source-mapping.md)一致。检查四份 Java 源码的括号配对、恢复入口无重复投递、两份候选均先核后装和 Git 空白。提交时遇到已有共享 packed-refs.lock 提示，未清锁，已核对提交及父提交。本轮未启动 Maven、JVM、Kafka、服务、浏览器或 C104。

另行放行后使用 Java 17，进入 platform，按[前项复跑步骤](pump-time-boundaries.md)核实预热缓存与仓内配置，先串行定向归档，再将 Worker 选择器扩为以下三个测试类。保持离线和两项显式配置。

```powershell
$settings = (Resolve-Path -LiteralPath build-support/maven-central.settings.xml -ErrorAction Stop).Path
$repo = (Resolve-Path -LiteralPath $env:REPO -ErrorAction Stop).Path
mvn -B -ntp -o -gs $settings -s $settings "-Dmaven.repo.local=$repo" '-Dsurefire.failIfNoSpecifiedTests=false' -am test -pl worker-service '-Dtest=PumpChannelLimitsTest,SharedPumpTimeTest,PumpTimeReopenTest'
```
