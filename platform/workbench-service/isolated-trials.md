# 工作台有序隔离试算

工作台对已保存图做独立的试算准入。支持「样本来源 → 窗口统计 → 同窗关联」「样本来源 → 具名判断 → 持续告警」以及下述五节点机组告警和四节点表计图。末端使用 DISCARD_AUDITED，返回模拟输出。没有正式来源客户端、写点、运行提交、发送或回执查证能力。运行、发布、目标授权仍分别由原服务负责。

## 接线

1. 按现有隔离环境装配工作台图保存与包引用，独立迁移工作台库到 [V008](src/main/resources/db/migration/V008__isolated_trial.sql)。原工作台图保存配置只接受 t02-isolated-test。Nacos 的 gewu.isolated-trial.enabled 默认 false。启用前由主机环境变量 WORKBENCH_ISOLATED_TRIAL_DIRECTORY 给出非空绝对路径，工作台只读。关闭开关并重启可撤下入口，保留已有报告。
2. 只放运维批准的本机可信发行包和脱敏材料。ZIP 文件名为精确摘要去掉 sha256: 后的 64 位十六进制加 .zip，单文件最多 4 MiB，单入口 backend/operator.jar，无第三方依赖。按原始 ZIP 字节校验摘要。类加载器只隔离依赖，不能用来执行不受信任的程序。禁止把上传目录、用户可写目录或自动同步的未审定包目录作为试算目录。
3. [TrialCatalog.Bundle](src/main/java/io/gewu/platform/workbench/preview/trial/TrialCatalog.java) 的 JSON 按租户、组织、空间、用户、图、修订预置，每份最多 1 MiB。文件名用 PlanningFingerprint.of("trial-catalog", List.of(tenantId, orgId, spaceId, actorId, graphId, graphRevision)) 去掉摘要前缀加 .json。目录中每个主体的材料代表该主体获批的离线范围。撤权时撤下对应文件并收回调试取样权限。调试授权每次请求重验。
4. source 为冻结来源描述符。proofs 键为节点 ID，值为本次授权的发现请求、响应、解析请求、响应四段原文，分别为 discovery、discovered、resolution、resolved。不得重排、补写或混用安装代次。snapshotId 标识精确资源版本，窗口还需 groupId、bindingRevision、bindingDigest 和经过授权的 bindingJson。后者由资产快照编解码器复核。targetRevision 是单独跟踪的目标绑定修订，不能把写权或目标地址放入试算命令。
5. partitions 与 partitionDigest 是 LogicalPartitionPlan 的原始 payload 和 digest。试算阶段按拓扑顺序一节点一阶段。分区请求绑定 PlanningFingerprint.of("trial-plan", List.of(digest, basis, source.profile(), source.descriptorDigest()))，digest 为 GraphDocuments.input 规范图的 UTF-8 包摘要，basis 是 PlanningFingerprint.of("trial-resolutions", 按拓扑排序的发现摘要列表)。可执行的装配示例见 [TrialFixture](src/test/java/io/gewu/platform/workbench/preview/trial/TrialFixture.java)。示例的目录和授权回执仅供受控验证。
6. 原图节点、配置、连线、审计终端、已提交保存、包用途、安装代次和目录操作必须一致。旧五阶段正式宿主的 STAGE_EXCHANGE_TIME_ROUTE_UNSUPPORTED 若为唯一诊断，允许向隔离宿主独立提交编译。其他图阻断仍拒绝。正式编译走 OperatorPlanAdmission.compile。通过试算不会改变保存时的诊断或开放正式执行。

## 请求与查证

所有路径相对 /api/workbench/spaces/{space}，只接受单个 Authorization Bearer，禁止查询串。信封使用工作台 formatVersion 2。[原协议](../contract-json/src/test/resources/workbench/README.md) 与旧版点、采样试算路径保持不变。

| 方法与路径 | 调用和结果 |
| --- | --- |
| GET /graphs/{graph}/revisions/{revision}/isolated-trial-plan | 取得 plan 信封。试算只针对已保存修订，editSequence 为 0。取 data.plan 填试算请求 |
| POST /graphs/{graph}/isolated-trials | trial 信封包含 request、plan、sampleVersion、clockScriptId、expectationId、outputMode。action 固定 TRIAL，outputMode 固定 ISOLATED。返回 report。持久化结果未知返回 202 receipt，原号查证 |
| GET /trial-requests/{requestId} | 只读原 report，X-Trial-Stale 表示图修订已经变化。重复 POST 相同内容返回首份报告。同号异文拒绝。新请求须绑定当前修订 |
| GET /trial-requests/{requestId}/output | 返回原 report、stale、scriptDigest 和 output。output 包含独立命名空间、trace、expected、actual、records 和诊断码。records 是 EventRecordJsonCodec 完整事件原文，包含窗段、覆盖、事件和同一告警周期身份 |
| POST /graphs/{graph}/release-reviews | 输入对象只含 candidate（整个 plan 信封）和 previousReportId（首发填 null），返回 review。无差异返回 409 TRIAL_NO_PLAN_DIFFERENCE，查原报告。跨图、跨主体均不可借用报告 |

首发或计算变化要求 RETRIAL。仅布局或标题变化且原报告通过、脚本摘要不变时 KEEP。仅目标变更须有控制侧实现 IsolatedTrials.TargetChecks，在本次身份下重新核实绑定修订、映射、写权、影响路径与接收能力，全部成立且原报告通过才可 REUSE。当前没有控制侧适配器，目标变更保守返回 RETRIAL 与未核验标志，禁止凭报告放行。正式发布需另行核对候选与授权。

## 五节点机组告警

沿用同一主体、图和修订目录。独立预置 [ScenarioTrialBundle.Inputs](src/main/java/io/gewu/platform/workbench/preview/trial/ScenarioTrialBundle.java) 和五份精确 ZIP。graphDigest 是保存图 UTF-8 原文摘要，snapshotDigest 是当前核准的成员绑定快照内容摘要，validMillis 为正整数毫秒。targetRevision 仅用于比较目标变化。partitionBytes、partitionTimers、memberBytes、memberTimers 分别指定每阶段单分区和单机组的容量，scripts 为获批脚本。工作台重新取得来源包、点位快照、解析原件、包用途和严格进度许可，使用 AlarmAdmission 编译。试算计划绑定整份目录原文，换脚本须重新核验。

此链的 DATA.event 为冻结采集流能解析的单设备原报，source 为该读数对应的机组成员。页面当前支持 deviceId、timestamp、properties 布局，采样时刻用毫秒。不可提供均值、推导快照或映射事件。每组最多 16 泵，共用 64 条待排序预算。各成员都给出 PROGRESS 后才按最小进度排空，禁止 CUTOFF。逐泵更新的完整性与有效期由 GroupTemperatureSnapshot.capture 计算。

expected 不能为空。依次对照 TRIGGERED、RECOVERED 和已结算计数窗。计数结果用窗尾毫秒作为 atMillis，value 为按字段名字典序排列、逗号分隔的「字段=结果/状态」。例如 groups=UNAVAILABLE/MISSING_OBJECT 表示机组转换缺少泵级对象标识。仍有待结算计数窗时返回 WAITING。映射事件和计数原件保留在 records，只有 count.out 作为审计终端。

## 四节点表底差值

表计使用同一主体和修订目录，预置 counter-source、meter-delta、interval-report 三份精确发行包。目录字段沿用 ScenarioTrialBundle.Inputs，省略 validMillis，增加 scopeDigest 和 calendarDigest，分别为本次计量范围和完整日历资源的内容摘要。每点容量独立，最多 16 个业务测点。只允许服务端重新取得的已发布日历及其完整分段，禁止从脚本或班报结果推算日报。

- DATA 和 PROGRESS 的 source 使用冻结的业务测点 ID。DATA.event 必须是完整采集原报，包含同次 reading、sampleId、meter、previousSample 和 rollovers。页面支持标准 deviceId、timestamp 和 properties 布局。测量时刻 T 在进度严格越过 T 后才能形成差值。
- CUTOFF 的 source 为 `shift:业务测点ID` 或 `day:业务测点ID`，throughMillis 为相应视图从日历起点连续取得的下一周期右端。atMillis 至少为右端加该节点 delayMillis。只消费本支已登记的到期动作，墙钟、表底进度和另一支的截止均不可替代。没有首段且尚无定时器时不能伪造截止。
- expectedThrough 位于日历有效范围内。所有点的表底进度和两支已结前缀都须达到该边界。expected 按定稿顺序比较，atMillis 为计划截止，value 为 `视图|业务测点ID|周期起点毫秒|周期终点毫秒|覆盖状态|已知量|总量`。视图为 SHIFT 或 NATURAL_DAY。非完整覆盖时总量保持 UNAVAILABLE，缺口和跨界依据保存在 records。

## 时钟与预算

scripts 中每一组 sampleVersion、clockScriptId、expectationId 唯一。steps 按接管顺序给出 Kind、虚拟毫秒 atMillis、来源键 source、首次接收 receivedMillis、边界 throughMillis、事件原文 event，未用字段为 null。实际 JSON 键用 kind。三节点链 DATA 的 event 按 EventRecordJsonCodec 编码，携带原采样时间和有效截止。CLOCK 独立推进运行时钟。PROGRESS 仅用于 STRICT，CUTOFF 仅用于 TIMELY。每个来源只排空严格早于边界的输入，先结旧区间再处理同刻接替。RESTART 关闭并重建算子，保留不可变帧、动作代次、待排序输入与各自进度，属于单次请求内的逻辑重启。

expectedThrough 是各来源至少须到达的边界，expected 为按序的 atMillis、value 数组。窗口值使用去掉末尾零的十进制文本或 UNAVAILABLE，告警为 TRIGGERED 或 RECOVERED。值为 0 可通过。断言不符为 FAILED，待排空或进度不足为 WAITING，完整匹配为 COMPLETED。只对 COMPLETED 签发 passed=true。重复执行有新的隔离命名空间，比较业务时间与结果，不能要求跨运行效果身份相同。

每实例同时至多 2 次执行，每脚本 256 步，每个设备最多 64 个缓存事件，窗口最多 16 个成员，告警单组。每次最多 1024 次回调及收集操作、128 条事件、256 KiB 编码输出。每键状态另服从 SDK 限制。超限返回 413，整轮丢弃，不落部分报告。请求冲突、旧修订、材料不符返回 409，繁忙返回 429。提交未知或网络超时先 GET 原号。只有报告已提交才算接纳，未提交的虚拟执行没有外部效果。
