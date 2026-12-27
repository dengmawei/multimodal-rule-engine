# 具名条件与分流

[判断配置](package/named-condition.example.json) · [路由配置](package/condition-route.example.json) · [逐笔边界](package/boundaries.csv) · [静态冲突](package/static-conflict.json) · [动态冲突](package/dynamic-conflict.json) · [复跑记录](verification.md)

## 接线

| 包 | 算子类型 | 输入与输出 |
| --- | --- | --- |
| named-condition 1.0.0 | condition.evaluate | in 只接一条边，每条输入向 out 提交一次，允许告警和分流并接 |
| condition-route 1.0.0 | condition.route | in 只接一条边。按配置的 condition 选中判断，每条只送往 matched、unmatched、unknown 之一 |

在 `platform/` 运行 `mvn -B -ntp -pl operator-examples/condition-routing -am verify`。测试从本次编译结果构建 `target/packages/*.zip` 和同名 `.digest`。两个 ZIP 各有一个规划及工厂入口，各带 Schema、示例和既有 iframe 校验桥。编排界面和告警生命周期由下游提供。生产类路径只需要平台 SDK 和契约，旧温度包与校验器仅作测试依赖。

**持续告警接判断的 out。** 声明输入 `completeChangesRequired=true` 并核对所需具名字段，读取完整修订，包含重复高温、未知、失效和降温。主路继承原来的变化完整性，原本不完整的 APPEND 不会变为完整。旁路一律为 `completeChanges=false` 的 APPEND，避免下游误以为可维护开关。原 UPSERT 的结果键与修订号在旁路保存为字符串 `sourceResultKey`、`sourceRevision`。工作台的 GraphSemanticAnalyzer 按目标端口要求比较契约，缺失完整变化时会把 INPUT_EVENT_INCOMPATIBLE 关联至具体连线。不要将三路分别接入告警，也不能先仅保留变化值。

## 数据和判断

- `kind` 对应单一记录类型。`fields` 只列所需输入。每个字段必须在上游契约声明且必传，缺测用可空类型和显式 null。保留未参与计算的字段、对象、事件时间、窗口、质量和修订。选择 DECIMAL 时指明 precision 和 scale，按实际值比较，显示舍入不参与决策。数值类型还支持 INT32、INT64、FLOAT64。单位代码精确匹配，摄氏度示例用 Cel。换算、跨对象关联和资产参数冻结均在上游完成。
- 每个判断给出唯一 `id`，在 `all`、`any` 中选一组，可用 `not` 对整组取反。字段、判断、每组子项各 1 至 32 个。数值支持 GT、GE、LT、LE、EQ、NE，用两个条件描述区间。右值用 `value` 加同单位 `unit` 或同类型同单位字段 `other`。STRING、BOOLEAN 支持 EQ、NE 和字面量集合 IN。AVAILABLE 明确检查非空。不存在的字段、判断互引和单位不符均在规划时拒绝。
- 每项独立检查数据前提。`requires` 指向布尔字段，只有真才允许继续。`validUntil` 指向 TIMESTAMP，按事件时间在截止点即失效，未到期时也保留原字段。没有自动续期或定时器，失效重算须由上游或宿主驱动。BAD 使判断未知。UNKNOWN 使测量判断未知，明确声明为 AVAILABILITY 的布尔状态可以单独判断，例如均温缺失时成员是否齐全。
- `condition_<id>` 为 TRUE、FALSE、UNKNOWN，`reason_<id>` 为已知时的空串或未知的原因（UNAVAILABLE、MISSING/字段、REQUIREMENT/字段、EXPIRED/字段）。全部满足遇假即假，任一满足遇真即真，其余含未知时为未知。取反保留未知。数据前提失败直接未知，不参与组内短路。
- `exclusive` 可选，指定一对互斥判断，例如 hot 和 cool。可证的单字段常量阈值重叠在 /exclusive 拒绝。跨字段或动态右值保留逐条判断，同时成立时保留两个 TRUE，在 `conditionConflict` 输出 `hot/cool` 并报告 CONDITION_CONFLICT，其他记录为空串。告警端应中止未满候选并保持开关，禁止择一执行。未声明互斥关系的独立判断允许同时成立。

## 能力边界

两包提供 PORT_DISCOVERY_V1，要求 STAGE_EXCHANGE_TIME_V1，使用毫秒事件时间和同步 onEvent。支持单一 APPEND，或当前阶段时间协议允许的完整机组 UPSERT（groupId 结果键、effectiveTime 时间字段）。不接受删除、撤回、混合模式或联合分支。没有私有可变业务状态、托管时钟、外部写入及逐条查询。宿主仍需按计划核验键域、精确包与配置指纹、提交位置、时间进度和目标能力。重新装载重演只证明纯计算可重复，提交、去重及故障恢复由宿主管理。
