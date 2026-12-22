# 采样组 SDK 兼容矩阵与样包

[任务 #52](https://github.com/dengmawei/multimodal-rule-engine/issues/52) · F2 模板与画布的后端契约 · [原始位置和触发](README.md) · [独立预期](../pump-samples/README.md)

## 包作者和画布共用的声明

[PressureSample](../../package-service/src/test/java/testplugin/PressureSample.java) 同时演示规划、工厂和分组回调。[样包生成测试](../../package-service/src/test/java/io/gewu/platform/packages/validation/SamplingPackageTest.java) 保留清单、组包步骤和反例。SDK 主版本仍为 1，旧接口签名和原有端口 JSON 不变。

在图修订内用 `nodeId` 区分同类型节点。端口局部唯一，字段以 `SamplingPort.FieldRef(nodeId, portId, fieldId)` 引用。字段 ID 沿用端口的 `FieldRequirement.path`，使用公共 `Identity` 规则。禁止按展示名或下标重绑。断线后保留引用，重连时用 `SamplingPort.from` 和 `require` 复核归属，按原有规划契约校验类型、单位和继承。

| 样包端口 | 唯一 recordKind | 必需字段 | 独立预期 |
| --- | --- | --- | --- |
| reading | INPUT | point 字符串，pressure 十进制 (8,2)，MPa | P001 的入口 0.30、出口 1.00 |
| difference | ROW | delta 十进制 (8,2)，MPa | 出口减入口，0.70 |
| paired | COLLECTION | members 为对象数组，每行有 point、pressure | 两行，按 MAP 字符串键得到 inlet、outlet |

分组端口必须有字段，集合必须含非空行结构的数组声明。节点的输入输出方向仍由 PortContract 指定。采样组以原位置集合派生 ID，业务键取冻结规则的 subjectId。来源适配者核验原文和解析修订、将组内事件映射到输入端口，并在提交层查重。未齐组由归组侧保留，禁止提前调用。算子只提交输出意图。

## 兼容矩阵

| 原包与宿主 | 准入或拒绝 |
| --- | --- |
| 旧 OperatorFactory 和 Operator，无分组声明 | 原入口可构造。旧 KEYED_STATE_V1 保持原适用范围，不推断分组能力 |
| 新包 | 同时在 requiredCapabilities、providedCapabilities 声明 SAMPLING_GROUP_V1。工厂使用 @SamplingEntry，create 协变返回具体 SamplingGroupOperator 实现类，安装只核验类型和构造，不执行算法 |
| 只声明一侧、仅旧工厂、只改清单版本 | 分别拒绝 SAMPLING_CAPABILITY_MISMATCH、SAMPLING_CALLBACK_REQUIRED、SAMPLING_PACKAGE_MISMATCH。后两者在入口构造前拒绝 |
| 新接口误走单事件路径 | 样包拒绝 SAMPLING_GROUP_REQUIRED。旧计划的准入集合未扩张，不能转调固定算法 |
| 规划宿主缺 MAP 能力、节点越过清单申请 MAP | 分别拒绝 PLANNING_CAPABILITY_MISSING、SAMPLING_DECLARATION_MISMATCH。可选声明不能替代必需能力 |
| 重复字段、集合缺行结构，或状态超出宿主预算 | SAMPLING_PORT_INVALID 或 SAMPLING_STATE_LIMIT，不能取得可执行节点 |

安装以空间、ZIP 摘要和 SDK 指纹绑定，重读原包时核对 JAR 字节。隔离请求修订 4 携带 packageId、packageVersion、operatorType，与工厂声明逐项比对，旧请求继续使用修订 2/3。注册复核同一清单和入口回执。升级时同步更换 contracts、operator-sdk、验证/规划运行目录和消费服务，按新指纹重新验证。旧验证记录不能直接换写摘要。

分组状态要求 KEYED_STATE_V1，VALUE 和 MAP 分别加 MANAGED_VALUE_STATE_V1、BOUNDED_MAP_STATE_V1。复用 StateDescriptor，按节点和业务键隔离。此同步配置每键最多 16 个声明，字节上限合计 16,384，VALUE 至多 1 项，每个 MAP 至多 256 个字符串键。使用 public-value-json 格式 1，无命名空间、无 TTL。样包进一步收紧为计数 16 字节、最近读数 2 项共 256 字节。恢复时复核运行、节点、包摘要、对象、状态名称与已有值。工作副本与输出一并作为候选返回，失败时抛弃本轮。上层持有者负责原子提交及结果未知查证。

## 独立复测

从 platform 目录运行，使用 Java 17、Maven 3.9 和 Python 3.11。仓库和镜像参数见[构建说明](../../README.md)。专项命令对没有同名测试的依赖模块允许空选择，须分别核对两个目标测试的执行数。

```powershell
python -X utf8 build-support/local-integration/pump_reference.py
python -X utf8 build-support/local-integration/sampling_reference.py
mvn -B -ntp verify
mvn -B -ntp -pl package-service,worker-service -am test '-Dtest=SamplingPackageTest,SamplingPackageIT' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-FileHash package-service/target/sampling-package/pressure.zip
```

专项命令先在 `package-service/target/sampling-package` 生成 pressure.zip、node.json 和 sdk.txt，再由 [Worker 专项](../../worker-service/src/test/java/io/gewu/platform/worker/host/SamplingPackageIT.java) 复核本轮制品并隔离加载。不同构建的 JAR 字节和展开目录指纹可能不同，始终用同轮材料。测试仅信任本次构造的样包，不向部署环境添加信任项。

## F2 复核记录与交接

2026-12-22，Windows 11 x64，Temurin 17.0.19、Maven 3.9.10、Python 3.11.9。基线 [347d683](https://github.com/dengmawei/multimodal-rule-engine/commit/347d6839c0584cce976fc7d5e5564febb2021c12)，实现与样包源码 [3623dc5](https://github.com/dengmawei/multimodal-rule-engine/commit/3623dc552377625ab88014302b260f36a69902f2)。初次离线编译未命中依赖缓存，改用本机已有仓库并指定项目 Central settings 后重跑。Maven 使用 UTF-8、英文环境和离线缓存。

| 核对项 | 实测与差异 |
| --- | --- |
| 独立样本 | 复算温度 13 条、交付与订阅 22 条、计算 216 条，两帧事件与回执均一致。仅校验输入基线 |
| 入口、规划和状态声明 | SamplingPackageTest 共 4 项通过。精确包构造两个入口，版本改为 1.0.1 时构造数为 0。旧包加载、缺能力拒绝和越界拒绝与矩阵一致 |
| Worker 隔离加载与回调 | SamplingPackageIT 1 项通过。未齐组拒绝，补齐后组 ID 与 [receipt-2](../../execution-plan/src/test/resources/sampling/v1/receipt-2.json) 一致，计数为 1，压差 0.70 和集合两行与手算一致 |
| 失败与恢复 | 重复输入、第三键、300 字符键、跨泵快照、超 256 字节的恢复值均被拒绝。失败后原计数仍为 1，原位置各加 100 后同值新组 ID 改变，恢复计数为 2，输出值不变 |
| 本地全量 verify | 20 个模块成功，793 项测试，失败、错误、跳过均为 0。工程检查通过，SDK 编译依赖仅 contracts。全量含上述 4 项包测试，Worker 专项另跑 |

专项实测 pressure-sample 1.0.0 的 ZIP 摘要为 `sha256:242cb307440095505227d55027aa25b77f0753283e1a7bbf49841e916fe5b33b`，同轮 SDK 指纹为 `sha256:d2b73cf941ee2026526697959917f86982cf0f780656556c1dc233117d861672`。报告见对应模块 target/surefire-reports 下的 SamplingPackageTest、SamplingPackageIT。

F2 本次覆盖包声明、发现、解析与单节点回调。未执行 MySQL、MinIO 安装与重启恢复、Kafka 消费、多节点调度、浏览器或代理联验。C44、C45 接入冻结输入、按键快照及整轮提交，沿用原位置查重和提交可见性。C62、C63 可替换样包复测接口、单位与预算。C42、FE05 可按精确包和稳定字段引用冻结模板、连线与断线信息。正式调度仍需对应执行配置准入。
