# 多目标、虚拟点与发布口径 · #166

第 4 批独立验证。第 5 批待 FE19、C99、C101 同候选联调，保留原议题。所有截图为 Chrome 固定响应或脱敏样本。配置页面不启动运行、不发正式请求到目标、不代替交付查证。

## 版本与范围

- 2026-12-27 北京时间，`dengmawei/multimodal-rule-engine`，分支 `dengmawei/m3-fe24-target-panel`。启动时工作区干净，无同名远端分支，HEAD 和远端 main 均为 `6935e43a1fd218d17ebaa4383daaf91deff8dfca`。
- 代码与用例 `12255c8dd8ef3e45644a29f15e5dff0b45ade34e`，提交时出现共享 packed-refs 锁占用提示，未移除锁，已核实提交及唯一父提交。证据提交从仓库根执行 `git log -1 --format=%H -- platform/workbench-ui/tests/review/targets` 回读。17:00 回读远端 main 已前移至 `13ab954433bf46e39108482af34e28ecc2b0dfc1`，保留启动基线。尚无集成提交。
- FE17 [#139 三页评审](../window/README.md)，实现 `257f45c9b231518b621971b2046f46fe6bc7bd01`，记录 `6d5f2ee686eede3f083c108f3309a9770185142d`，合入 `23372c691475908e012140a6644aca483d7f4f7e`。沿用工作台授权、草稿序列、原节点定位、公共区间格式和拒绝处理。原尝试查证仍在只读诊断。
- C85 [#151 分目标交付](../../../../docs/target-delivery/joint/README.md)，实现 `a35d4f776941c47a238f78069e4caa520a36e8ce`，复测记录 `db699174480f4bddfe8b3b2f0b78f4474427f8ed`，合入 `fea59ddb1da4c3a4efe5d4c1932c99a5e7363b80`。应发按结果独立统计，批次数、已确认数量和重试次数不能充当应发数。按目标、绑定修订、效果、原尝试查证，回执未知不得盲重发。
- 影响范围为 [graph/outputs](../../../src/graph/outputs/) 及测试。结果包仍用 `gewu.result.publish`，每个目标一个实际节点、一条 result 入边、一组来源引用。新增复核同一精确包、目录代次、上架限制和端口上限，整组一次应用或撤销。虚拟点意图保留在编辑器，只有服务端能批准写权。未改旧均温输出、服务端、表结构和部署配置。

## 逐项核对

[原始结果摘录](results.txt)含初次构建失败和修复后结果。最终 Chrome 全量回归使用两个 Playwright worker，203 项全部通过，耗时 6.6 分钟。以下 9 张截图来自这次全量运行。

| 期望 | 实际结果与证据 |
| --- | --- |
| 旧稿不能自动改口径，新目标独立且可回查 | Chrome 固定接口从 pressure R7 显式启用，添加后撤回再新增，整组撤销、重做、保存。R8 [重开](binding-readback.png)核对两个节点、两条入边和两组字段引用。ledger R9 每次逐条保留，screen R12 每 7000 ms、仅最新、批量，各自保留映射。旧包另测保存原字段不增加新键 |
| 未选中的绑定换版也须阻止应用 | 修改 screen 时将 ledger 推进到 R10，[旧绑定阻断](binding-changed.png)定位 publish。重新解析并确认映射后[恢复可应用](binding-repaired.png)。随后模拟目录 403，隐藏列表并禁用应用，取消后仍是 R8 |
| 逐目标独立估算，点同值新采样照常更新 | [压差 10 秒](pressure-counts.png)的 0.65、0.80、0.75、0.75、0.85 MPa 分别产生点 5、逐次 5、变化 4、周期 2。独立读取[算子时钟](../../../../operator-examples/result-output/verify/clock.csv)逐笔核目标、原时间、计划时间和数值。5、10 秒计划对应 4、8 秒结果。重投不新增，同值新采样保留。展示覆盖、批量的选择不改变应发结果数 |
| 无完整值不能借用旧值或用部分量顶替 | 压缩相对时间的两班样本。第一班完整量 100，第二班定稿为部分。[完整量点](partial-point.png)保留上次拟发布时刻，本期不可用，共拟更新 1 次。[已确认量](partial-confirmed.png)本期 80.00 kWh，选过程与定稿后共 3 次，状态仍只发两班定稿。单测另核零、无依据、错状态、晚到历史定稿、失效后停止重发 |
| 回路与失权均不可运行，修复后重新核对冻结修订 | [回路](point-cycle.png)从 P001.inlet 触发 P001.dp 再回到入口，定位 publish / dp。[预检 403](point-denied.png)清除受限路径，仍可定位本图输出节点。恢复后[重新预检](point-rechecked.png)核实图 R7 和目录 R9，拟新建 1，未建点。另测 503、输入错位、伪造闭环节点、绑定和图修订 |
| 公共字段引用可被 FE19 读取 | [离线引用检查](../../acceptance/output-ports.mjs)读取 #147 分支 `c618aa983cfda02bbf0d09577f14311e8defe6cb` 的原编辑器与图复核模块。压差 5 个引用、班次 3 个引用均无诊断。刻意将首个字段改为 Pa，分别定位 point / each / change / period 和 point。仅模块级互操作，未装配同候选页面 |
| 查证后回到原修订，撤权不能恢复现场 | [FE17 固定响应回归](../../browser/window-evidence.spec.mjs)覆盖三种主题、窄屏、等待、未知回执和原尝试只读查证。B-1 查证后发送仍为 1，返回固定窗口原节点与观察位置。撤权或缺原帧时不回退到其他修订 |
| 目标授权、原尝试和独立交付 | Maven 25 项通过，无跳过。GraphPointBindingsTest 9 项含真实旧包解析、MockMvc 目录 401 / 403 / 200 与修订换版。AssetModelControllerTest 5 项含写权校验和预检不预留。TargetDeliveryTest 9 项及 TargetHttpTest 2 项含真实回环 HTTP 原尝试 GET 和部分批回执。与浏览器固定响应分开验证 |

**真实代理联调待验。** 当前主线未提供 #170 多目标发布与 #172 图计划落地，未取得同候选的部署入口、授权目标或配置版本。没有通过 Nginx 验证新协议，没有取得数据库保存收据、实际写点、订阅接续或正式目标回执。独立点样本未申请真实范围，不能证明 DECIMAL 能写入资产目录。实际预检固定响应用 FLOAT64。C85 的回环 HTTP 没有接入本次画布。

## 环境与复跑

Windows 11 x64、Temurin 17.0.19、Maven 3.9.10、Node 24.14.1、npm 11.11.0、Vue 3.5.46、vue-tsc 3.3.14、Vite 8.3.8、Playwright 1.65.1、Chrome 159.0.8154.113 无头，重试 0。依赖锁文件和 Playwright 配置的 Git blob 为 `a5da520d00e3ee8d5e021271904f5ea4c9d24ed8`、`b65f75981509b8f86bc8cf6e55d59e4124814299`。工作台、控制、Worker 的 application.properties 分别为 `fd478f44875209119770c0344372f1b4b1de222a`、`4480fe4a7659ef51926d6f3b8ae5c4e17ce8dcca`、`9579db6a17f0d2ce7c7b545dd5bfcf534dc39936`。

初次完整构建在 output-preview.js 报 TS2339，当前周期缺少 fields 声明。补全后原检查通过。回读 FE19 候选时发现扩展公共引用键会触发旧字段失效，改为独立保存映射角色后重新复测。构建成功，Vite 提示入口块 543.59 kB 超过 500 kB，未调整警告阈值，输出异步模块 24.90 kB。前端单测 254 项全部通过。Chrome 先单进程执行专项 14 项通过，最终代码在全量中再次覆盖这 14 项。

从仓库根目录运行。Maven 仅在指定测试不存在的依赖模块允许无匹配，须核对列出的四个测试类都实际运行。

~~~powershell
$env:MAVEN_OPTS='-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
$lab=(New-Item -ItemType Directory -Force "platform/target/target-panel-$([guid]::NewGuid().ToString('N'))").FullName
$env:TEMP=$lab
$env:TMP=$lab
mvn.cmd -o -B -ntp -f platform/pom.xml -pl worker-service,control-service,workbench-service -am test '-Dtest=GraphPointBindingsTest,AssetModelControllerTest,TargetDeliveryTest,TargetHttpTest' '-Dsurefire.failIfNoSpecifiedTests=false'
Set-Location platform/workbench-ui
npm.cmd ci --no-audit --no-fund
npm.cmd run build
npm.cmd test
node tests/acceptance/output-contract.mjs 6935e43a1fd218d17ebaa4383daaf91deff8dfca
$env:OUTPUT_EVIDENCE="$lab/outputs"
$env:PRESSURE_EVIDENCE="$lab/pressure"
npm.cmd run test:browser -- outputs.spec.mjs graph-pressure.spec.mjs
npm.cmd run test:browser -- --workers=2

# 只读导出指定版本的前端源代码到本工作区临时目录。需本地存在该提交。
git archive --format=zip -o "$lab/ports.zip" c618aa983cfda02bbf0d09577f14311e8defe6cb -- src
Expand-Archive -LiteralPath "$lab/ports.zip" -DestinationPath "$lab/ports"
node tests/acceptance/output-ports.mjs "$lab/ports/src"
~~~

在 `platform/workbench-ui` 用 `npm.cmd run dev` 启动本机查看，按 Vite 输出地址访问 `/tests/fixtures/output-panel.html?pressure` 和 `?meter`。无参数、`?readonly`、`?batch` 用于旧版、只读与批量建点复核。样本见 [压差](../../fixtures/output-sample.js)、[发布能力与计量](../../fixtures/publication-sample.js)、[画布读取和保存](../../browser/graph-pressure.spec.mjs)。仅独立入口引入样本，正式画布没有固定响应回退。

## 联调接线

1. 旧目录继续使用 `GET /api/workbench/spaces/{space}/output-targets` 的 POINT、HTTP 和绑定修订，逐项核对当前空间、对象和字段。旧端口缺少能力声明时不自动写入新键，已有策略照常编辑。具备新能力时须显式确认旧配置。缺少样本时预计量未知。
2. 与 FE19 #147、C101 #172 对齐计划和结果包版本。当前通过既有 CanvasOutputs 进入，待同候选核对 outputs 插槽和草稿返回。本次固定响应在源输出端口上用 `publicationProfiles` 传递目标绑定、结果包摘要和代次、字段角色、周期属性、用途、覆盖与合批能力、授权有效期和确认层级。精确匹配后才可把选择保存在节点 `publication` 和映射 `fields[].role`。这些名称是前端候选结构，尚无已验收服务协议。需按实际接口转换并由服务端重新验权、编译、冻结和回读。禁止给旧严格解析器直接增加字段。
3. 与 C99 #170 对齐各绑定与发布责任，核对过程、定稿、过期、覆盖、未决保护和重放。点按投影及独立订阅方的实际位置，HTTP 按绑定、效果与原尝试证明收敛。仅允许授权展示目标覆盖未领取且未尝试的待发值。计量告警禁用覆盖和过期跳过。批量和保留模板在此只核对选择及应发口径，实际执行由交付服务负责。
4. 在获授权的同一部署候选通过真实代理复跑保存、重读、换版、跨空间拒绝、预检防环和修复，再对照实际点投影、消费者恢复、外部效果、丢回执查证与旧修订。记录服务制品、Nacos 版本、配置、计划指纹及集成提交。此后由协调端处理合并、主线回归和关闭。
