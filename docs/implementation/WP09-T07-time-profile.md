# WP09-T07 一分钟算子的持续时间模式

## 规划与运行

沿用 `gewu.industrial.period-temperature`。包版本为 `0.2.0`。配置 `inputMode` 可选 `BOUNDED` 或 `CONTINUOUS`，缺省沿用有限尾窗。持续配置保留毫秒事件时间、60 秒半开窗、设备键和 APPEND 窗口结果。`boundedEndRequired` 为 `false`，通过 W 和独立定时器轮次关闭窗口。

持续节点声明 `CONTINUOUS_POINT_INPUT_V1`。包服务将该能力提供给设计期解析，实际运行通过冻结计划、宿主准入和显式来源登记核验。计划存储格式为 `execution-plan-storage-continuous-point-time-v1`。读取时校验格式与节点能力一致，原普通计划及原 point-time 计划沿原格式重编码。持续模式仍使用已签收的毫秒事件与定时器协议。

持续模式每个 Unit 最多保管 128 个开放窗口。每窗占用累计状态与定时器槽状态两个托管 VALUE。定时器帧在产生结果的同一提交中释放这两个值，宿主保留原槽代次。达到上限时当前轮失败并保留可靠接管的输入责任。受控来源须按承诺的时间进度供给 W。有限模式沿用已有定时器名称、状态描述和部分尾窗。持续模式收到终结回调时报错，普通停止对开放窗和待交付责任按平台规则处理。

## 制品及定向验证

原交付路径 `platform/target/wp09-verification/t07-period-package/period-aggregate-operator.zip`，实算 SHA-256 为 `19edbdcc6fd45f69fbfc44c808b094e3a3dd8e98f1daba8db8d420524736e52f`。

**独立验收路径补记。** 已分别从上述原件、来源独立验收快照内的 ZIP、带摘要文件名的固定副本重算，三者均为上述摘要，大小为 20,014 字节。初次交付说明误录为 `19edbdcc6fd45f69bfc44c808b094e3a3dd8e98f1daba8db8d420524736e52f`，在 `5f69` 后漏了一位 `f`，错误文本共 63 位。原件保留。后续验收使用 带摘要文件名的固定副本〔本地归档〕 和 SHA-256 清单〔本地归档〕。门 A 同名 ZIP 属于此前批次，按其原摘要 `4cc908dde53aea1ad660a993e067084214564c20bb02318dd5ffffccc5bca637` 独立留存。

定向 Maven 验证通过 38 项。覆盖旧有限窗口结果、重叠窗口占用及释放、持续配置校验、冻结格式混用拒绝、包制品与包规划。Worker 定向复跑使用生产 `TimeOperatorRunner` 与 `ManagedTimerService` 连续关闭 300 个窗口。每窗一条 20.00 ℃ 结果，独立定时器代次递增至 300，最终只保留一个名称槽的代次。来源 260 个位置的真实运行、接管恢复和交付保管由门 B 整链证据记录。 300 窗 Worker 验证〔本地归档〕

使用门 A 最终 Worker 制品内嵌的冻结计划读取器实测。门 A 与本批读取器均能按原摘要重编码 T01 已签收的 point-time 计划，本批读取器可识别持续计划，门 A 读取器拒绝同一持续计划的格式。 实际读取器对照〔本地归档〕 · 定向测试及原失败证据〔本地归档〕

```powershell
# 当前目录为 platform
& 'C:\example\tools\apache-maven-3.9.10\bin\mvn.cmd' -B -ntp -o -pl 'workbench-service,worker-service,package-service' -am '-Dtest=PeriodAggregateTest,StagePlannerTest,PackageNodePlannerTest,B1PackageArtifactTest' '-Dsurefire.failIfNoSpecifiedTests=false' package
python -X utf8 operator-examples/period-aggregate/package-operator.py
```
