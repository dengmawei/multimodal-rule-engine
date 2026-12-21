# G1 实时均温的执行计划与准入契约 v1

[工作台预览、差异与准入记录](point-admission/README.md)提供四个算子规划器生成的计划、授权样例及控制服务复跑方法。下文保留 v1 离线基线。

[发布与运行生命周期](point-lifecycle/README.md)说明单机运行如何独立保留发布和运行引用、查证命令及阻止失权提交。

[均温隔离试算](point-trial/README.md)记录同一修订的整图与节点报告，以及正式分区和外部接收端的前后对照。

[Kafka 多分区与常驻 Worker 验证](point-routing/README.md)记录同一冻结均温规则下的三分区归并、双机组分发、并发调度与逐条对账。

[固定规划输入](../workbench-service/src/test/resources/group-temperature-plan/v1/plan.json) · [独立宿主样例](../workbench-service/src/test/resources/group-temperature-plan/v1/host.json) · [端口声明](../workbench-service/src/test/java/io/gewu/platform/workbench/graph/temperature/TemperaturePorts.java) · [规划、事件与准入测试](../workbench-service/src/test/java/io/gewu/platform/workbench/graph/temperature) · [七个业务分支](../build-verification/README.md)

## 如何核对四个节点

从仓库根目录执行以下命令。JDK 17 和 Maven 3.9.x 即可，定向参数允许上游模块没有同名测试。

```powershell
mvn -B -ntp -f platform/pom.xml -pl workbench-service -am test '-Dtest=TemperaturePlanTest,TemperatureEventTest,TemperatureAdmissionTest,GraphSemanticAnalyzerTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```

工作台测试调用 `GraphSemanticAnalyzer`、`StagePlanner`、`ExecutionPlanVerifier` 和 `ExecutionPlanCodec`。打开 `platform/workbench-service/target/group-temperature-plan/` 下的 `fixed.json` 查看完整计划，`fixed.digest` 保存该 UTF-8 正文的摘要，`events.jsonl` 按顺序给出两条读数、一个集合和一个均值。测试只写 target，v1 正文摘要单独锁定在测试中。

| 节点与角色 | 精确包与算子类型 | 输入 ← 上游输出 | 展开后的业务职责 |
| --- | --- | --- | --- |
| input · SOURCE | point-input 1.0.0 · gewu.point.input | point-input-v1 | plant-a 中 topic-instance-7 的 pump-temperature 流修订 1、解析修订 3。按毫秒时间戳选择 properties.de，经冻结快照取得业务点、泵和机组 |
| associate · OPERATOR | member-association 1.0.0 · gewu.member.association | sample ← input.reading | by-group 边按 groupId 做 KEY_BY。G1 内分别保存 P101、P102 的最近采样，全员有效才发出集合 |
| mean · OPERATOR | set-mean 1.0.0 · gewu.set.mean | collection ← associate.members | complete 边沿组键 FORWARD。逐泵等权，算术均值，不按上报次数加权 |
| output · SINK | result-output 1.0.0 · gewu.result.output | result ← mean.average | publish 边沿组键 FORWARD。V3 通过 receipt-output-v1 发布每个结果到 A 的绑定修订 7，包括同值的新结果 |

每个端口只允许一条连接。时间采用 point-event-time-ms-v1、EVENT_TIME，精度 1 毫秒。所有边有序、APPEND、无删除，使用 Quality.unknown()，不会凭空推断设备质量。四阶段同步执行声明为 NONE，资源类 standard，发布策略 every-result。无隐式丢弃出口。

四个包的后端 SDK 主版本均为 1，使用现有 Manifest.Compatibility 的前端桥接主版本 1、Java 17 及 wp01-candidate-1。每个节点同时锁定包摘要、目录代次及验证尝试。样例摘要取 UTF-8 文本 `offline-fixture/<packageId>/1.0.0` 的 SHA-256，专供离线对照。样例包回执位于测试源码中，不能用作安装包、可执行证明或授权。正式链路仍须由包服务验证原包字节、安装状态、清单、资源上下文和规划回执，按空间持有并核验 PLAN、RUN 引用。

### 三类输出与事件

所有载荷字段必填且非空。输出意图用 OutputRecord 表达，宿主增加事件 ID 和 trigger 追踪引用构成 EventRecord。事件的触发身份由来源实例、分区、位置、采样子项和机组共同确定，均值保留使本组到齐或更新的那条采样引用。样例的事件 ID 在这份固定输入内有效。

| 输出端口、种类 | entityKey | 载荷字段 |
| --- | --- | --- |
| reading · reading | 泵 ID | groupId、assetId、businessPointId、subItem 为 STRING，partition 为 INT32，position 为 INT64，temperature 为 FLOAT64 ℃ |
| members · complete-set | 机组 ID | groupId 为 STRING，members 为对象数组。每项保留读数中的泵、业务点、采样子项、分区、位置和温度，另存 sampleTime 为 TIMESTAMP。数组字段单位 ℃ 约束各项 temperature |
| average · group-mean | 机组 ID | groupId 为 STRING，memberCount 为 INT32，mean 为 FLOAT64 ℃ |

[快照修订 1](asset-binding-snapshot.md)与完整内容摘要同时写入 input 和 associate 的配置和依赖证明。位置 100 的 D1.de 经 cp1de、bp101de 得到 P101 的 10 ℃，位置 101 的 D2.de 经 cp2de、bp102de 得到 P102 的 40 ℃。两条读数时间相同、身份不同，分区键都是 G1，均值 25 ℃。非驱动端 nde 不进入集合。误将 input.reading 接入 mean.collection 时，工作台返回 `INPUT_EVENT_INCOMPATIBLE`，定位到目标节点 mean、端口 collection、错误边和字段 members，阻断下游解析。

关联状态 latestByAsset 归 associate 所有。按机组分区，MAP 以泵 ID 为 STRING 键，值为一个成员对象，public-value-json 格式修订 1，每组最多 2 项、16384 字节。宿主须支持 KEYED_STATE_V1 及此状态格式。每个新采样先覆盖本泵，再按触发时间核对所有成员，年龄须满足 `0 ≤ age < 15000 ms`。14999 仍有效，15000 时等待补齐。业务有效期独立于持久状态清理。重投同一采样不触发新结果，同值新采样仍触发。边界、同值和重投的数值预期见[独立逐步表](../build-verification/src/test/resources/group-temperature/v1/expected.csv)。

## 两次准入

表中每一列均按该时刻的证据独立评估。启动列假定已有待启动的冻结计划，不能据此绕过发布。发布后撤权、禁用包或丢失能力都能阻断启动。先检查空间、组、流、包和目标绑定授权，再检查目录、快照、完整计划和能力，最后评估空位与流量。授权失败不披露快照成员。

| 当次条件 | 发布 | 启动 |
| --- | --- | --- |
| 两泵完整绑定，能力与权限齐备 | PUBLISHABLE | STARTABLE |
| 缺少 P102 绑定 | BINDING_MISSING | BINDING_MISSING |
| 修订 2 新增 P103，试图替换已锁定的修订 1 | SNAPSHOT_MISMATCH，重新规划 | SNAPSHOT_MISMATCH，禁止偷换分母 |
| 算子包 SDK 主版本为 2 | SDK_MISMATCH | SDK_MISMATCH |
| 宿主缺少必需的键控状态能力 | CAPABILITY_MISSING | CAPABILITY_MISSING |
| 能力齐备但暂时没有空位 | PUBLISHABLE | WAITING_CAPACITY，等候后重新核验 |
| 当前权限已撤销 | SCOPE_DENIED | SCOPE_DENIED |
| 流量未知，其他条件齐备 | PUBLISHABLE，提示估算缺失 | STARTABLE，提示估算缺失 |

无论流量是否已知，表内硬性条件与等待结论保持一致。目录缺包、包被禁用、版本、类型、摘要、目录代次或验证尝试冲突返回 PACKAGE_MISMATCH。成员清单与冻结快照不符返回 MEMBERS_CHANGED。已发布计划与基线不符返回 PLAN_MISMATCH。新增 P103 后若仍能按授权取回原修订，旧运行继续按原两泵解释，采用三泵必须重新确定状态上限、分母和版本。

## M1 发布计划复跑

1. 在受控环境完成真实包安装、授权、固定版本发布。先在先行验证引擎和工作台两端独立固定同一组已验证的真实包与资源。用评审过的新版本样例替换离线包身份和相应证明，保留 v1 历史基线。不得从待测计划复制字段作为期望值。直接拿真实包对照离线摘要会报告差异。
2. 从发布存储导出 ExecutionPlanCodec 原始规范正文，单独从发布回执取得正文摘要。另导出经授权的当次宿主证据，字段见 host.json，排除令牌与凭据。以下变量分别指向计划文件、独立摘要字符串（含 sha256 前缀）和证据文件。路径使用绝对路径。

```powershell
mvn -B -ntp -f platform/pom.xml -pl workbench-service -am test `
  '-Dtest=TemperaturePlanTest,TemperatureEventTest,TemperatureAdmissionTest' '-Dsurefire.failIfNoSpecifiedTests=false' `
  "-Dtemperature.publishedPlan=$publishedFile" "-Dtemperature.publishedDigest=$publishedDigest" `
  "-Dtemperature.publishedHost=$hostFile"
```

3. 三个参数必须同时提供。全部省略时仅执行本地编解码演练。逐份核对正文摘要、规范编码及结构，再比较节点、配置、包绑定、连接器、端口与事件、快照、状态、宿主需求、阶段、边、路由、终结策略、规划规则和三类指纹。运行 ID、调度副本、Worker 地址、持有代次、追踪 ID 与发送尝试属于运行信封，可变化。包验证尝试、逻辑节点和端口 ID 仍须固定。对照成功后还应在实际启动时刷新授权和容量，按独立预期表回放七个分支。

## 当前协议缺口

- ExecutionPlan 未直接携带包 ID、语义版本、SDK 及当次授权。目录与宿主样例分开核对。真实发布回执与宿主证据的可信导出、引用获取和撤销联动仍需联调。
- 现有点时间计划能保存依赖摘要和配置内的快照引用。完整资产绑定正文由资产方保管。通用阶段关系仅表达成员映射，无法替代带模板、业务点、修订和权限的完整快照。
- 公共类型可表达数组元素结构，嵌套 FieldSpec 缺少单位字段。当前在 members 声明温度单位，字段含义由本版本约定。通用事件编码也不证明成员互异、全员到齐、时效或逐泵等权，需要算子按快照复核。
- 旧样本执行器的设备键 VALUE 状态、有限来源和捕获输出覆盖不了本计划的分组 MAP、持续输入和可靠目标交付。离线 STARTABLE 仅表示给定宿主证据满足契约。实际 Worker 能力、部署预留、状态恢复和回执查证仍需在真实执行路径验证。
