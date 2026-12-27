# 电量画布表单与受控联验 · [#158](https://github.com/dengmawei/multimodal-rule-engine/issues/158)

2026-12-27 北京时间。保留[前次独立验证](../README.md)。本次把电量参数接入工作台正式场景草稿。受控环境可生成、编辑、保存和精确回读。两种图均为 PRECHECKED、PARTIAL、plan 为空，均无执行资格。没有把独立回放结果注入图预检。

## 版本与影响

- 分支 `dengmawei/m3-fe23-energy-review` 初始工作区干净，本地与远端原交付同为 `8bb00b6a3a9705ee443d9a98d446ef9aff3ff48e`。正常合并提交 `bb02b25c0f9f47da50671040fe91aac8c856916c` 第一父为原交付，第二父为启动核实的远端 main `84d72325f7fc3bacd380b3ab6f8ef49f317ab24d`，无文本冲突。
- 代码及测试 `3dd8c56e53a50261c7830b0f3f0b361d3d66ea8c`，仅在合并结果上改动工作台七个文件。提交出现共享 packed-refs.lock 提示，未清理锁。未推送的本地代码提交重复引用主线为第二父，已在保持同一树 `bf016a218d9a3ca7d97454bfbdf782b8c1192fb0` 下修正为单父，逐项确认合并两父和原交付祖先关系。证据提交由仓库根执行 `git log -1 --format=%H -- platform/workbench-ui/docs/energy-review/scenario` 查看。尚无本任务主线集成提交。
- [GraphWorkspace](../../../src/components/GraphWorkspace.vue) 保留 FE19 #147 的全部插槽，仅为 energy 提供按需加载的默认内容。无场景历史图沿用原路径。复用 C101 #172 的[建图与保存协议](../../../../workbench-service/scenario-planning.md)、FE19 的预检、撤销、精确目录选择和回读。未改服务、授权、包、部署配置或其他业务面板。
- [节点表单](../../../src/graph/energy/EnergyNode.vue)只接受当前预检，通过 apply 或 applyBatch 修改原节点参数。[校验与原版读取](../../../src/graph/energy/energy-config.js)使用 FE18 #146 的 meteringResources、checkTotal。METER 按 GROUP、范围 ID 与版本、继承日历 ID 与版本精确读取，逐段核对时段身份与毫秒边界，独立核对计量点、全组覆盖、包含关系、方向、单位、倍率责任。拒绝回退最新。POWER 只有固定窗，没有计量范围或班次日历引用。

## 控制器、归档规划与浏览器

在「规则编排 → 选择场景」选表计或功率，指定机组、点码、精确包及目录代次，表计另填范围和版本。生成并预检后在画布选节点，从「电量节点配置」修改并预检，再保存草稿。两种主路径互斥，不能把积分终值当成表计原始区间。

[公共代理脚本](../../../tests/acceptance/scenario-ports-proxy.mjs)显式指定输出目录才执行[电量扩展](../../../tests/acceptance/energy-scenario.mjs)。本机 Chrome 打开构建后的 dist，独立 Nginx 临时前缀和随机回环端口。浏览器访问 HTTP 桥，Spring MockMvc 执行 GraphWorkbenchController 和 IsolatedTrialController，经过实际表单、授权检查、两阶段 HTTP 规划、原 ZIP 内规划器、保存前重检和 R2 回读。身份、目录、资产、时间许可、安装回执、保存协调器及存储均由 C101 测试夹具提供。非在线持久化。

| 验证 | 预期及实测 |
| --- | --- |
| [表计](METER.png) · [R2 原配置](METER.json) | U01 R1、meters/1、line/1、IMPORT、kWh、SOURCE。delta 最大间隔 86400000 ms，模数字符串 12345678901234567890.125000 原样保留。shift 与 day 直接订阅 delta.out，分别为 SHIFT 和 NATURAL_DAY，TIMELY 延迟 300000 与 900000 ms，编辑序号 6 |
| [断线定位](missing-edge.png) | 删除 shift 输入后 BLOCKED，SCENARIO_EDGE_MISSING 定位 shift.in 和 /ports/in，未开放计量编辑。撤销恢复原 12000 ms 等待，再应用独立截止 |
| [积分](POWER.png) · [R2 原配置](POWER.json) | 单节点无边。偏移等于周期时回焦原字段，编辑序号仍为 2。改为周期 900000、偏移 30000、有效期 600000 ms 后序号 3，回读一致 |
| 保存、权限和旧修订 | 两图提交后均按 R2 逐项核对图与编辑状态，再按当前权限预检。无凭据保存由受控 HTTP 桥拒绝 401。原 R1 再预览 409 GRAPH_REVISION_CONFLICT。R2 隔离计划 409 GRAPH_PLAN_NOT_VALID。无运行、调试或隐藏试算指纹 |
| 资产授权 | ScenarioPlanningTest 的 retargetRechecksCalendarMembersCoverageAndRevocation 复核换版 CALENDAR_VERSION_CHANGED、换组重新核准、撤权 403、覆盖重叠 UNPROVEN_ADDITIVITY。此项直接执行规划服务，与浏览器的无凭据 401 分开 |
| 其他场景 | PRESSURE、REALTIME、WINDOW、ALARM 沿用原代理断言，连同两种电量图共 6 项通过。见[请求摘录](requests.txt) |

## 业务回放与固定响应

[双来源回放摘录](replay.txt)来自本轮原样执行 C95 的 JointReplay、WorkerReplay。使用真实归档、受管 Worker 和内存日志，授权及截止证明受控。该回放的计量范围为 workshop/1，line/3 为 UTC 零点三班，班与日均延迟 300000 ms。它和上表的 U01 规划样本是独立数据，不能声称已运行 R2。两来源 local 与 external 逐案一致，另由[面板单测](../../../tests/unit/energy-config.test.mjs)逐列核对[原始对账表](../../../../operator-examples/meter-shift/verify/reconciliation.csv)。

| 输入 | 实测与边界 |
| --- | --- |
| 正常和缺交班 | 86 + 114 + 60 = 260。缺读数时 80 + 100 + 60 = 240，只有一笔 UNALLOCATED 20，独立自然日报 260 |
| 迟到 | 一班 08:05 定稿 80，08:06 授权派生交接保留首次接管，班报 254，AFTER_CUTOFF 6，日报 260。普通原始入口两件均 LATE。可靠截止不足拒绝 RELIABLE_CUTOFF_REQUIRED |
| 换表缺终值 | UNKNOWN 数量为空，日已确认 240，完整量为空。面板按 20 分钟未知展示，不填零或未分配量 |
| 积分对照 | 半小时两路各 27.5 kWh，不相加。前值有效期缩短时已确认 25，缺 300000 ms，完整量为空。积分终值接区间汇总返回 INPUT_EVENT_INCOMPATIBLE。积分零覆盖的确认部分可为 0，表计无归属时间的已知量为空，均不能宣称完整 |
| 510 错配 | 固定响应 Chrome 在 260 + 160 + 90 时拦截并撤下合计表。仅两支路为 250，未覆盖全车间。机组原版读取单测另以 C75 真实向量断言 INCLUDED_METER。510 仅为界面阻断样本 |

## 复跑

Windows、Java 17.0.19、Maven 3.9.10、Node 24.14.1、npm 11.11.0、Vue 3.5.46、Vite 8.3.8、Playwright 1.65.1、Chrome 159.0.8154.113、Nginx 1.31.10。沿用原锁文件 Git 对象 a5da520d00e3ee8d5e021271904f5ea4c9d24ed8。scenario-forms.json SHA-256 为 27D28F5F57EF80DA5A16AA285792E8AB6A2DCC3A6E321B0C075E7AACB89B734D，dist/index.html 为 BDA0CE4169F3AC92EC1BC8F92B10C6DA65F170FA6209B35154B7DB84CE11644A。实际构建的 C88、C94、C95 三个 1.0.0 包摘要逐一对应 R2 JSON 的 packageDigest。

从 platform 运行，提前准备离线依赖和 Chrome，将 NGINX 指向本机二进制。使用新输出目录。受控 Worker 的 67 项和两次原始回放另按[联验复跑步骤](../../../../operator-examples/meter-shift/verify/derived.md)执行，Maven 使用离线模式。

```powershell
$env:MAVEN_OPTS='-XX:ActiveProcessorCount=3 -Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp -pl workbench-service,asset-service -am verify "-Dscenario.archives=true"
Push-Location workbench-ui
npm.cmd ci --offline --no-audit --no-fund
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- energy-node.spec.mjs energy-review.spec.mjs scenario-ports.spec.mjs graph-ports.spec.mjs metering.spec.mjs graph-temperature.spec.mjs workspace.spec.mjs --output=playwright-report/energy-regression-final
Pop-Location
$env:ENERGY_REVIEW_REPORT='playwright-report/energy-controller-final'
mvn.cmd -o -B -ntp -pl workbench-service -am test "-Dscenario.archives=true" "-Dtest=ScenarioPortsBrowserFixture" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dscenario.nginx=$env:NGINX"
```

见[构建及测试摘录](verification.txt)。首次 vue-tsc 报面板对象与函数解构类型不匹配，改为函数内解构，复测构建通过，保留主包 573.76 kB 警告。沿用已有锁定依赖。全量 Node 单测 278 项通过。归档 Maven verify 共 21 个模块成功，按模块汇总 572 项通过，工作台服务 197 项。固定响应 Chrome 48 项通过，另见[回归摘录](browser.txt)，含只读图不发预检、机组原版核对、错版与撤权清屏、返回节点、旧链接及公共画布。首次代理联验通过后新增时段身份核对、撤权隐藏面板和口径提示，再按最终构建重跑。

## 保留缺口

本轮未连接部署网关、真实身份、正式资产目录、安装服务、Nacos、事务存储、在线运行或交付目标。FE18 原机组按版读取在本轮使用固定响应，前次隔离资产实测见[原证据](../README.md)，不作本轮正式授权证明。待 C103 提供真实授权和在线宿主，同图同修订核定精确来源、机组、日历、绑定、目标、可靠截止、派生交接、分区与恢复额度，复跑撤权、换版、旧修订、恢复和逐笔结果，再由协调端记录主线回归及关闭。保留原议题。
