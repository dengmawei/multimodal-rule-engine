# 算子能力与目标计划复测 · #153

2026-12-27，北京时间。分支 `dengmawei/m3-c87-plan-admission`，开工 HEAD、远端 main 同为 `5cfb89c441e9a19828a03d2159e99fea39421ca6`，工作区干净，远端无同名分支。代码与首批样本 `23b5c92811788640d44d6a7fd5af886a14ec243f`，实测输出与替换反例 `b18a6d8ec4cc93939982403c84c80e97be994182`。本记录单独提交。未合并，集成提交和主线回归由协调端补记。

## 上游核对

通过 GitHub CLI 回读 #153 与四个已关闭前置，以下合入点均为基线祖先。各项使用本分支同次构建产物。

| 前置 | 合入及证据提交 | 消费及本地复测 |
|---|---|---|
| #140 | f05d052、fdbc947 | 复用 ManagedProfile.require 和 verifier 工厂核验。ManagedCallbacksTest 6、ManagedPlanningTest 2，另跑下述独立发行目录 |
| #142 | c9d2be8、f6fa381 | 复用分区候选、换键关系和冻结读回。PartitionPlannerTest 7、LogicalPartitionPlanTest 4 |
| #143 | 888911a、9625710 | 使用资产服务沿用的 #137 精确版本、授权、计量与日历正文，MeteringResourcesTest 4、MeteringResourceJsonCodecTest 8。未调用部署中的资产服务 |
| #138 | 04bd3a4、9d3b5a9 | WorkbenchMessages.Plan 和 WorkbenchJsonCodec v2 往返，WorkbenchJsonCodecTest 12 |

## 正反例

[接线与边界](OperatorPlanAdmission.md) · [计划测试](src/test/java/io/gewu/platform/plan/OperatorPlanAdmissionTest.java) · [包服务测试](../package-service/src/test/java/io/gewu/platform/packages/validation/ManagedPackageServiceTest.java) · [输入及输出](src/test/resources/operator-admission/v1/) · [精确资产正文](../contract-json/src/test/resources/metering-calendar/v1/)

| 样本与预期 | 实际结果 |
|---|---|
| 白班 line v3，workshop v1 的 M11、M12 互斥覆盖 A、B，允许汇总 | shift.json 通过。source、sum 各一键 lineA，各分到 p0。64 字节 × 16 窗口、每键 64 动作，与 [分区快照](src/test/resources/operator-admission/v1/partitions.json) 相同 |
| 预览绑定可信进度、配置、精确依赖与分区 | [页面回执](src/test/resources/operator-admission/v1/preview.json) 可按 v2 解码。两个独立 JVM 产生相同的预览与分区文件。预览计划摘要 `a6f965d26e483b2c756d8238d13567451085213b08bb3cd9ae058d929083973f`，分区正文摘要 `e5585bb262c80f4491e9f5d13c491d1c98848a8c2a60eb5d8fe3c30e46ef104f`。此双节点夹具的包、目录和图身份是受控值 |
| overlap.json 的总表 M01 与分表 M11 不能相加，允许分列 | SUM 得到 INCLUDED_METER，定位 `/nodes/source/config/metering/selected/0`。COLUMNS 通过，计划指纹变化 |
| shifted.json 等长平移一分钟，或更换指标、日历边界 | WINDOW_START_MISMATCH、WINDOW_METRIC_MISMATCH、CALENDAR_WINDOW_MISMATCH，分别定位 window 下 startMillis、metric、calendar |
| 字段 amount 接收 Wh，来源 kWh | FIELD_UNIT_MISMATCH，定位 `/nodes/sum/ports/usage/fields/amount` |
| 缺回执、替换包、修改请求或资产正文、撤销资产读权限 | PACKAGE_PROOF_REQUIRED、PACKAGE_DIGEST_MISMATCH、RESOLUTION_PROOF_MISMATCH、RESOURCE_DIGEST_MISMATCH、SCOPE_DENIED，定位 packageDigest、requestDigest、resourceId 或 ref |
| 单项能力、无整批恢复、无进度、无可靠截止、格式缺失 | MANAGED_COMBINATION_MISSING、ATOMIC_RECOVERY_REQUIRED、TRUSTED_PROGRESS_REQUIRED、RELIABLE_CUTOFF_REQUIRED、STATE_FORMAT_UNSUPPORTED，定位能力、状态、policy 或格式 |
| 只报 1023 字节或 63 个动作，或实际分区只有 1023 字节 | PARTITION_STATE_UNDERESTIMATED、PARTITION_TIMER_UNDERESTIMATED、PARTITION_STATE_LIMIT，定位成员或分区预算 |
| 包服务读取受管包，配置缺省 clock，TIMELY 策略 | MockMvc 走内部控制器、服务、读取租约、真实 ZIP、Schema 及隔离 JVM，实际回执默认 DUAL，交给编译器得到按已收截止与每键 1024 字节。无委托返回 403 且未读目录 |
| 复用旧发现摘要、仅有未声明的单时钟、工厂无到期入口 | PLANNING_DISCOVERY_CHANGED、MANAGED_COMBINATION_MISSING、MANAGED_CALLBACK_REQUIRED，定位 discoveryDigest、requiredCapabilities、backend/factoryClass |
| 固定 periodic-asset 2.0.0 原包及原件副本变更 | 包服务解析保留 EVENT_TIME_TIMER_V1，未提升为新组合。替换首字节得到 DIGEST_MISMATCH，定位 `/node/packageDigest`。固定 ZIP 与本次重建 ZIP 同为 SHA-256 `369f271c604584cfd0a9d7c8c090ec802253d880cdb35bf47e0fc9746b3c4478` |

## 环境与重跑

Windows 11 amd64，Temurin 17.0.19+10，Maven 3.9.10，平台 0.1.0-SNAPSHOT。父 POM、execution-plan POM、package-service POM 的 Git blob 分别为 a320b60、1937de6、1f6ae3b。包服务只增加测试依赖，未更改 application.properties（fda21b8）、Nacos 模板（e81cefe）、数据库或 SDK。测试使用 ValidationProfile.defaults、隔离临时目录和按测试生成的身份，未关闭兼容校验。以下命令从仓库根目录执行，离线模式要求 Maven 缓存齐全。

```powershell
mvn -o -f platform/pom.xml verify
mvn -o -f platform/pom.xml -pl package-service,execution-plan -am test "-Dtest=ManagedPackageServiceTest,OperatorPlanAdmissionTest" "-Dsurefire.failIfNoSpecifiedTests=false"
Push-Location platform/plugin-verifier
java '-Dfile.encoding=UTF-8' -cp "target/runtime/*;target/runtime/lib/*" src/test/resources/compatibility/LegacyRuntimeProbe.java
Pop-Location
```

- 全量 verify 于 16:05:44 完成，8 分 03 秒，23 个模块成功。按日志逐模块汇总 Surefire 1,066 项、Failsafe 制品集成 7 项，共 1,073 项，0 失败、0 错误、0 跳过。包含 execution-plan 51 项（首批计划测试 6 项）、package-service 221 项（新增 4 项）、工作台 177 项、控制服务 188 项、Worker 125 项、工程与工具 58 项。运行期间完成的源码更新均在对应模块编译前落盘，实际编译内容对应 23b5c92，未使用后加的固定输出断言。
- b18a6d8 仅更新测试与两份输出，16:06:49 专项 Maven 重跑完成。OperatorPlanAdmissionTest 7 项、ManagedPackageServiceTest 4 项，0 失败、0 错误、0 跳过。检查了按请求摘要重绑的替换包和两份固定输出。该轮与全量有重复，不合计。
- 本地日志在 `platform/target/operator-admission-verify.log`、`platform/target/admission-delivery.log`。模块报告在各自 target/surefire-reports 和 build-verification/target/failsafe-reports。未上传临时目录、运行环境或鉴权材料。

独立发行目录 SDK 指纹 `4b512cde99e51dd50340292cc497c1ad730bfe352d4ddcdea9cb98017d6d7267`。原件 ENTRY_OK，构造两个入口。临时副本 JAR 变化和错误 SDK 分别返回 JAR_INTEGRITY、SDK_BINDING，均未构造入口。三次都关闭加载器，残留线程 0。

## 联调未覆盖

- 测试替换安装目录及对象存储，MockMvc 无网络监听。未提供受控外部连接配置，未跑真实 MySQL、MinIO、Nacos、代理与浏览器。单测中的恢复能力是目标声明，未执行正式 Worker 的恢复、写权接管或吞吐验收。
- 工作台生产适配仍需在原有两阶段调用中保存解析请求原文和回执，提交同版图、资产正文、成员、授权、进度和宿主配额。当前工作台客户端会折叠回执，尚未执行这条正式接线。试算、发布、Worker 装配与接管需分别重新准入，不能把预览通过当成正式执行证据。
- 同候选联调时重跑上述样本，并通过实际目录、对象版本、资产版本和宿主完成从工作台到正式运行的核验。复测撤权、包替换、分区或计量范围变化后旧预览失效，确认首个错误字段可展示。原议题与工作区保留待协调端联验。
