# #166 公共画布目标绑定与受控发布复验

2026-12-27 · `dengmawei/m3-fe24-target-panel` · [首轮证据](../README.md)。原分支与 origin 同为 `7e3fb4694b6f2b3bb3833fb4951b41ca09e795ee`，工作区干净。合并提交 `182b154e549f220543af414601356d71a36409fd` 的第一父为上述原交付，第二父为指定 main `84d72325f7fc3bacd380b3ab6f8ef49f317ab24d`，无文本冲突。含 FE19 `1b1ea0d9b5ace55f8cd62398a058bcff337af384`、C99 `b0d108801b19d3d00805f77baa2216042384366c` 和 C101 `999777e236e1f7670c3172de10291c70e5ccfe32`。代码与测试提交 `6e698e5560d70b1dfa80482d9d02c3a6c195b7c4`，证据提交为本文件所在提交。未操作主线或共享锁。

## 接线范围

- 场景图在「结果输出」选当前预检返回的一个来源端口，按同组目录选择至多 32 个独立标量目标。使用现有画布的编辑序号、撤销、预检和保存回读。保留已有专项插槽、旧结果算子、点位预检和试算门禁。未改后端生产代码。
- C101 仅核准 `editorStateJson.scenarioPlan.targets` 的 id 和 bindingRevision。另存的 `editorStateJson.publicationPanel` 记录来源与逐项选择，是编辑意图。工作台不会据此生成执行计划、授权或承诺投递。目录成员及点输入只读展示，不保存凭据、资源或写权。成员数组映射、可靠性策略未在此版本的 Selection 开放，未向该契约添加自定义参数。旧面板的候选能力与固定响应仍单独验证。
- Chrome 通过独立回环 Nginx 加载 dist。沿用 FE19 的 HTTP 桥和 Spring MockMvc，实际调用 GraphWorkbenchController、IsolatedTrialController、工作台服务、两阶段 HTTP 规划客户端和从真实 ZIP 加载的算子规划器。身份、目录、资产与时间授权、安装回执、图存储和事务协调器是测试夹具。未启动正式网关、MySQL、Nacos 或正式包服务。
- C99 显式重放读取同轮 [R2 选择](panel.json)、[目标目录](directory.json) 和 [calc 归档规划回复](calc.json)。按 PublicationPanel.Selection 构造身份和修订，使用实际 calc.row 契约，独立提供受控的动作权限、P101 写者及输入行。重放生成 ManagedPublication 候选，没有签发在线计划、写点、投递外网或调用业务端点。

## 预期与实测

| 核对项 | 结果 |
| --- | --- |
| 仅同组可选，绑定变更指到具体项 | U01 仅列 4 个目标。预检前将 each 从 R3 切到 R4，返回 BLOCKED、TARGET_SCOPE_DENIED、outputs、/targets/each。无端口证明时可只修复此引用。[换版截图](revision.png) |
| 其他目标保持不变 | 重新核对后 each R4，其余 R3。保存 R1 → R2，原图与编辑状态逐项回读一致，编辑序号 4。核对比较字段、周期、阶段、点位和上下游输入。[回读截图](readback.png) |
| 越权、旧修订与执行门禁 | 手工提交 U02 目标返回 BLOCKED /targets/outside。撤销写权后预检与保存均为 403 ACCESS_DENIED，重读 R2 未变。旧 R1 再预检为 409 GRAPH_REVISION_CONFLICT。R2 为 PRECHECKED、PARTIAL、plan 空，隔离计划 409 GRAPH_PLAN_NOT_VALID，无运行入口 |
| 独立候选计数 | P101 在 1、3、4、6、8 秒输入 0.65、0.80、0.75、0.75、0.85 MPa。每次 5，变化 4，周期 2，点 VALUE 5。计划 5000/10000 ms 保留原 4/8 秒，周期值 0.75/0.85 |
| 缺值、权限与回路 | 11 秒构造可空 dp 缺失且保留必填入口、出口，点 INVALIDATED，15 秒无旧值。无动作权限 OUTPUT_FORBIDDEN，点自环 POINT_DEPENDENCY_CYCLE。另跑 C99 换版游标、定稿、间接回路及订阅测试 |
| 固定响应与兼容回归 | Chrome 21/21，通过图读、目录 403 无提交、过期与回路定位修复、压差发布启动分离、旧输出与场景策略。Vue 构建和 Node 277/277 通过，保留大于 500 kB 的分块警告 |

[最后一轮控制器及重放摘录](results.txt)。初次带归档 verify 成功，workbench-service 197 项。中间代理复跑 25/25，含原六种场景、目标代理和 18 项场景单测。补充目录明细与只读用例后，最终定向重跑工作台 19/19、Worker 9/9，均无跳过。轮次有重叠，未累加。首轮类型检查因事件目标类型失败，改为使用 Vue 双向绑定。首次重放直接用 Jackson 读 Revision 字符串失败，改为按契约显式构造值对象。第二次重放错误地给不可空的 outlet 传空，归档契约拒绝，修正为仅 dp 为空后保留原失效断言并通过。

## 环境与复跑

Windows 11，Java 17.0.19，Maven 3.9.10，Node 24.14.1，npm 11.11.0，Vue 3.5.46，vue-tsc 3.3.14，Vite 8.3.8，Playwright 1.65.1，Chrome 159.0.8154.113，Nginx 1.31.10。package-lock.json SHA-256 `20E90D8D74AEF3DF363E4EB7BC7F76F4BC45AE93021801BE13504A387309AA6A`，scenario-forms.json SHA-256 `27D28F5F57EF80DA5A16AA285792E8AB6A2DCC3A6E321B0C075E7AACB89B734D`，算子代次 1，field.arithmetic ZIP SHA-256 `530dd52783fbdc46f8da0f1d8bee3775612ee62438a9cb67429d05897b825b9e`。

从 platform 目录执行。复用本工作区按锁文件安装的依赖，新环境先在 workbench-ui 运行 `npm.cmd ci --offline --no-audit --no-fund`。确认旧用例端口 58659 空闲，代理夹具使用回环动态端口和独立临时前缀。先确认代理通过并生成本次 target/scenario-targets，再运行 Worker，禁止用上次残留材料代替失败的代理。

```powershell
mvn.cmd -o -B -ntp -pl workbench-service -am verify "-Dscenario.archives=true"
Set-Location workbench-ui
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- scenario-ports.spec.mjs graph-ports.spec.mjs graph-pressure.spec.mjs outputs.spec.mjs --output=test-results/targets-2
Set-Location ..
mvn.cmd -o -B -ntp -pl workbench-service -am test "-Dscenario.archives=true" "-Dtest=ScenarioPlanningTest,ScenarioTargetsBrowserFixture,ScenarioPortsBrowserFixture" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dscenario.nginx=D:/work/nginx-1.31.10/nginx.exe"
if ($LASTEXITCODE) { throw '代理复验失败' }
mvn.cmd -o -B -ntp -pl worker-service -am test "-Dtest=ScenarioTargetsReplayFixture,ManagedPublicationTest,PointSubscriptionTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```

## 尚待 C103 与集成方

真实身份与撤权、正式存储、在线来源和宿主、目标可靠性与投递回执、真实写者唯一性及端到端防环均未签收。需在同一候选按同一主体和修订重读授权目录与精确源契约，由在线宿主独立核准各绑定、资源、写者、订阅拓扑和可靠性，复跑换版、缺值、权限撤销和 5/4/2 加 5 次实际交付。保持 #166 开放，主线集成 SHA、回归和关闭由协调端处理。
