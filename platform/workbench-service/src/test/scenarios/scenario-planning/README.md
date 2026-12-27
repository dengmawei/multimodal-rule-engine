# 五场景预检和保存联验

[接口与升级对照](../../../../scenario-planning.md)。本目录为本地受控样本，JSON 来自 2026-12-27 的 verify，只整理缩进。每份包括建图请求、同一草稿和计划预检快照。电量两种路径分别见 METER 和 POWER。包摘要来自本次生成的 ZIP，重新构建后应以实际制品为准。初次两轮复跑仅 PRESSURE 的模拟输入字段顺序不同，影响快照摘要及依赖它的指纹。

## 候选与使用证据

干净起点和启动时 origin/main 均为 22171dea9cc721550785b85891b8dd7c364a13fe。实现 2dc70003f2f10474eb61a408e76137b4b1d06fe2。按协调要求合入 C98 #169 固定 99672843d3920fe8ccb47d18b35fcb81b2dc9ea6，分支合并 a90c86e7102a31e6318fe4a5ca5454f30fb3b661。保留 plugin-verifier 与双方测试依赖并去重，GraphRunPreparation 和 V008 未改。联验代码 f64aa6554f92dd797b60bfbe2add0bc3841f2893。主线集成提交待协调端填写。

| 前置 | 主线合入 / 开发版本 | 使用与核对 |
| --- | --- | --- |
| C76 #138 | 04bd3a4 / 9d3b5a9 | WorkbenchMessages.Resource 和 contract-json 的 workbench/v1/draft.json，沿用五字段草稿 |
| C80 #143 | 888911a / 88ef23a | HttpPointSnapshots 读取计量资源，MeteringResourceJsonCodec、MeteringScope.requireAdditive、日历 |
| C87 #153 | 13ab954 / f59b15d | 两阶段原件经 OperatorPlanAdmission.Proof.capture，受管能力按 ManagedProfile 复核 |
| C90 #159 | 6683972 / af9593c | PRESSURE、REALTIME，资产输入、关联、字段运算、关系分组和集合统计 2.0.0 |
| C91 #160 | 9ab5eff / eb93556 | WINDOW，窗口统计到同窗，保持法有效截止 |
| C92 #161 | 423c100 / 07f9f0c | ALARM，具名条件到持续告警 |
| C93 #162 | ec0535e / dbf43e8 | ALARM，显式事件映射到机组计数 |
| C94 #163 | d5b4563 / d33b971 | POWER，功率积分 |
| C95 #164 | 95e7158 / ba8e12f | METER，表底差值分班次、自然日，受管算子 1.0.0 |

Windows 11、Temurin 17.0.19、Maven 3.9.10、Node 24.14.1、npm 11.11.0。配置以联验代码的 application.properties、config-examples/nacos/workbench-service.yaml 和 properties.example 为准。scenario-forms.json blob 9dff3fb66eeae27ebda16f2d563eb50a70f49d65。时间许可默认 []，测试按 plant 空间和绑定摘要显式注入。

## 复跑

从 platform 执行，先 verify 生成包。第一次完整构建之前应确保本机依赖缓存已备齐。

```powershell
mvn -o -B -ntp -pl workbench-service,asset-service -am verify "-Dscenario.archives=true"
mvn -o -B -ntp -pl workbench-service -am test "-Dscenario.archives=true" "-Dtest=ScenarioPlanningTest,HttpPackagePlanningClientTest,TrialReplayIT,ScenarioTrialMaterialIT,IsolatedTrialTest" "-Dsurefire.failIfNoSpecifiedTests=false"
Set-Location workbench-ui
npm.cmd ci --offline --no-audit --no-fund
npm.cmd test
npm.cmd run build
```

- 联合候选 verify 共 568 项，含 workbench 193 和 asset 27，失败、错误、跳过均为 0。定向联验 29 项全部通过，与 verify 有重叠。UI 246 项通过，vue-tsc 与 Vite 构建通过，有大于 500 kB 的分块警告。初次使用 npm.ps1 被本机执行策略阻止，改用 npm.cmd。
- ScenarioPlanningTest 在归档模式读取 14 份实际包、核对清单与摘要、用 PluginClassLoader 加载规划器。HTTP 使用本机受控目录回复，资产、时间、授权、保存协调提交与存储为测试替身。输出在 workbench-service/target/scenario-snapshots。初次编译的 DataInput 同名与跨包访问 authorize 已修复。窗口错配最初由模拟服务抛出异常，按业务拒绝协议返回后仍断言 INVALID 和定位，未放宽生产校验。

| 操作 | 预期 | 本次结果 |
| --- | --- | --- |
| 六条路径 | 仅准许通过编辑预检 | 六份 PRECHECKED、PARTIAL，无执行计划 |
| 压差错接、缺点、断线 | 定位并阻止执行 | SCENARIO_EDGE_MISMATCH 指向 join.inlet 和 inlet，POINT_MISSING 指向 /members/P1/points/outlet。断线可存 INVALID，重放、异文冲突已测 |
| 错窗、时间能力、计量 | 拒绝范围与能力不符 | equal 的 /window、保持截止、严格进度、能力缺失及 UNPROVEN_ADDITIVITY 均阻断 |
| U01 换 U02 | 重新解析成员、日历和许可 | P3 和新日历生效，旧许可失效，撤权 403。模板参数保留，旧布局和目标未复制，越权目标阻断 |
| 历史回读 | 未知扩展及精度保留 | 原始 v1 图串及编辑器串一致，未验证旧格式重存 |
| 新 WINDOW 草稿 | 同修订回读，缺材料拒绝执行 | MVC 保存后修订 2 图和编辑器一致，隔离接口 409 GRAPH_PLAN_NOT_VALID |
| C98 独立基准 | 既有获准原件可取得信封 | 窗口、告警各自修订 1 原图及隔离计划 200。该基准没有覆盖新表单的受信来源 |

未接入真实 MySQL、已安装包目录、在线资产及权限、Nacos、浏览器、代理和 Worker。未获本机隔离 MySQL 可执行文件及授权配置。后续与 FE19、FE21 至 FE25、C103 复测表单与画布、精确安装与持有者、同修订试算和撤权，主线回归及关闭由协调端处理。

## 受信来源追加联验

FE19 首份接口和快照已推送并回读 5f0067c22cca9d38f4ce822e625c2dacf515e358。追加实现 92554afc11ec0d6a77d2a6bfae97542883dc4fb7，复用同一基线、C98 合并候选和配置版本，未新增生产配置或数据库迁移。C103 服务入口与授权要求见[受信窗口来源接入](../../../../scenario-planning.md#受信窗口来源接入)。隔离侧仅接入本次身份和同图复核，原试算编译、脚本执行和报告存储沿用 C98。

| 输入 | 期望和本次受控验证 |
| --- | --- |
| 无来源的新窗口表单 | 保留两节点。提示 SCENARIO_TRIAL_SOURCE_REQUIRED，原件没有试算标记，保存后隔离接口仍为 409 GRAPH_PLAN_NOT_VALID |
| 已授权的单角色快照及故意错配的原包 | 用真实统计包占来源位置做负例。表单带三节点、两条边及唯一审计终端，包规划报 source 的 INPUT_CARDINALITY，拒绝为 INVALID。未生成虚构的来源证明 |
| 篡改来源代次、撤下来源、移除终端、变更点绑定修订 | 分别拦截为 SCENARIO_TRIAL_SOURCE_MISMATCH、SCENARIO_TRIAL_SOURCE_MISMATCH、SCENARIO_TERMINAL_INVALID、SCENARIO_TRIAL_BINDING_CHANGED |
| 完整告警计数 | 四节点预检通过并提示 SCENARIO_TRIAL_CHAIN_UNSUPPORTED。去掉末端后预检阻断 |
| 服务端残留标记、主体不一致、旧修订、来源撤下及资产失权 | 回读隐藏标记，跨主体 403，旧修订 GRAPH_REVISION_CONFLICT，撤下来源 SCENARIO_TRIAL_PLAN_CHANGED，撤回资产权限 403，均未进入持有者查证或回放 |

在追加实现上重跑上述 Maven verify，572 项通过，其中工作台 197、资产 27。定向联验重跑 33 项通过，含 18 项场景规划、5 项包规划客户端、6 项回放、2 项原件与隔离计划联验、2 项隔离试算。两轮失败、错误、跳过均为 0，重叠项目不累加。修正了压差受控样本生成时的字段顺序，按角色排序后，两轮归档的六个原始 JSON 逐字节一致。本目录更新了 PRESSURE 的点位快照摘要及依赖它的指纹，其他五份与首交一致。测试配置仍未接入真实来源宿主，应用界面无改动。

### 新表单同修订受控正例

在 b7e585c0baaefcf58d1683393a55d24f7cd13ac0 上追加测试实现 1b15848180cd49469c3f2cf59dd08f60d0188199。未修改生产代码、配置、表结构、准入状态或原六份 FE 样本。归档的 [窗口联验输出](window-trial/result.json) 来自本次同图联验，只有缩进变化。每轮的图 ID、安装与验证操作、计划指纹、隔离命名空间及报告号均可能变化，须在一轮内对照。

从 platform 执行，Java 17、Maven 3.9.10，依赖已缓存。完整命令会在上游模块先执行 ArchiveTest 制作窗口包。单独选择 WindowFormTrialIT 前也必须先构建这两份包。该 IT 需显式选择，默认单元测试命令不包含它。

```powershell
mvn -o -B -ntp -pl workbench-service,asset-service -am verify "-Dscenario.archives=true" "-Dtest=*Test,WindowFormTrialIT,ScenarioTrialMaterialIT,TrialReplayIT" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn -o -B -ntp -pl workbench-service -am test "-Dtest=WindowFormTrialIT" "-Dsurefire.failIfNoSpecifiedTests=false"
```

1. [来源测试包](../../java/io/gewu/platform/workbench/preview/trial/WindowReadingSource.java)只声明无输入、单输出、温度保持法的 windowReading。按算子归档测试方式，将独立 SDK 实现打入 backend/operator.jar 再打入工作台 target/test-window-reading.zip。正式来源工厂若被调用就失败。统计与同窗使用 operator-examples/window-aggregation/target/packages 下的 window-statistics 和 same-window 1.0.0 原包。
2. [测试目录](../../java/io/gewu/platform/workbench/preview/trial/WindowTrialPackages.java)逐个复核摘要。三个包由 ProcessSupervisor 在独立进程验证入口，以实际验证尝试建立测试目录。工作台 HttpPackagePlanningClient 经本机回环调用测试包服务，发现、解析均调用 PlanningProcess 子进程，保留本次请求及应答原文。图用途由真实 GraphSaveCoordinator 发起，内存目录核对当前图、主体、包和解析回执后取得引用。测试专用授权不对外开放。
3. [联验入口](../../java/io/gewu/platform/workbench/preview/trial/WindowFormTrialIT.java)用 MockMvc 创建空白图，按创建回执修订 0 和 ScenarioPlanningTest 生成的两泵目录构建全新窗口表单。测试宿主按本次组和绑定摘要返回测试来源，使用与目录逐点一致的单角色快照。按原五字段预览、保存、查证、回读。MyBatisGraphDraftStore 和 MyBatisGraphSaveStore 实际执行，Mapper 和事务管理器为单图串行内存替身。
4. 使用保存原件的实际拓扑 source → window → equal、原边 window.in 与 equal.in、唯一 DISCARD_AUDITED 终端、当前回执和资产换键关系冻结分区。Bundle 的文件名使用同一主体、图和已保存修订。复用 C98 的迟到样本脚本和内存报告存储，没有使用旧图、旧授权或旧回执。由 TrialCatalog 复核授权、连接器、图引用和包用途，OperatorPlanAdmission.compile 独立编译，再执行真实窗口回调。

| 核对项 | 预期和实际结果 |
| --- | --- |
| 同图同主体 | 新建修订 0，保存 COMMITTED 到 1，标题、图和编辑状态原样回读。保存分析仍为 PARTIAL，三份已持有引用与本次验证尝试一致，独立隔离计划取得同图修订 1 |
| 时间与均温 | TIMELY，9 秒重启，10 秒两泵分别截止。P101 前 9 秒为 10℃、末秒为 30℃，均值 12℃。P102 为 40℃，机组等权 26℃。12 秒才到的 5 秒样本标记 LATE，终值保持 26℃ |
| 原号 | 输出为两个 windowMember 与一个 windowGroup，COMPLETED、passed 为真。原请求查询和重复提交均返回同份报告，报告存储只有一条 |
| 拒绝 | 修订 0 查隔离计划为 409 GRAPH_REVISION_CONFLICT，撤回来源授权为 403，错版描述符与原分区不符为 409 TRIAL_LAYOUT_MISMATCH。原有无来源草稿仍为 409 GRAPH_PLAN_NOT_VALID |
| 隔离 | 图、已提交保存意图、资产目录和图用途前后一致，命名空间为 trial- 前缀。正式运行准备仍拒绝 GRAPH_PLAN_NOT_VALID。没有正式来源启动、目标写入器或 Worker 提交路径 |

联验原始输出在 workbench-service/target/window-form-trial.json。首次执行在测试清单摘要生成处报 WireException（unsupported DTO type），原因是验证器内部的 Jar 记录不属于公共规划编码器的 DTO 范围。测试改为对本次实际 JAR 清单序列化字节计算摘要，未扩大公共类型白名单。

2026-12-27 19:52 完整命令在本机通过，共 581 项，含工作台 206、资产 27，失败、错误和跳过均为 0。工作台含 ScenarioPlanningTest 18 项、TrialReplayIT 6 项、ScenarioTrialMaterialIT 2 项及 WindowFormTrialIT 1 项。独立首轮正例和补强断言后的完整复跑均为 26℃。对归档图 4018d603-791e-4447-995c-a3c307983911 修订 1 另行核对了三份 ZIP 字节摘要与持有记录、保存节点的验证尝试和试算报告。测试来源摘要为 sha256:7584f93b5a6a8580b6b3d3d6838c1cd14f60b6e88e743c3da7ece36bf675d36a。检查工作台可执行 JAR，未包含测试来源类、联验类或测试包。

### C103 实机复跑

实机来源必须由来源宿主提供。上述受控正例未涉及在线授权、生产来源包、真实包服务安装和持有、MySQL 事务与恢复、浏览器、代理、Worker 或正式点位和提交位置的外部对账。C98 旧图的 200 只作为独立回归。以下脚本在本机只检查了语法及缺来源、非法路径标识、引用模板三种拒绝，未连接服务。

1. 仅在获准的隔离实例上执行。按接口说明安装来源服务、资产、精确包、时间许可和 C98。准备用户有权写入的独立空白图。环境变量 WORKBENCH_TEST_PORT 为本机服务端口，WORKBENCH_TEST_TOKEN 为授权令牌原值，脚本固定访问 127.0.0.1。令牌和参数文件留在仓库外。
2. 私有 JSON 包含 spaceId、graphId、request、requestId、sampleVersion、clockScriptId 和 expectationId，request 的结构见 WINDOW.json。代次、包、点位、期望修订、保存号和脚本身份必须换成实际授权材料，template 为 null。按顺序分别执行下列两步。

```powershell
python window_trial.py save $env:WORKBENCH_TEST_SPEC
# 在隔离目录中按同一主体及上一步输出的图和修订预置已批准的 Bundle 及 ZIP。
python window_trial.py trial $env:WORKBENCH_TEST_SPEC
```

3. 第一步写入一个草稿修订，核对同图、同布局、同标题回读。第二步按原保存号查证修订和末端包，获取隔离计划、运行并回读原报告，验证 passed 和当前图未变化。202 或超时停止，按原号查证，不另发新请求。另需撤权及换组重测，确认旧授权失效。现场证据须包含安装与持有者、资产和分区摘要、脚本结果、运行前后无正式效果对照。该脚本不申请权限、不写试算目录、不自动发布。
