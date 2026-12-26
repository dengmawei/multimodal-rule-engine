# 历史候选和当前基线的差异

2026-12-27 北京时间用 GitHub CLI 回读 [#125](https://github.com/dengmawei/multimodal-rule-engine/issues/125) 仍为 OPEN，以下五项为 CLOSED。关闭状态不能证明容量达标。各行均为原报告结论和本次静态对照，受测工作副本、归档提交和合入提交分开。当前基线 `b47cce482b49eadcbe24c424d58d5258161fde8d`。

| 原任务、受测版本 → 归档 / 合入 | 制品、环境、可复用范围和原判 | 原件缺口与复测责任 |
| --- | --- | --- |
| [#121](../temperature-capacity/README.md) `9e51c92` → `65d853c` / `2ed2487` | [探针和输入指纹](../temperature-capacity/hour/environment.json)。Windows 26300、JDK 17.0.19、2 GiB 堆、单 Kafka 4.1.2、双回环 HTTP、逐笔交付。截止两端各 71,703，19.92 条/秒，冷却后每端仍差 17,927,762。保留两轮存储失败和 [144,476 笔确认](../temperature-capacity/hour/receipts.csv.gz) 的适用范围。 | 未排空，未确认尾部无回执，不能推断丢失或全量 P99。缺同候选服务包与热键复跑。引擎和性能测试在 C82 对照提交与交付，C96 复核同口径短轮。 |
| [#123](../joint-review/README.md) 产品 `af0e2e9`，取证 `5c6f63c` → `19ab0e6` / `de3642a` | [4 个 JAR 及 22 个 UI 文件摘要](../joint-review/manifest.json)。Windows、Chrome 159、Nginx 1.31.10、Java 17、MySQL 8.0.46、Nacos、Kafka 4.1.2。8 个隔离部署、1,914 个代理请求，独立文件和混合只读 API 各六条路径通过。保留改绑重启失败与修复后重跑。 | [索引](../joint-review/index.json) 对应受控 review-123-7cb8/archive，原部署、录像、构建日志与包未在本次工作区复验。后端、测试、运维在 #125 和 C105 核对候选并重演变更链，涉及 FE20 的来源与备份观测。 |
| [#124](../mixed-capacity/README.md) `516509e` → `a3f70a0` / `21f8c24` | [Worker JAR、Kafka、脚本与 SQL 指纹](../mixed-capacity/mixed/environment.json)，构建 `0f5a09b`，小时探针堆 4 GiB、单分区、临时 Linux ClickHouse 25.3。两泵压差、高压、订阅、备份、慢 B 与丢回执。截止 A/B 147,119/147,040，恢复后仍各缺 17,852,860。可复用 [A](../mixed-capacity/mixed/A.csv.gz)、[B](../mixed-capacity/mixed/B.csv.gz) 及备份差额，持续交付未通过。 | 缺新候选制品、长积压追平、真实持久目标与多分区恢复原件。C85 交付侧查慢端联动，C96 做对照，C110 性能与引擎按四点万泵重测，不能把两泵结果套入新混合。 |
| [#46](../joint-review/frontend.md) `af0e2e9`，复核 `de3642a` → `6c435a2` / `8acd8e5` | 沿用 #123 环境和部署，补核绑定模板。前端构建、218 项单测、180 项 Chrome 回归、70 段录像解码，F6 回执与缺员观测时间分开。可沿用 [12 格索引及失败复测](../joint-review/frontend.json)。 | 需受控原录像、27 份制品和新版本 UI 重新比对。前端与测试在 FE20、C105、#125 重验来源状态、代理、权限和原请求查证，不能重复计算为第二套部署。 |
| [#130](../temperature-capacity/pipeline/README.md) `21f8c24` 加未提交修改 → `302d0aa` / `b47cce4` | [四模块 class 与探针指纹](../temperature-capacity/pipeline/hour/environment.json)，恢复探针后改。Windows、JDK 17、2 GiB 堆、4 可见 CPU、单 Kafka 4.1.2、回环 HTTP 内存账，流水提交、连续交付、每 10 万换段。原报告 23 模块 972 测试。4,998.17 条/秒，旧容量未通过，单键热点只有 101.78 条/秒。 | 缺 5,059,992,357 字节完整回执、原运行二进制、跨段恢复和真实端点。C82 引擎复测原协议，FE20 分段显示，C85 核对交付窗口，C96 观察尾延迟，C105 固定候选，C109 性能测试另跑旧回归和新单目标。 |

## 复建、回退、M1 和来源隔离

| 证据 | 配置复建及来源 | 迁移回退和 M1 可借用的边界 |
| --- | --- | --- |
| #121 | 独立 JVM、主题和物理来源，许可由夹具下发，容量轮无 Nacos、MySQL。 | 另有换版查证、旧许可隔离和均温试算，未做管理库回退和 M1 全回归。 |
| #123 | [部署事实](../joint-review/local/batch/round.json) 有库、服务与来源记录。两模式可以同设备码，但物理来源不同，逐链重登记和只读拒绝可沿用。 | F3 旧责任阻断、V4 逆向接续至 V3，覆盖部分 M1 均温发布，不能代替管理库备份恢复。 |
| #124 | 独立 Kafka、备份组及临时库，授权由宿主提供，无完整 Nacos 复建。 | 首批后换权及旧许可拒绝限 Worker 单分区，无管理库升级回退、M1 生命周期和跨空间代理。 |
| #46 | 复用 #123 授权与来源，未冻结生产 Nacos。 | 与 #123 同轮，无新增迁移、回退或全量 M1 证据。 |
| #130 | 本机独立主题和控制许可，未测跨租户及配置复建。 | 只回放首段，未做管理库回退或 M1 全回归。已写块的历史需要新版读取器。 |

实际变更按 `git diff --name-only af0e2e9 b47cce4 -- '*/src/main/*' workbench-ui/src config-examples '*.sql'` 在 platform 下核对。

- 到 `12d919c` 增加备份观测、控制端与 UI 来源状态，以及 Nacos `gewu.acquisition.backup-worker-id`。默认空不推断开关，指定后须配固定 Worker 和地址、令牌。#125 由运维重建脱敏配置，测试复核同名设备跨物理来源、越权拒绝、备份位点及空配置行为。
- 到 `0924fbb` 增加批量 HTTP。最终基准 [4b56666](../temperature-capacity/batch/README.md) 截止共同 5,412,500，1,503.47 条/秒。到 `b47cce4` 又变更契约、均温计算、结果身份及日志编码。[兼容限制](../http-delivery/worker/README.md) 要求切批量前清偿旧责任并新建绑定，全部读取方升级后才能写块。可退回逐事件写，含块日志不能直接回退旧二进制。引擎须验证混合前缀、旧责任与重放。
- 上述区间未见 SQL 文件差异，无法由此推出管理库可回退。[M1 的 31aa572](../m1-review/README.md) 仅证明原版两轮重建、拒绝、[升级及恢复](../m1-review/upgrade.json)。#125 仍须固定同一提交和包摘要，全量构建，在隔离库执行升级、备份恢复、再升级，验证 M1 两泵发布、暂停恢复、换版、未知查证和来源隔离，分别签署功能、容量与生产准入。C105 按缺件限制相应能力，当前不签署任一项。
