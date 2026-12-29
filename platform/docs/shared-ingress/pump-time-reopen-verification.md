# 双泵 s24 缓冲重开验证结果 · #179

2026-12-29，干净的 `63fe76cb9aac015363f900ffc1f20ffa927a9efe` 与原分支远端一致。Java 17.0.19，串行执行两次 Maven，首次均退出 0。Surefire 七个测试类合计 12 项通过，失败、错误、跳过各 0。无初次失败、修复或重跑，未改断言和生产代码。结束后已通知协调端释放独占时段。

**已验证的是未提交的有序缓冲在新宿主中的恢复。** 两种映射都从第 55 秒 s24 后的原件恢复到第 61 秒测试时钟。窗口和告警身份、逻辑时刻与同版本不中断组一致。尚无第 55 秒真实提交或进程退出后的恢复证明。

## 实际执行与复跑

在 platform 目录先按[归档步骤](pump-time-boundaries.md)生成所需 ZIP，再按[重开步骤](pump-time-reopen.md)选择三个 Worker 测试类。两次均先核实预热缓存与仓内配置路径，使用离线模式和显式 -gs、-s 指定 `build-support/maven-central.settings.xml`。未使用本机默认设置。七个 ZIP 逐一核对 SHA-256，均与[上轮归档指纹](pump-time-verification.md)一致。[原清单](../../build-support/local-integration/pump-samples/v2/two-minutes.json)、[资产](../../build-support/local-integration/pump-samples/v2/assets.json)和 [CSV](../pump-samples/v2/two-minutes.csv) 摘要与[来源记录](pump-source-mapping.md)一致。

| 测试类 | 通过数 | 已核范围 |
| --- | ---: | --- |
| window、conditions、fields 下的 ArchiveTest 和 alarm 下的 AlarmArchiveTest | 2 + 1 + 1 + 2 | 来源、窗口、条件和告警的定向归档 |
| [PumpChannelLimitsTest](../../worker-service/src/test/java/io/gewu/platform/worker/host/PumpChannelLimitsTest.java) | 1 | 保留 32 报额度、单次跨度与重复截止拒绝 |
| [PumpTimeReopenTest](../../worker-service/src/test/java/io/gewu/platform/worker/host/PumpTimeReopenTest.java) | 3 | localAfterS24、externalAfterS24、incompleteOrMisplacedOriginalCannotAdvance |
| [SharedPumpTimeTest](../../worker-service/src/test/java/io/gewu/platform/worker/host/SharedPumpTimeTest.java) | 2 | localTimeline 和 externalTimeline 原顺序回归 |

## 原前缀与两份镜像

| 来源 | 分区 | s23、s24 位置 | 续读 next | 窗口队列 | 机组队列 |
| --- | ---: | --- | ---: | --- | ---: |
| 本地 D1、D2 | 0 | 23、24 | 25 | P101、P102 各 12 | 24 |
| 外部 iot-801、iot-802 | 2 | 823、824 | 825 | P101、P102 各 12 | 24 |

每种模式只归档 24 个入口位置。s23、s24 均在第 55 秒，第 25 行才有首条控制。切点上尚无封口、告警判断、输出或登记动作。两份队列分别保存同一批原报的成员和机组视图。

旧宿主和插件资源关闭后只传临时目录。新宿主以 RuntimeArchive 回读原文和两份 EventStateCodec 镜像，核对测试配置和包摘要、分区、队列顺序、原报帧及计入字节。入口重建不向计算宿主重复投料。两份镜像都核完才安装。重开组结束后才独立运行对照组。两组逐项比较 24 个原件及两份镜像的摘要、50 个机组快照与判断、成员和同窗输出、告警转换、各控制后的未结动作与终态，均一致。

## 同刻顺序与去重

- 首个联合进度的两台设备分别在测试时钟 61000、61001 毫秒记录，两泵截止在 61001 毫秒记录。不中断组对应 60002、60003 和 60007 毫秒。单台设备推进时队列未排空。两组都先结旧区间，再接 s25、s26，逻辑边界仍为 60 秒。
- 4 个成员结果和 2 个机组结果各自身份唯一。两泵每窗各覆盖 60000 毫秒，逐段核对采样身份。两窗分别为 90、81.75 ℃。s49、s50 留给下一窗，未提前结第三窗。
- 60 秒依据 s24 触发，75 秒依次保留 84.5、79 ℃ 两次判断，105 秒依据 s42 在 s43、s44 前恢复。两条转换沿用同一 episodeId，各自的 eventId、证据身份及动作触发身份与对照组一致。135 秒证据失效，无活动告警或剩余告警动作。去重核对限于算子输出，未核对外部效果。

本地反例分别令索引缺 s24、互换同刻 s23 和 s24、让告警读取窗口镜像、保留索引但移走 s24 正文，依次命中 EVENT_INPUT_GAP、INGRESS_PREFIX_MISMATCH、EVENT_STATE_CONFLICT、由 UncheckedIOException 包装的 NoSuchFileException。新宿主未安装部分状态、未输出、未用清单补件。

## 未覆盖项

测试进度来自独立固定表，未取得现场逐设备证明或正式截止许可。未启动 Kafka、正式服务栈、代理或 C104。未验证原批提交、提交未知查证、跨阶段已确认交接、进程崩溃与写权隔离、触发回执丢失及目标实际收到时间。真实缺测、告警计数、跨段派发、同源五图和性能验收另待验证。
