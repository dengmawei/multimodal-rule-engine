# 工作台三页实机评审 · #139

**三页实机评审通过。** 2026-12-27，用户在本工作区对首页、窗口配置和只读诊断的首轮评审回复「通过」。评审对应提交 `aa8d5d42e792f6b517ef56e150981646f6e1590d`，未提出新增整改项。此次确认仅覆盖三页产品评审，集成复验、合并和关闭由协调端处理。

## 本机打开

| 页面 | 直接打开 | 1366 × 768 默认 | 全浅 | 全深 | 390 × 760 |
| --- | --- | --- | --- | --- | --- |
| 首页 | [查看异常](http://127.0.0.1:5317/) | [截图](mixed-home.png) | [截图](light-home.png) | [截图](dark-home.png) | [截图](mobile-home.png) |
| 窗口配置 | [核对选中节点](http://127.0.0.1:5317/#window) | [截图](mixed-window.png) | [截图](light-window.png) | [截图](dark-window.png) | [截图](mobile-window.png) |
| 只读诊断 | [查原尝试](http://127.0.0.1:5317/#diagnostic) | [截图](mixed-diagnostic.png) | [截图](light-diagnostic.png) | [截图](dark-diagnostic.png) | [截图](mobile-diagnostic.png) |

1. 在首页确认影响对象和未确认目标，按「定位窗口节点」。窗口页先看左侧原节点和右侧定稿依据，再依次点[第 10 秒](timely.png)、[第 12 秒](waiting.png)、[第 13 秒](mixed-window.png)，展开接管顺序核对迟到读数。
2. 停在第 12 秒进入只读诊断。诊断固定首页原事件的第 13 秒。[查证 B-1 后](confirmed.png)仍可区分原时刻与第 14 秒的回执。返回应恢复第 12 秒、原节点和滚动位置。可在顶栏切换外观。
3. 复核时可关注对象、影响和下一步是否易找，及时与完整分支能否区分，以及未知回执和返回位置是否符合日常操作。

三个链接只在本机评审服务运行时有效。独立入口会自动登录脱敏账户并执行真实页面定位，地址片段只选择演练步骤。复制登录后的子页地址或刷新不会恢复原事件，须从首页重新定位。正式应用不注入评审脚本，也不自动登录。

## 候选与来源

- 2026-12-27，仓库 `dengmawei/multimodal-rule-engine`，分支 `dengmawei/m3-fe17-workbench-shell`。启动时本地干净，HEAD 与远端 main 均为 `a74acab52312b9817a48ae482e170b8ff985bf34`。代码与自动测试提交 `257f45c9b231518b621971b2046f46fe6bc7bd01`，补强插件初始化断言提交 `bfb15c42a7357feb906cff413c3314933329bf6b`。本目录随其后的证据提交交付，可从仓库根目录用 `git log -1 --format=%H -- platform/workbench-ui/tests/review/window` 核对。
- C76 工作台响应 2.0.0，`formatVersion=2`，`9d3b5a952336cca78490efb6f9321346a46580c5`，`platform/contract-json/src/test/resources/workbench/index.json`。使用 pages、timeline、trialEvidence.outputs、delivery、invalidCases 映射。最初服务从 `f252eafc7d307dc321c5be473e70531df4f7003e` 读取，已核查终版索引、三页、时间帧及回执字节未变。终版更新日历约束和反例，测试回退已切至终版。评审服务未中断。
- C72 独立预期 v2，`72953a43767030b94e0ab96084cbfbb4c0735378`，`platform/docs/pump-samples/v2/unit-temperature-late-reading.csv`。测试按案例、对象、指标、分支、时刻、窗口、修订和目标核对。页面只显示 C76 数据，不读预期或自行算答案。
- C74 运行向量 v2，`9e3e5bead381f782f3693360fcdb278b6b2bd5fd`，`platform/contract-json/src/test/resources/runtime/v2/{unit-temperature-late-reading,targets}.json`。逐条校对采样、收到、接管、有效期、进度与确认时刻。运行向量和工作台的空间、绑定号及尝试标识不同，仅核对时序语义。
- 同案 `unit-temperature-late-reading.v2`。脱敏输入为 demo / temperature 修订 8 / window / run-1 / source-1 / U01，区间 [0, 10) 秒，原事件 t5，观察 13 秒。D1（P101）在第 0、5、9 秒分别为 10、20、30 ℃，D2（P102）第 0 秒为 40 ℃，前值有效 15 秒。t5 第 12 秒才接管。每台要求 100% 时间覆盖，至少 2 台，先按时长加权再等权。观察值取样本相对时间。

## 复跑

Windows NT 10.0.26300，Node 24.14.1，npm 11.11.0，Vue 3.5.46，Vite 8.3.8，Playwright 1.65.1，Chrome 159.0.8154.113 无头模式。以下命令从仓库根目录执行。已在运行的入口无需另起实例。复建前先在原评审终端按 Ctrl+C 停止。

~~~powershell
Set-Location platform/workbench-ui
npm.cmd ci
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- workbench.spec.mjs --grep 'rule canvas stages' --repeat-each 5
npm.cmd run test:browser
$env:WINDOW_EVIDENCE='tests/review/window'
npm.cmd run test:browser -- window-evidence
node tests/review/window/capture.mjs
node tests/acceptance/window-review.mjs
~~~

`tests/fixtures/window-sources.mjs` 优先使用同一候选已有的原文件，缺少时通过 `git show` 只读指定提交。本次独立分支使用 Git 对象。未合入时须有三份提交对象，浅检出缺少对象会失败，不能以手工数据代替。复跑产生的首屏时间或文件字节可能变化。评审测试服务只监听回环地址，其他端口可通过 `WINDOW_REVIEW_PORT` 指定。

## 逐项结果

| 预期 | 实得及范围 |
| --- | --- |
| 及时分支第 10 秒定稿 26 ℃ | Chrome 显示 26 ℃。D1 保持 10 ℃ 9 秒、30 ℃ 1 秒，均值 12 ℃，D2 均值 40 ℃。单测另核对第 12 秒不改写，第 13 秒索引沿用第 12 秒及时快照。 |
| 完整分支第 12 秒等待，进度到窗尾才定稿 | Chrome 显示等待可信进度，读取 t5 后当前值仍为 30 ℃。第 13 秒进度到 10 秒，显示 28 ℃。D1 三段持续 5、4、1 秒，均值 16 ℃，D2 均值 40 ℃，覆盖 2 / 2。 |
| 合法零、缺值、失效、部分、拒绝和未知分开 | Vue 服务端组件渲染分别核对 0 ℃、未收到读数、前值过期、部分参与、已拒绝、状态未知。缺结果显示原因。未观测及无目标不推断为成功。 |
| 提交与交付分开 | 原时刻已提交，A-1 确认、B-1 未知，1 / 2。双击仅发一次无正文 GET，原空间、运行、目标、绑定 2、effect-B、B-1 全部匹配。第 14 秒单列确认，发送次数仍为 1。错任一身份不更新，断网及离页后迟到不重发。 |
| 返回、权限和修订 | 重验原修订及观测，固定时推送不替换，保留时间位置、展开、滚动和首页收藏筛选。缺帧、修订变更显式提示。403、撤权、退出或切空间后后退看不到受限内容。 |
| 主题与导航 | 三种主题均检查首屏、键盘聚焦、原节点、返回。窄屏无整页水平溢出。模板默认业务配置，自定义默认画布，五个视图切换不生成修订。旧编辑器继续保护未保存草稿。 |
| 可选日历反例 | 原空间规范十进制字符串通过，包括 0 和 128 位边界。非空日历错空间、空版本、标签 v5、前导零 05、数字 5 均拒绝。窗口无日历保留 null。 |

## 自查、修正和限制

- 首轮窗口专项 6/7。窄屏自动定位把对象标题滚出屏幕，改为窄屏先看结论，保留选中态。截图审查发现两条输入线重合，按端口分行并给输出标明单位。复测见窗口专项和截图。
- 早期全量 Chrome 在迭代中运行，185/187。两项旧调试夹具拒绝额外的 `GET /runs/alerts`。改为旧宿主由用户主动查询，新版有历史适配器时才自动读取。补充接口缺失时的失败测试，未改调试夹具或放宽断言。
- 第二轮全量 Chrome 189/190。上轮的两项调试通过，旧插件画布保存用例一次收到空配置。测试页输入框可先于初始化就绪，增加握手完成、输入值和对话框关闭断言，原请求次数及保存内容断言不变。单独重复五次均通过，详见浏览器记录。
- 增加展开位置记忆时，类型检查曾报告 `EventTarget.open` 不存在，已改为先检查 HTMLDetailsElement。最终构建和类型检查通过，Vite 报主包 535.97 kB 超过默认 500 kB 提示阈值，未调整阈值。构建产物检索未见案例标识、测试账户名和评审历史路径。
- 本地锁文件安装、构建通过。单测 225/225、窗口专项 Chrome 9/9，最终全量 Chrome 190/190，零重试。详见[浏览器记录](chrome.md)。
- 实际授权、生产撤权推送、Nginx 代理、数据库持久化、Worker、真实目标发送和回执未验证。C76 扩展仍待宿主注册。尚未执行各专项完整表单、双模式十格、合并候选或主线回归。

## 后续接线

- FE18 沿用 `WorkspacePages.vue` 的 AssetPanel / repairInput / returnToInput。资产与日历必须核对原空间和精确修订，不能从观测来源推断继承来源。
- FE19 的五个插槽见 `shared/RuleViews.vue`。business、canvas、trial、output、release 接收同一 binding，含空间、图、修订、节点与只读提示。模板带来源。真实编辑、暂存、校验和未决写请求仍由 GraphWorkspace 持有。插槽无权从 binding 推断能写。试算、输出、发布与启动专项面板由后续接入，旧入口继续可用。
- FE20 沿用 `shell/workspace.js` 的 windowHistoryKey 与 windowAlertsKey。历史读取签名为 `(context, signal) => Promise<observation[]>`，只提供授权内原运行同一窗口的观察帧。推送签名为 `(space, receive) => unsubscribe`，变更仅替换首页，撤权清除固定内容。无历史读取器仅显示授权原快照。WindowEvidence 的 observation 和 operations 插槽在宿主核验权限后装配。现有样本只在获准查证的行展开原请求身份，不推断额外运维权限。
- 目标查证使用 AttemptReceipt 和 lookupAttempt。普通写命令继续用现有 CommandConfirmation 与 createCommand，由领域适配器按原动作、请求和修订查证。公共入口修改须统一复核。
