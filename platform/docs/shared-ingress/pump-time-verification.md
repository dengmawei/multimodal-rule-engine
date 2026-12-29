# 双泵连续两窗与告警回归结果 · #179

2026-12-29，工作区干净，测试提交 `8f9c6e0b965bd22cba956ccd1e15319097a7d7ce` 与原分支远端一致。按[原件、测试边界与复跑命令](pump-time-boundaries.md)串行执行定向归档和 Worker 测试。Java 17.0.19，两个 Maven 调用均离线，使用预热缓存，显式用 -gs 和 -s 指向仓内 `platform/build-support/maven-central.settings.xml`。两个调用均首次成功退出，无失败原件，无需修复或重跑。未改动用例、生产代码、图、额度或签发接口。

## 实际执行

从各模块 Surefire XML 提取测试名与计数。9 项全部通过，失败、错误、跳过各 0。未提交原始环境属性、日志或二进制包。

| 模块 | 测试类 | 已通过的方法 |
| --- | --- | --- |
| window-aggregation | ArchiveTest | sourceContractMatchesRealWindow、isolatedArchivesAndRestoredActions |
| condition-routing | ArchiveTest | planAndReplayExactPackages |
| sustained-alarm | AlarmArchiveTest | exactArchiveAndReopenedCallbacks、trustedSourceContainsOnlyTheConnector |
| field-calculation | ArchiveTest | build |
| worker-service | [PumpChannelLimitsTest](../../worker-service/src/test/java/io/gewu/platform/worker/host/PumpChannelLimitsTest.java) | twoMinutesCannotFitOneOriginalDispatch |
| worker-service | [SharedPumpTimeTest](../../worker-service/src/test/java/io/gewu/platform/worker/host/SharedPumpTimeTest.java) | externalTimeline、localTimeline |

## 两种映射的结果

[原件](../../build-support/local-integration/pump-samples/v2/two-minutes.json)、[资产](../../build-support/local-integration/pump-samples/v2/assets.json)与 [CSV](../pump-samples/v2/two-minutes.csv) 的工作区摘要与[来源核对记录](pump-source-mapping.md)一致。两种模式各读取 50 个原位置，每个位置经一次 SharedIngress.Read 分给成员窗口和机组告警。表中 next 是物理位置的排他右端，实测断言覆盖两种模式。

| 累计报数 | 分区 0 next | 分区 2 next | 已核对的算子结果 |
| --- | --- | --- | --- |
| 24 | 25 | 825 | [0,60) 两泵和 U01 均为 90 ℃。第 60 秒先结首窗并触发一次，依据 s24 的 55 秒判断，之后才接 s25、s26 |
| 42 | 43 | 843 | 第 75 秒先出现 84.5 ℃，再出现 79 ℃，冷却条件由假转真。第 105 秒先恢复同一告警，依据 s42 的 100 秒判断，之后才接 s43、s44 |
| 48 | 49 | 849 | [60,120) 两泵和 U01 均为 81.75 ℃。每泵每窗 12 个有效段，逐段原采样组与起止相符，覆盖 60000 毫秒，两个成员齐备才等权输出 |
| 50 | 51 | 851 | s49、s50 在 120 秒，各留在下一窗，未结第三窗。135 秒告警状态 EXPIRED、INACTIVE，剩余动作 0，无新增转换 |

首报缺员为 UNKNOWN，第二报齐员为 90 ℃。50 报各有不同判断事件。两窗沿用同一工作集，续登记的动作代次依次为 2、3。每次仅第一台设备推进时告警输入保持待处理，第二台推进后分别排空 24、18、6、2 报。验证了错误前缀、未知设备、进度倒退、重复控制、提前截止和重复截止均被拒绝，拒绝前后前沿不变。

原通道构造器拒绝 33 的额度及 33、48、50 的单次跨度。窗口额度内重复同一成员截止也被拒绝。告警额度内允许同一成员严格递增的标记，拒绝同值重复。未向控制端提交 START。控制签发时对到期时刻和成员唯一性的检查、Worker 对首窗末端的限制仍为源码核对。

## 运行边界

温度使用独立单角色快照。真实包经规划和加载后，窗口统计与持续告警通过 ManagedTimeHost.apply 调用正式时间回调，同窗关联通过 SDK ManagedCallbacks 接收成员结果。机组快照和条件逐报调用，告警输入经测试适配器交给宿主。两窗的逻辑截止与模拟记录时刻分离。逐设备前沿由固定测试表提供，未获得现场签发证明。原件中的 progress 缺逐设备证明，105 秒 timer 和 135 秒 expire 也不能用来签发进度。

本次未执行正式授权、多段派发、Kafka 接管、持久提交、跨阶段确认、后续告警计数、目标交付、恢复或五图整体验收。未启动服务栈、代理、C104 或性能测试。独占验证结束后已通知协调端向 C108 转交时段。

## 本次归档指纹

| 文件 | SHA-256 |
| --- | --- |
| asset-input-2.0.0.zip | 7f8b1722768a934320deec8818c4d89c3a7be100023feec19a3c7121e1924a57 |
| window-reading-1.0.0.zip | 18b7ab96f297b1d8cfaad45e69d0a1f3924b9a75c25d023c1ef2181f436c8bad |
| window-statistics-1.0.0.zip | f203301859c0678c3e26a3ed1e9379181817524a250addfa173de9c015e1fb01 |
| same-window-1.0.0.zip | dcfdff63d7b28973c8956d39b66e6a252291aa2ced3e4129d20c8d2af65bd4fb |
| group-temperature-snapshot-1.0.0.zip | 054cd304c76b6c7e063eca7bc85a91a99f55e7a9d5a2ca1092af481b7df956e1 |
| named-condition-1.0.0.zip | d4d70c753b9fbe597a5ec6efaa1745fc7b2e3334eb5607d9b84114ab7bc00d75 |
| sustained-alarm-1.0.0.zip | 736ca4ef64ba0e7ad5ff1a89d056995f29f51ace1bdb23e2f69b1834b1f4a4c2 |
