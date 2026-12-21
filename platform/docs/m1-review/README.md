# G1 实时均温联合验收单

[交付任务 #29](https://github.com/dengmawei/multimodal-rule-engine/issues/29) · [工作台联合评审](frontend.md) · [构建日志摘录](build.txt) · [制品 SHA-256](artifacts.json) · [复跑步骤及边界](replay.md)

**验收范围**　两台循环泵同属 G1，每台取事件时间最近 15 秒的驱动端采样。全员有效时逐泵等权计算，每次更新触发。测试目标通过独立进程记录实效。换版只从接续位置增加 B。所有测试数据均属于本机隔离实例。

**候选与签署**　[31aa5729007ed0f6ca49e4ab9f9040e0c1dcb551](https://github.com/dengmawei/multimodal-rule-engine/commit/31aa5729007ed0f6ca49e4ab9f9040e0c1dcb551)。2026-12-21，北京时间。下表每项技术验收人均为 Codex。每行 C 编号也是证据索引，链接指向当轮原始材料或明确标注的历史专项。未重新打包服务，新增文件为验收驱动、离线反例及归档。负责人已单独确认[首次实机界面评审](frontend.md)，签署范围为筛选、确认、取消与返回。

## 验收结论

| 范围 | 结论 | 依据与限制 |
| --- | --- | --- |
| 首期功能 | 通过 | 限于本单 G1 固定机组、受控测试身份、单机多进程、独占存储和固定 HTTP 目标。候选必跑 C16、C17、C18、C20、C23、C29、C30、C31 全部实测 |
| 容量 | 基线可复核，5 条/秒不可持续 | 沿用 [C32 两档测量](../point-load/README.md)，批量 2 和 16 合计 112 帧、110 笔预期，实效与确认均 110。突发段停发后分别用 23.015 和 27.875 秒追平。降至每秒 0.5 条只观察了 48 秒，不能作为长期承诺 |
| 生产准入 | 不通过 | 尚未在多主机、多副本和生产身份下验证，缺独立故障域接管、长断连、稳态吞吐及大规模热键证据。扩容或调整交付调度后须复测积压、P99 和追平，并保留回执未知时的原请求查证 |

## 构建与恢复

- Temurin 17.0.19、Maven 3.9.10，20 个模块全量 verify 成功，Surefire 753 项、Failsafe 7 项，失败、错误、跳过均为 0。包含业务表命名、配置和兼容性检查。Node 24.14.1、npm 11.11.0 按锁文件安装，110 项单测、vue-tsc、Vite 构建及 Chrome 159 的 103 项 Playwright 测试通过。
- [MySQL 8.0.46 升级与回退](upgrade.json)从 M0 三库迁移边界和空资产库开始，执行包 V021、控制 V044、资产 V001～003。工作台无新增迁移。包、控制、工作台、资产分别为 25、73、12、6 张 InnoDB 表。旧 ACTIVE 引用保留原图和材料，新增用途 GRAPH。升级前后各恢复一次到新库，再从旧备份重复升级，四库结构与数据均吻合。详见[导出差异与处理](replay.md)。
- 正式运行验收由控制服务持有单机 MySQL 分区日志。分区事务、交接与 Redis 恢复另用真实 Kafka 日志探针。同一业务样例在不同存储上的结论分别保留。未把本机的两类日志当作一个跨库事务，也未执行生产切换。
- [生命周期浏览器驱动](../../workbench-ui/tests/acceptance/point-lifecycle.mjs)首次未通过。恢复服务返回 CONFIRMED，页面先超出 12 秒等待期限，旧驱动仍在等待立即确认。新增原请求查证，保留一次 POST、最终确认、重复命令和持久化断言。全程重跑时[主动丢失的启动应答](lifecycle/publish.json)和[自然超时的恢复](lifecycle/resume.json)均通过页面 GET 查到与原响应完全一致的终局回执。未改产品超时。

## 逐例复核

M0 的 C01～C07 沿用 [03b5582 的验收单](../m0-review/README.md)，旧版窗口基线单独固定在 443ae87。均温样例与计算预期未更换。候选重跑样本、契约、工程测试和环境复建，旧版超时结论继续有效。以下为 M1 的 C08～C33。

| 证据 | 版本与方式 | 验收结果及沿用依据 |
| --- | --- | --- |
| [C08 · 接入](normal/register.json) | 31aa572 实机 | 解析 D1、D2 各自 de、nde，重复登记仍为四点。冲突返回 409，回读保持原目录 |
| [C09 · 资产](diagnosis/repair.json) | 31aa572 实机 | [R1](normal/results.json)仍含 P101、P102。新增 P103 先缺绑，补齐后仅保留增员及绑定差异。当前成员三台，旧快照仍为两台。[两份快照和数据库读回](../asset-management/README.md)沿用显式修订比较专项 |
| [C10 · 四包](../group-temperature-versions/references.json) | ca83f63 专项及候选 | 实机重新验证、上架四个 1.0.0 包，逐一核对[目录与草稿](normal/commission.json)。推荐切换和限制沿用原专项，后续包服务增加运行引用检查，未改目录版本决定逻辑。浏览器 54 复核不替换旧引用 |
| [C11 · 端口与诊断](../graph-points/diagnostics.json) | 8d0a86a 专项及候选 | 两泵共享 reading，三条边正确。移除未发布绑定、误连及首处定位沿用[六次预览](../graph-points/README.md)，后续新增时效及结果授权检查另验。候选 Chrome 23～32 和[真实连线](normal/commission.mp4)复核 |
| [C12 · 两次准入](admission/workers.json) | 31aa572 实机 | 同一计划下，[满载](admission/WAITING_CAPACITY.json)等待，[失权](admission/SCOPE_DENIED.json)和[缺能力](admission/CAPABILITY_MISSING.json)拒绝，[恢复后](admission/STARTABLE.json)可启动。[成员变化](admission/repair.json)要求重查，补绑后仍保留原修订 |
| [C13 · 时效](../point-admission/README.md) | 31aa572 实机 | [0 秒无效](diagnosis/VALIDITY_INVALID.png)，[90 秒超样例授权](diagnosis/VALIDITY_SCOPE_DENIED.png)，15 秒可用。吞吐估算缺失时仍执行硬性条件。0、90 的图诊断为预期拒绝 |
| [C14 · 路由](point-routing.json) | 31aa572 实机 | 批量 1、4 交叉线程 1、2，三分区 16 条输入。G1 更新 10 次得 8 笔，G2 更新 13 次得 12 笔。重读无新增结果 |
| [C15 · 背压](stage-progress.json) | 31aa572 实机 | 交接前后分别中断，恢复均到下一位置 8、3、5。每分区最多一批未决，最终队列和缓存为零，逐组与不中断序列一致。[队列曲线原始数据](stage-queue.csv) |
| [C16 · 提交](partition-progress.json) | 31aa572 必跑 | 提交前、后中断退出码 73、74。中止偏移 6 被隔离，已提交仅 2、4、10、12。丢响应先 UNKNOWN，重开查原帧 COMMITTED，无重复追加。[原更新](point-updates.json) |
| [C17 · 接管](partition-progress.json) | 31aa572 必跑 | 第 2 帧下一位置 22，worker-b 代次 2 接管。worker-a 四次均 PARTITION_FENCED，旧生产者被 Kafka 拒绝 |
| [C18 · 接续](point-recovery.json) | 31aa572 必跑 | Redis 退回第 1 帧后补 2、3，恢复 P102 的 40 ℃。103 到达后为 35 ℃，重投同一效果仍只生效一次 |
| [C19 · 缺口](point-recovery.json) | 31aa572 实机 | 缺第 2 帧的副本暂停，报告 PARTITION_REPLAY_GAP，范围 [2,2]，Redis 原值不变。另用[只读观察探针](admission/observation.json)对照[缺口定位](admission/gap.png)与[原尝试查证](admission/journal.json) |
| [C20 · 回执](partition-progress.json) | 31aa572 必跑 | 30 ℃ 生效后丢应答，查询和重启后查询均未知，恢复后原身份确认。三次 PUT，三次生效，25、30、35 ℃ |
| [C21 · 试算](../point-trial/comparison.json) | 165d18c 专项及候选 | 指定关联节点两成员和正式状态不变沿用原对照，PointTrials、PointGroup 和报文解码未变。候选[整图试算](normal/commission.json)产生 25、30、35 ℃，启动前无运行、无目标请求或效果 |
| [C22 · 生命周期](lifecycle/progress.json) | 31aa572 实机 | [改稿和增员](lifecycle/versions.png)后仍按 R1 两泵启动。暂停期间进度不动，恢复代次 2，撤销运行引用后第四条无提交。五条有效命令各写一次，重复请求回原结果，冲突请求 409。停止释放运行引用 |
| [C23 · 换版](transfer/results.json) | 31aa572 必跑 | V3 在 102 后交接，V4 从位置 3 才加 B。重放 103 返回原帧 COMMITTED，暂停并恢复后头不变。[双端逐笔记录](transfer/receivers.json)中 A 为 25、30、35 ℃，B 只有 35 ℃ |
| [C24 · 依赖与失权](transfer/transfer-denied.json) | 31aa572 实机 | 候选引用关闭后激活被拒，V3 仍提交 102。P101 改绑 D3 的 R2 影响输入与关联。[不兼容](transfer/incompatible.png)时页面阻止切换，控制接口拒绝强行继承 |
| [C25 · 旧责任](transfer/transfer-previous.json) | 31aa572 实机 | A 的 30 ℃ 待查时，[激活响应丢失](transfer/activation-unknown.png)，[原请求](transfer/transfer-switch.json)查到 V4，重发回执相同。旧 A 的 104 次受阻查询及一次成功查询均为同一效果，没有第二次 PUT。B 独立确认 |
| [C26 · 回退](transfer/transfer-reverse.json) | 31aa572 实机 | V4 首帧只更新状态，回退仍继承已提交成员与下一位置 5。未复用旧位置 |
| [C27 · 超时与停止](transfer/transfer-race.json) | 31aa572 实机 | [等待超时](transfer/transfer-timeout.json)没有获得许可。[停止](transfer/transfer-stop.json)后迟到激活返回 CONTROL_REVISION_CONFLICT，保持 STOPPED 和代次 1。21 条命令中 17 条确认、4 条明确拒绝 |
| [C28 · 诊断](diagnosis/browser.json) | 31aa572 代理 | [缺 P101](diagnosis/MISSING.png)、[等待发布](diagnosis/PENDING.png)、[等待回执](diagnosis/UNKNOWN.png)和[事件时间倒退](diagnosis/FAILED.png)定位至对应节点。以[独立日志](diagnosis/journal.json)核实状态。使用测试宿主加载实际控制入口，正式实例缺 P102 另见 C31 |
| [C29 · 端到端](normal/results.json) | 31aa572 必跑 | [从空白画布开始](normal/commission.mp4)，控制库、真实 Kafka 偏移 0～3 和目标三方核对。第一帧只更新成员，[A 生效](normal/monitor-103-receipts.png)依次 25、30、35 ℃，各一次 |
| [C30 · 重读与同值](replay/results.json) | 31aa572 必跑 | 103 在原偏移 3 重读，事件、帧和目标次数不变。第 10 秒的 104 为偏移 4。A 为 25、30、35、35 ℃，末两笔正文相同，[效果与尝试不同](replay/monitor-104-receipts.png) |
| [C31 · 到期边界](beforeExpiry/results.json) | 31aa572 必跑 | 14,999 ms 仍有效，[A 得到 36 ℃](beforeExpiry/monitor-105-receipts.png)。[15,000 ms 分支](expiryRefill/results.json)没有输出，补足后 32 与 42 得 37 ℃。实际代理[首页往返](expiryRefill/monitor-home.json)匹配原事件和恢复事件 |
| [C32 · 性能基线](../point-load/README.md) | ec7f96a 服务、7f960cb 驱动，候选离线复算 | 生产代码与候选一致，四个包和三个 UI 文件摘要相同。重新构建的四个服务 JAR 文件摘要不同，保留原测量版本。用原始数据复算，与[归档统计](../point-load/summary.json)逐字段一致。没有重新压测或扩大测量范围 |
| [C33 · 工程交付](build.txt) | 31aa572 必跑 | 构建、升级、备份回退、重新升级、分区恢复、真实联验与[两轮独立复建](rounds.json)通过。技术验收通过，生产限制如上 |

## 复建记录与签字

**C33 技术签署　Codex，2026-12-21。** 两轮分别为 `3e3835c96340`、`127f0629d55d`。每轮退出 18/18 个进程，独占卷已清理。服务和工具摘要在两轮前后相同。普通环境复建验证三个库 110 张表、12 次跨库拒绝。资产联验另启四库 116 张表、24 次拒绝。四个服务向各自 Nacos 注册再注销，匿名读配置 403。Nginx 核对未认证 401、只读写入及跨空间拒绝 403、重复接纳 202、读回 200、实例撤销 503。每次代理状态均与上游相同。

MySQL、MinIO、Redis 和 Kafka 使用各轮新目录及身份。Kafka 协调器就绪阶段有重试，最终独立集群两视图分别读到 0、2、4 和 0、4，均到末端 6。两个测试目标各自重启，原回执未变。Nacos 启动及服务撤销后各确认 4 个回环监听。工具与进程清理的原始字段见 [rounds.json](rounds.json)。

[离线复核](../../build-support/local-integration/verify_review.py)通过。四个场景的图、来源实例、主题及运行互不复用。交接轮的 20 个浏览器命令和 1 个不兼容接续接口请求与控制库终局逐条一致。21 项 Python 测试通过，覆盖错结果、重复写入、混用运行、旧事件、观测时间错位与终态篡改。
