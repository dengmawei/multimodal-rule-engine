# 多角色资产快照 v2

对应 [#48](https://github.com/dengmawei/multimodal-rule-engine/issues/48)，基线 [c212a94](https://github.com/dengmawei/multimodal-rule-engine/commit/c212a9482c0f002c477b5296e0e5bbd645b948e6)，代码和样本 [1cf50d0](https://github.com/dengmawei/multimodal-rule-engine/commit/1cf50d083c6b5fb1dd91b02c916c911bf73e26af)。[公共契约](../../contracts/src/main/java/io/gewu/platform/contracts/MultiRoleSnapshot.java) · [编解码](../../contract-json/src/main/java/io/gewu/platform/json/AssetBindingSnapshotJsonCodec.java) · [冻结入口](../../asset-service/src/main/java/io/gewu/platform/asset/AssetManagement.java)

## 从采集点到业务点

- 一级映射沿用[来源目录](../source-catalog/README.md)的 `PointKey`。空间、来源实例、设备、点码共同定位采集点。采集点 ID 来自已登记的设备字段。流 ID、流修订、解析修订及路径参与读数校验，换解析修订不能把旧读数带入新声明。
- 二级绑定将采集点映射到 `BusinessPointKey(spaceId, assetId, businessPointId)`。换绑保留业务点身份，按业务点推进 `bindingRevision`。模板点、成员角色和部件角色随解析结果返回。一个设备可提供多个字段，一个成员可取多个设备和来源，单个采集点或业务点不能重复占位。
- 受信资产侧传入 `RoleSelection`，包含部件角色到模板点的映射、属性规格及逐成员角色和静态值。每个成员都须具备全部所选角色和属性，类型与单位精确匹配，无隐式换算。示例中 `pump` 为成员角色，`inlet`、`outlet` 为部件角色，额定功率为 FLOAT64、kW。负载率计算方仍需检查分母为正。
- `AssetManagement.freezeRoles` 在空间目录锁内检查机组修订和完整成员集，从目录读取继承点、业务点 ID 与绑定修订。每个流修订读一次声明并批量核验设备字段，写入后复核授权时效。失败整笔回滚。返回的 `SnapshotRef` 由调用方保存，不推进目录编辑修订，不加入旧单流选点器的版本列表。
- 快照正文复用 `asset_binding_snapshot`。同空间、机组、快照修订共用唯一键，跨格式也不能覆盖。结果未知时按原修订和原选择重试，目录已变先复核旧引用。同修订异正文拒绝。历史读取只依赖精确引用、当前授权与冻结正文。
- 旧入口 `read`、`held` 只供 v1 调用。两代并读使用 `readAny`、`heldAny`，按实际类型分支。持有者仍须由宿主指定，释放后迟到重试不能重新占用。每份 v2 构建一次 `resolver()`，声明外的流或错误字段显式拒绝，已声明但未选中的点返回空。业务计算按快照引用和资产 ID 配对。
- 摘要输入为 UTF-8 紧凑 JSON `["asset-binding-snapshot-v2",[2,spaceId,groupId,revision,content]]`。对象键排序，流集合按各自规范 JSON 排序，流内字段顺序保留。静态值、角色、绑定修订均参与 SHA-256。v1 的格式、摘要域和两份原始样本保持原样。

## F1 与 F4 独立预期

[来源原文和流](../../contract-json/src/test/resources/source-catalog/v1/) · [业务清单](../../build-support/local-integration/pump-samples/v1/pumps.csv) · [消费测试](../../contract-json/src/test/java/io/gewu/platform/json/MultiRoleSnapshotTest.java) · [持久化探针](../../build-support/local-integration/MultiRolePersistence.java)

| 输入 | 独立预期 |
| --- | --- |
| F1 [R3 同码不同源](../../contract-json/src/test/resources/asset-snapshot/v2/snapshot-3.json) | 两个 D001 在分区 0、位置 100 各有进出口。local 两点归 P001，hybrid 两点归 P002，四个绑定均为修订 1。额定功率按清单取 100、200 kW |
| F4 [R4 跨设备同泵](../../contract-json/src/test/resources/asset-snapshot/v2/snapshot-4.json) | P001 入口保留 local D001，出口改用 hybrid D002 的 properties.p_out。只有 P001.outlet 变为绑定修订 2。P002 仍取 hybrid D001。原文替换设备号合成 D002，旧出口在 R4 不再命中 |
| 百泵压差生产范围 | 按[已确认范围](../../build-support/local-integration/pump-samples/v1/scope.json)排除直报 P062，P061 缺出口时 197 项拒绝。补 D061.outlet 后共 99 台、198 项，D061 出口解析回 P061.outlet。消费侧机组不在此次生产范围内 |
| [19 个拒绝样例](../../contract-json/src/test/resources/asset-snapshot/v2/invalid-snapshots.json) | 每条从 R3 重新开始。按 path 替换 value，未提供 value 则删除，核对 code。单位、类型、漏项、重复绑定、跨空间、版本和摘要分别拒绝，越权不返回成员路径。另将 R4 的 D002 改回 D001，完整点键重复须拒绝 |
| 旧版 [R1](../../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json) 和 [R2](../../build-verification/src/test/resources/point-contracts/v1/snapshot-2.json) | 两份原摘要分别以 e3bf197b 和 73267d83 开头，测试固定完整的 64 位十六进制值。旧版正文误标为格式 2 时旧入口在 /formatVersion 报 UNSUPPORTED_VERSION |
| 持久化和恢复 | 缺绑后 R3 不存在。补绑后旧机组修订拒绝，新修订可冻结 R3 并原样重试。占用 R1 或换绑后覆盖 R3 均冲突。写入 R4 后另一 JVM 仍能读取 R1、R3、R4 和所持 R3。撤权拒读，释放后拒绝迟到持有 |

## 复跑

在 `platform` 目录执行。离线 Maven 需缓存依赖。Windows 持久化探针使用全量构建生成的控制服务 JAR 里的模块和驱动。将环境变量 `MYSQLD` 指向本机 MySQL 8.0 的 mysqld.exe。探针只用临时目录和随机回环端口，独立计算两份 v2 样本摘要，再由两个 JVM 分别写入和复读。初始化、连接或断言失败均非零退出。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp -pl asset-service -am verify
mvn.cmd -o -B -ntp verify
python -m venv target/asset-env
$python = '.\target\asset-env\Scripts\python.exe'
& $python -m pip install -r build-support/local-integration/requirements.txt
& $python -X utf8 build-support/local-integration/pump_reference.py
& $python -X utf8 -m unittest discover -s build-support/local-integration -p 'test_*.py'
& $python -X utf8 build-support/local-integration/multi_role_snapshot.py --mysql $env:MYSQLD
```

## 实测与差异

2026-12-22 北京时间，Windows 11 x64，Temurin 17.0.19，Maven 3.9.10，Python 3.11.9，MySQL Community Server 8.0.46 / InnoDB。使用合成样本和全新临时实例。

| 检查 | 观测 |
| --- | --- |
| 模块专项 verify | 18 + 15 + 45 + 6 = 84 项通过，无跳过。上表的同码隔离、跨源换绑、百泵补绑、19 个变体、额外的键冲突和旧摘要均符合预期 |
| 全量离线 verify | 20 个模块成功，Surefire 772、Failsafe 7，失败、错误、跳过均为 0。含工程约束和原有 v1 消费测试。全量开始时含 4 个新编解码测试，运行中新增百泵测试并修正旧入口对误标版本的诊断，另跑上述专项覆盖最终 5 个用例。两轮重叠不累加 |
| 独立样本与本机工具 | 均温 13 条、交付和订阅 22 条、计算 216 条，逐行差异 0。Python 回归 50 项通过 |
| 真实持久化 | 资产库 3 次迁移、6 张业务表。两个 JVM 对照写入和恢复均通过。核过控制服务包内 contracts、contract-json、asset-service 与专项产物逐字节相同。R3、R4 的摘要与独立 Python 结果相同，正文逐字段一致，缺绑、修订占用、撤权和迟到持有均按上表拒绝 |

首轮静态类型手写为字符串，公共类型写出带标签的对象，导致 R3、R4 摘要不一致。已使用统一的 `ValueType` 标签读写，独立重算后通过。旧版读取器在进入 v2 字段校验前即拒绝不支持的版本。未修改旧样本或放宽原有断言。

## 交接范围

- C61、FE03 沿用完整来源点键，目录完整性和版本约束见[来源目录](../source-catalog/verification.md)。C63、FE04 可复用 R3 → R4 的业务点定位、静态属性、换绑修订和拒绝样例。
- C44、FE10 用明确选择的生产成员、角色与快照精确引用规划。补绑不等于确认范围。P062 直报不占成对生产绑定，消费侧仍按[业务样本](../pump-samples/README.md)定义成员。
- 本次只验证契约、资产服务及临时 MySQL。未连外部目录、真实 Kafka 或生产授权，未验证运行时跨流计算、分布式故障恢复、浏览器和代理。静态属性和角色由受信资产方提供，编辑接口、目录同步、发布和前端选择器由后续任务接入。
