# 窗口统计与同窗关联面板 · #156

2026-12-27，独立开发验证。仅在本地 Vue 插槽样例中应用参数。真实草稿保存与回读、真实计划、Chrome 经代理联调、集成及主线回归均未签收。保持 #156 开放。

[桌面浅色](light.png) · [390 像素深色](dark.png) · [组件](../../../src/graph/window/WindowPanel.vue) · [单测](../../unit/window-panel.test.mjs) · [Chrome 用例](../../browser/window-panel.spec.mjs)

## 版本和范围

- 仓库 `dengmawei/multimodal-rule-engine`，独立分支 `dengmawei/m3-fe21-window-editor`。开工时工作区干净，没有同名远端分支，HEAD 与远端 main 均为 `fea59ddb1da4c3a4efe5d4c1932c99a5e7363b80`。实现与用例提交 `4bcf8b7dc27cef5b98c75ff8651d8041eff00c3f`。证据版本可用 `git log -1 -- tests/review/window-panel` 读取。工作中 main 推进到 `47cc186`，该段未改 workbench-ui。未合并。集成提交待协调端记录。
- FE17 #139 经 `23372c6` 合入，代码 `257f45c`、评审 `6d5f2ee`。复用 [窗口响应解析和时间格式](../../../src/shared/window-evidence.js)，读取固定草稿、计划封套，沿用 [FE17 评审](../window/README.md) 的原事件权限与返回回归。
- C77 #140 经 `f05d052` 合入，代码 `82d1a1c`、修正 `7ecc78e`、验证 `fdbc947`。按 [受管回调说明](../../../../operator-sdk/managed-callbacks.md) 核对分支与实际起止、原失效时刻、可靠截止和可信进度。运行向量使用毫秒与接管序号。浏览器不声明算子能力，也不替代 SDK、Worker 或正式试算。
- Windows 11，Node 24.14.1、npm 11.11.0、Vue 3.5.46、Vite 8.3.8、Playwright 1.65.1、Chrome 159.0.8154.113、Java 17.0.19、Maven 3.9.10。使用仓库的 Vite、Playwright 配置与锁文件，`package-lock.json` SHA-256 为 `20e90d8d74aef3df363e4eb7bc7f76f4bc45ae93021801be13504a387309aa6a`。无新增部署配置，未使用生产凭据、数据库、目标或代理。

## 固定输入与实际结果

[插槽样例](../../fixtures/window-panel.mjs) 使用工作台 [2.0.0 向量](../../../../contract-json/src/test/resources/workbench/index.json) 中的 window、preview 和 plan，按时输入来自 [原始动作](../../../../build-support/local-integration/pump-samples/v2/unit-temperature-on-time.json)，迟到输入来自 [运行向量](../../../../contract-json/src/test/resources/runtime/v2/unit-temperature-late-reading.json)。以独立预期 [按时](../../../../docs/pump-samples/v2/unit-temperature-on-time.csv) 和 [迟到](../../../../docs/pump-samples/v2/unit-temperature-late-reading.csv) 对照。D1 对应 P101，D2 对应 P102，机组 U01。演算只处理这类单字段、每泵一路、有序接管的读数，固定窗口按采样时间左闭右开，观察时刻与对照分支不写回。样本脚本给出全员交接完成时间，不能据此推断真实运行已完成。

| 场景 | 预期 | 实际 |
| --- | --- | --- |
| [0,10) 秒，前值有效 15 秒 | 每泵样本均值 20、40，机组 30 ℃。时间均值 16、40，机组 28 ℃ | 两分支逐泵相符。D1 保持 10、20、30 ℃ 各 5、4、1 秒，D2 保持 40 ℃ 共 10 秒，各占一半 |
| D1 第 5 秒读数到第 12 秒接管 | 及时截止保留 26 ℃，完整分支第 12 秒等待，第 13 秒为 28 ℃ | 及时序号 4 截止，序号 5 的 20 ℃ 未改写 10×9+30×1。完整序号 6 覆盖窗尾后补入 [5,9)，全员交接推迟则继续等待。样本平均两边均为 30 ℃ |
| D2 只覆盖 5 秒 | 全员且 100% 时无均值，允许一台时 16 ℃，允许 50% 时两台 28 ℃ | 分别为 1/2 未达标、1/2 有值、2/2 有值且一台时间未满。4999 毫秒不满足 50% |
| 错接与修订 | 同长错位、分支、等待、单位、快照、截至或统计法不同均拒绝 | 校验阻断并回传原 D2 端口。共同截面刷新不增加参与数，同值最终版仍有新修订。换周期不显示旧样本 |
| 权限和版本 | 只读不应用，撤权清空，旧计划不能证明新配置 | 固定响应中回读 R8 参数差量仅包含方法，切 R7 只读，拒绝过期解析和跨修订计划。样本无授权时只看配置 |
| 边界 | 及时和完整分支区分，已定稿不自动修改 | 同刻标记前后、窗前失效、窗尾、合法零、空窗、未满首窗、同刻接替、缺进度和缺有效期均按用例通过 |

## 复跑

在 `platform/workbench-ui` 运行。独立组件使用专用回环入口，正式工作台入口没有注入样例。主应用构建经类型检查，组件另跑 Vite 生产编译。

```powershell
npm.cmd ci --no-audit --no-fund
npm.cmd run build
node --input-type=module -e "import {build} from 'vite';await build({build:{write:false,rollupOptions:{input:'tests/fixtures/window-panel.js'}}});"
node ../contract-json/src/test/scripts/check-workbench-window.mjs
npm.cmd test
node --test tests/unit/window-panel.test.mjs
$env:WINDOW_PANEL_EVIDENCE='tests/review/window-panel'
npm.cmd run test:browser -- window-panel.spec.mjs
npm.cmd run test:browser
# 手动评审可单独启动，浏览器打开命令打印的回环地址
node tests/acceptance/window-panel.mjs
```

在 `platform` 运行直接前置专项。依赖模块允许没有匹配类，逐项核对指定类数量。

```powershell
mvn.cmd -o -pl operator-sdk,plugin-verifier -am '-Dtest=ManagedFrameTest,ManagedCallbacksTest,ManagedPlanningTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

工作台构建与独立组件编译通过，主包 536.96 kB 保留 Vite 体积警告。固定向量交叉检查通过。全量单测 257/257，其中窗口面板 11 项。C77 三类分别 3、6、2 项通过，无跳过。

Chrome 全量按仓库配置单进程、零重试，204/204 通过，耗时 11.3 分钟。包含压差画布 7 项、均温画布 14 项、原窗口证据 9 项，覆盖原节点定位、返回观察位置、拒读和撤权。全量启动后补了周期换窗、计划失效和拒读断言，最终提交的窗口组件专项独立复跑 5/5，耗时 14.7 秒，覆盖 1366 和 390 像素。两次运行不叠加计数。工作中再次核对 main 到 `6935e43`，相对启动基线未改 workbench-ui。

```text
2.0.0 unit-temperature-late-reading v2 72953a43767030b94e0ab96084cbfbb4c0735378
D1/P101 + D2/P102 → U01 | 10s 26 ℃ | 12s WAIT, current 30 ℃ | 13s 28 ℃, A-1 CONFIRMED, B-1 UNKNOWN | 14s B-1 CONFIRMED, sends=1
Running 204 tests using 1 worker
204 passed (11.3m)
Running 5 tests using 1 worker
5 passed (14.7s)
```

首次构建在可选 props 和循环索引类型处失败，显式传递入参并按数值操作索引后复跑通过。首次 Chrome 专项在首例用精确标签查找下拉框超时，余 4 例未运行。改用 combobox 角色与精确可访问名称后通过。截图发现窄屏选择项截断，改为单列后重新核对。代码提交时遇到共享 packed-refs 锁提示，未清锁，核对 HEAD、分支和父提交一致。

## 接线与联调缺项

1. FE19 #147 只读核对候选 `c618aa983cfda02bbf0d09577f14311e8defe6cb` 的 GraphWorkspace 和 branch-time。公共画布由 FE19 接线。本次不改公共文件。由其 `#window` 插槽把 `node, base, proof, sources, time, writable, apply, locate` 传给 WindowPanel，仅在对应节点有当前授权时提供 `binding`。撤权立即卸载，丢弃受限材料。时间策略由公共表单拥有，面板中的分支切换只比较样本。
2. C91、C101 尚缺可联调的精确包、正式图映射与服务。本地 `binding` 是组件视图数据，形状见插槽样例。由宿主绑定本次解析标识、图版本、本地序号、成员快照、字段和端口的 `sourceKey`、每泵有效期与实际窗口。已经聚合的来源须逐个附带 `window`。可选 `scripts` 只接获授权的样本。可选 `preview` 需原请求的本地版本、配置、预览身份、服务编辑序号和对应回执。禁止将样例导入正式入口。
3. 同候选明确窗口统计、同窗关联与集合节点的字段归属。确认样本方法枚举、最低样本数和刷新参数后映射到实际包配置。当前演练按固定模板把参数差量交给插槽，仅用于验证组件，未新增后端协议。由服务端再验错窗和能力准入，补测绕过面板直接改图、缺包、失效绑定、过期请求与跨节点错误定位。
4. 使用获授权空间、精确包和同版本代理，以读写和只读身份从空白及模板组图。逐种配置保存、重新打开正式修订并预览，记录请求身份、计划指纹、快照、授权与配置版本。按上表复核两套样本、可信进度及旧修订，验证撤权、返回原节点端口、迟到和错接拒绝。固定回读不计真实联调。协调端归档候选与集成 SHA、主线回归和 C104 交接后再决定签收。
