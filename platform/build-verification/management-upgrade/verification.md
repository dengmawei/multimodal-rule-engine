# 2026-12-29 旧版兼容与迁移回退功能复核

[#177](https://github.com/dengmawei/multimodal-rule-engine/issues/177) 的独立功能子项。分支 `dengmawei/m3-c105-release-candidate`，起点 HEAD、本地 origin/main、远端 main 均为 `7d4535ee67ec6365f5b6e6f0b8ef880f1322f9ef`，初始工作区干净。检查代码 `9135b704a5a8b74c8cdef1329df18440bc626c79`。未合入、未冻结，未签收。复跑用 [README](README.md)，输入由 [samples.py](samples.py) 构造。证据只记录测试结果，未保存本机配置、临时数据卷或原始导出。

## 本次实测

Windows x64，Temurin 17.0.19+10、Maven 3.9.10、Python 3.11.9，按仓库既有版本使用 PyMySQL 1.2.4、psutil 7.2.2、minio 7.2.20、redis 8.2.1。MySQL Community 8.0.46 Windows ZIP SHA-256 `28e9eda019d88eff4478d811ea2110b83f02a3966be157fe91cc55def3ab0d4d`。各脚本各自初始化独占回环实例。资产维护只用本次四个模块 JAR 与列明的依赖，未启动应用。

| 真实 InnoDB，合成样本 | 预期及实得 |
| --- | --- |
| 包 25 表、2 行旧引用 | 原引用用途均为 GRAPH，释放状态不变。V021 重放未重置新增 PLAN |
| 控制 79 表、3 行旧数据 | 分区帧、控制修订、未决命令与凭据原样保留。误重放 V046 和 V047 分别拒绝 1050 |
| 工作台 16 表、3 行旧数据 | 草稿配置与画布精度、原修订和空回执一致。V008 重放不变，更换报告号仍由请求唯一键拒绝 1062 |
| 资产 26 表、4 行旧数据 | V004 保留未启用旧目录，V009 预留两列为 NULL，两个物理来源的同名点未混淆。V010 误重放拒绝 1050，活跃引用阻断归档并返回 ACTIVE_RESOURCE_HOLDS |

[完整摘要与拒绝表名](mysql.json) 中每库 restoredBoth 为真，repeatFromBackup 等于 upgraded。首次基础演练与加入拒绝分支后的复跑都通过，后者将合成持有类型对齐 PRODUCTION_CALENDAR，保留后者的原始 JSON。四份旧备份重升后均缺少切换后的那一行，分别检出 PLAN 引用、UNKNOWN 尝试、隔离报告、资源持有。单凭恢复成功不能开放旧版写入。

另跑两个既有资产维护入口，均退出 0。

- [目录](../../asset-service/maintenance/rehearse.py) 从 7664da56 的六张表复制流 3、设备 5、采集点 10、快照 4、引用 2、空间 2。重复升级和核验、回退、编辑后逆转换、旧读者及再升级恢复通过。HOLDER_CONFLICT、BINDING_SPACE_CONFLICT、TARGET_OCCUPIED、LEGACY_WRITE_CONFLICT、ROLLBACK_DIRECTORY_LIMIT 均被拒绝。超限副本仍有 3,202 个点，三个空间均可核验。
- [计量](../../asset-service/maintenance/rehearse_metering.py) 从 04bd3a4c 的 V009 建档。尾段写入失败无部分落库，活跃持有阻断归档，目录逆转换报 MODEL_MIGRATION_REQUIRED。损坏段报 SEGMENT_CONFLICT。释放后按原脚本归档版本 4、分段 4、默认值 4、持有 7，旧版试读通过，恢复后全表一致，迟到持有报 RESOURCE_RELEASED。

### 定向构建与离线检查

Surefire 按类核对 59 项，失败、错误、跳过均为 0。旧 ZIP 原件 `periodic-asset-2.0.0.zip` 摘要由 VerifierProcessTest 固定，当前 SDK 子进程加载两个入口成功。未执行旧包完整业务链。WorkbenchJsonCodecTest 包含旧版改标题、原串无损与未知扩展只读。

| 测试类 | 实跑 |
| --- | ---: |
| VerifierProcessTest（仅旧包加载） | 1 |
| ManifestJsonCodecTest | 5 |
| PackagePlanningWireTest | 4 |
| WorkbenchJsonCodecTest | 12 |
| ExecutionRoundTest | 16 |
| StrictAsyncWorkTest | 3 |
| AssetDirectoryTest | 7 |
| MeteringResourcesTest | 4 |
| PointProductionTest | 4 |
| SourceBatchTest | 3 |

[test_rehearse.py](test_rehearse.py) 4 项通过。检出历史迁移改写或断号、行数相同但精度改变、空结果冒充归档拒绝、无关唯一键或连接失败冒充预期拒绝。

准备阶段首次离线 Maven 找不到三项 BOM，未进入测试。显式指定已预热缓存和仓库 settings 后两组定向构建均成功。首次解压工具不识别 ZIP，改用 Python zipfile 解压并核对 mysqld 数字签名后再运行。未把这些失败记为业务通过。

## 旧证据复用边界

只读核对 [#125](https://github.com/dengmawei/multimodal-rule-engine/issues/125) 仍开放、[#135](https://github.com/dengmawei/multimodal-rule-engine/issues/135) 已关闭且合入提交 `a74acab52312b9817a48ae482e170b8ff985bf34` 为本次基线祖先。[历史差异表](../../docs/capacity-baseline/versions.md) 沿用原判。未合入的 #176 只以 git show 查看 `f57a1a7b35ddc73c83be860ff6ff8981fd06b70d` 的变更范围，未取用现场或执行。

- #121、#124、#130 只沿用旧记录和缺口。#130 截止差额 6,600 = 54 + 6,446 + 100，排空不改变原判。未补原回执、未重测容量。
- #123 与 #46 同轮，原制品、部署和 [两模式六路径](../../docs/joint-review/README.md) 不能转签。F1 仅验证来源记录和资产维护，F2 仅验证草稿与旧包，F3 仅验证历史帧、引用及命令保全，F4 仅验证来源键和资产单测，F5 仅验证未知意向留存，F6 未测。真实授权、代理、双模式浏览器和 M1 两泵发布、暂停恢复、换版与原命令查证均待联验。
- 对照 b47cce4，控制、工作台、Worker 的 Nacos 模板已有变化，涉及受管运行、时间与场景授权、试算开关及 Worker 通道。本轮未读取部署值，未复建 Nacos。未做四服务、前端、全量 Maven、共享实例、生产数据、跨库一致性恢复或旧二进制全面接管。#176 前置仍待验，以上结果只支持对应功能检查。
