# 多角色资产输入、同对象关联和基础计算

[配置样例](package/examples.json)中的技术标识用于字段选择和连线。正式接入由宿主确认资源、授权、图边与精确包摘要。四包均为 2.0.0，沿用 Java 17 和公共 SDK 1 的 SAMPLING_GROUP_V1，不改历史均温包。

| 包 ID | 算子类型 | 入口和契约 |
| --- | --- | --- |
| asset-input | asset.input | [配置](package/asset-input.json)选择一份资源及一组角色。无画布入边，每个角色独立输出 INPUT，数值字段与端口同 ID |
| same-asset | asset.associate | [配置](package/same-asset.json)按业务键取各角色最近值。默认任一角色更新，指定触发用 `"trigger":"specified","triggerRole":"outlet"` |
| periodic-asset | asset.periodic | [配置](package/periodic-asset.json)复用关联逻辑，单独要求 EVENT_TIME_TIMER_V1。周期按 Unix 毫秒整数倍对齐，首次计划严格晚于首报 |
| field-arithmetic | field.arithmetic | [配置](package/field-arithmetic.json)选择 INPUT 或 ROW，唯一入端口 input。并列公式仅读取原始输入，输出端口 row |

## 规划和接入

1. 宿主按授权读取、验签并持有多角色 v2 快照，按范围创建一次 `resolver()`。用 [FrozenAssets.project](src/main/java/io/gewu/examples/fields/FrozenAssets.java) 生成 ResourceSnapshot。输入要求 readPoints，属性计算要求 readAttributes。两者按需投影，组 ID 取自已授权上下文，精确摘要固定在 fixedDependencies。宿主负责保证同图使用相容的空间、成员及修订，换版重做规划。
2. 来源持有者按原始位置核对重投，按采集点码填写 SamplingEvent.Report.points。把 resolver 命中的所选读数经 [DataInput.reading](src/main/java/io/gewu/examples/fields/DataInput.java) 转换，按对象和采样组一次调用已加载输入包。组的 subjectId 必须是业务资产 ID。每一角色须匹配冻结点、来源设备、流、解析修订、原时间及位置。未命中所选角色不调用。未齐组和报文重投由上层结算。多个设备拆报按各自实际来源成组，关联状态按同资产取用。
3. 每个关联角色显式保存上游 node、port、field、kind、unit 和采集点码 point。所有角色必需，时效为 `0 <= 目标时刻 - 原时间 < ageMs`。仅接受事件时间、追加模式、asset 文本键和 FLOAT64 数值。解析器和宿主依次核验稳定引用、字段类型和单位。按组先更新后决定，未触发和等待均可有待提交状态。失败须丢弃整轮候选。每键最多 32 个角色，周期另占一个计划项，MAP 总计上限 16 KiB。
4. 实时分支各设关联节点。周期分支需要宿主在下一笔晚于到期时间的采样前结算定时动作，维护状态和定时意图的共同提交，不能用后到的值覆盖待结算时刻。失效或缺项时停止空转，收到新报后重新注册。现有 SamplingGroupRunner 缺少采样组内定时和定时行路由能力，必须拒绝周期包。详见[验证记录](verification.md)。
5. 计算配置的 inputs 固定上游业务字段全集，更换或删除后须重新解析。默认 retain 为 all，results 仅留结果，selected 按 selected 数组保留指定字段，三者均追加结果。业务字段 ID 为字母开头、至多 64 位字母数字或下划线。来源字段继承 EventContract.Field，公式行 ID 即新增字段 ID。元数据 sampleGroup、fieldTimes、changedRoles、fieldErrors 受保护，不属于可选业务字段，pointId 随输入单值提供。

## 计算和失败

- 每条公式至少引用一个实时字段。允许十进制常量、`$属性`、括号、负号及四则。使用 DECIMAL128 计算，输出有限 FLOAT64。加减单位必须相同，乘除支持无量纲因子和同单位比值。暂不生成复合单位。无量纲结果可设 percent 为 true，转百分数一次。属性可显式要求 positive，额定功率样例开启该项。属性更新无事件入口，变更只对重新冻结并重新解析后的新运行生效。
- 发现阶段失败返回 FIELD_CONFIG。错误来源、授权、属性和固定零分母在规划阶段阻断，例如 FIELD_BINDING 的 `FIXED_DIVISOR/P101/load`。等待或失效诊断含 WAITING_FIELD、STALE_FIELD、FIELD_UNAVAILABLE，未触发为 NOT_TRIGGERED。交接丢失、跨对象、快照不符和状态写入失败均为整轮失败。
- 公式结果均为必有但可空字段。动态除零、溢出或依赖不可用时，只有相关结果为 NullValue，fieldErrors 给出 `字段/原因码`，其他公式按原输入继续执行。下游按所选字段判断可用性。fieldTimes 记录各输入原时间，公式取所引用动态字段的最新原时间，eventTime 为本次计算目标时刻。目标跳过、虚拟点失效和重试仍属下游责任。
