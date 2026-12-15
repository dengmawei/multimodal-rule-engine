# WP09-T06 有限运行观察交付

## 1. 范围与入口

本增量承接 S3 规划 §8.7 和 §9.2。Vue 工作台可从已保存且当前校验有效的规则修订提交启动请求，或用运行操作 ID 打开现有运行。工作台暂存的草稿独立于本次运行采用的 `RunSpec`。有限输入的登记、逐步驱动及捕获继续使用控制面的正式接口。工作台可以推进自然终结后的收尾，外部目标交付及故障接管仍由对应控制操作负责。

| 页面区域 | 权威记录 | 展示边界 |
| --- | --- | --- |
| 运行身份 | 原操作、运行范围、规则修订、RunSpec 摘要 | 启动和收尾回执未知时，保留原请求 ID 供查询 |
| 来源进度 | 分片接纳、结算、水位线、迟到和坏质量终结 | 从未提交水位线的活跃分片显示等待 |
| 计算进度 | 提交帧、确认帧、各 Unit 已发布或待结算水位线、未关闭窗口 | 详情限 16 个 Unit、512 个提交帧及每 Unit 8 个窗口。超出时标记详情不完整 |
| 捕获结果 | 受审计的作用域内捕获记账、区间、结果身份和修订 | 默认查询 20 条，可主动缩小查询。读取截断和捕获额度不足分别展示。窗尾按分析范围标记 `PARTIAL` |
| 外部交付 | 原效果身份、同一帧摘要及目标确认凭据引用 | 捕获、目标确认未知、已观察目标事实和已确认分别展示 |
| 释放 | 原门、Worker 及包运行用途引用 | 确认关闭所需责任后才显示释放证明。`FINISHED_HELD` 保留已结算事实和待证明的旧 Worker 责任 |

## 2. 权限与运行配置

`GET /api/control/spaces/{space}/sample-starts/observations/{operationId}/time` 使用 `RUN_VIEW` 和精确空间范围，以只读一致快照投影运行信息。设备键及窗口仅构成有界运行摘要，不传送完整状态或输入载荷。`GET /api/control/spaces/{space}/sample-starts/results/{operationId}/time/{limit}` 沿用 `SAMPLE_RESULT_READ`、读取策略和既有审计。外部交付查询位于同一前缀的 `time/delivery` 和 `time/delivery/{effectId}`。页面按阶段、Unit 和状态序号核对效果身份，并展示交付记录的原帧摘要。启动及收尾沿用原 `RUN_START` 权限和原请求身份。

Nginx 的管理来源须将 `/api/control/` 精确转给控制服务。工作台包仍在原管理来源下提供，插件资源仍使用单独来源。可参考 [配置说明](../../platform/config-examples/README.md)。观测请求失败时，页面仅将已显示的同一运行快照标记为过期；切换操作 ID 会清除上一运行的详情。结果、交付摘要和运行概况分别读取，任何一项不可用都会在其对应位置提示。

控制操作记录发出时的选择修订和原请求 ID。用户查询其他操作后，迟到响应只能留待按原请求显式回查，不能切换当前操作、改写其 URL 或覆盖当前错误。交付摘要未返回时，捕获结果可先显示，交付区显示查询中。失败显示不可查。服务端明确返回目标未绑定时才显示平台捕获。已有目标的 `UNKNOWN` 仍属于该目标的待查证交付。

## 3. 验收方法

独立浏览器验收使用 `PeriodApplicationsIT`。它通过真实包安装、独立服务、MySQL、对象存储、Nginx 和 Chromium 执行。`t06.browser` 开启工作台观察，`t05.time-delivery` 启用独立目标回执事故，`t06.capture-quota` 使用一个效果的捕获最大额度。正常交付和额度不足分别执行，后者应保留未结算责任及对应材料。

在独立副本构建 Vue `dist`。从平台目录运行以下命令，环境变量分别指向仓库外连接文件、验收包 ZIP、带 Playwright 的 Vue 工程、Node 和 Nginx 二进制。额度用例改用 `-Dt06.capture-quota=true`，单独执行。

```powershell
$checks = @('-B', '-ntp', '-o', '-Pcontrol-external',
  '-Dtest=TimeRunObservationTest', '-Dsurefire.failIfNoSpecifiedTests=false',
  '-Dit.test=PeriodApplicationsIT', '-Dfailsafe.failIfNoSpecifiedTests=false',
  '-Dt06.browser=true', '-Dt05.time-delivery=true',
  '-Dt05.fixture-settlement-seconds=140', '-Dgewu.fixture-service-startup-seconds=100',
  "-Dt02.connections=$env:GEWU_T06_CONNECTIONS", "-Dt04.package=$env:GEWU_T06_PACKAGE",
  "-Dt04.ui-root=$env:GEWU_T06_UI", "-Dt07.node=$env:GEWU_T06_NODE", "-Dt09.nginx=$env:GEWU_T06_NGINX")
mvn @checks verify
```

| 验收编号 | 判定证据 |
| --- | --- |
| A02-S3-01 | 页面重载产生新会话，延迟送达旧会话回应，检查当前配置及真实保存修订；只读账号检查真实随包页面操作权限 |
| A13-S3-01 | 原运行捕获四个固定结果，UTC 区间和 `PARTIAL` 提示；比较一行查询与捕获额度拒绝。启用外部交付时按同一效果查证未知和确认 |
| A21-S3-01 | 无水位线、等待 R、等待捕获与投影异常分别呈现。刷新会从原操作恢复读取 |
| A22-S3-01 | 在真实请求已抵达服务端后丢失浏览器响应，核对原请求查询及唯一写入，核对草稿编辑时的原范围和 RunSpec |
| A25-S3-01 | 只读账号可观察运行，结果与控制受限；另一空间账号请求原操作的状态及结果时被拒绝。两个空间可分别接收同名设备 D1，未结算职责、结果和释放互不影响 |

WP09-T06 的验证范围为门 A 的受控有限运行。常规生产连接器、持续流、故障接管权限以及暂停、检查点停止和原计划续跑的控制路径由相应任务验收。

## 4. 当前复核证据

- 全量离线 Maven `verify` 通过。该次快照早于 `FINISHED_HELD` 的加入。更新后的控制服务针对等待状态及旧会话未证实释放另做了两条 Java 回归，两条均通过。离线构建与测试〔本地归档〕
- Vue 48 项单元测试、类型检查与 Vite 构建通过。Chrome 另以受控接口数据验证四条记录、两个部分窗、查询截断和原范围过期提示，此项只证明页面渲染行为。Vue 单元测试〔本地归档〕 Chrome 渲染冒烟〔本地归档〕
- A02-S3-01 的浏览器验证通过。两份包通过正式安装，插件来自独立 Nginx 来源。配置页重载后保留当前暂存并拒绝旧修订覆盖，服务端保存到修订 `2`，受限账户进入真实 iframe 只读。完整阶段制品摘要与证据同目录。浏览器事实〔本地归档〕
- 新的只读投影使用正式 Mapper 读取了 T04 已结束的测试运行。真实 MySQL 记录对应 21 个提交及确认帧、2 个 Unit、4 条捕获结果和释放证明，并可查到一条坏质量和一条迟到记录。这项定向验证使用了测试身份适配器。实际投影〔本地归档〕 复核程序〔本地归档〕
- 使用同一测试运行，真实 Chromium 158 经独立 Nginx、控制服务、包服务鉴权和 MySQL 查到了四个窗口结果、两条 `PARTIAL` 和实际释放证明。请求仅返回一行时提示截断。注入观察请求 `503` 后，页面保留原范围并显示过期，重新连接后恢复当前读取。仅有 `RUN_VIEW` 的账户请求控制被拒，另一空间查询同一操作的运行和结果被拒。截图〔本地归档〕 浏览器结果〔本地归档〕 权限结果〔本地归档〕 Maven 复跑日志〔本地归档〕
- 新运行的真实浏览器观察到等待 R、无水位线、编辑草稿后的原 RunSpec 和捕获额度不足。一次捕获成功，第二次返回 `TIME_EXECUTION_CAPTURE_LIMIT`，页面保留待捕获责任。第二个组织独立接收同名设备 D1 并完成，当地结果均值 `81.00`，原空间仍持有未结算捕获及其材料。第一次双空间测试缺少新空间的规划绑定，修复夹具的显式声明后复跑通过。复跑日志〔本地归档〕 运行事实〔本地归档〕 双空间结果〔本地归档〕
- 修订后的 Chrome 验收持有运行 A 的正式查询答复，切换至真实运行 B 后才送达。成功响应和模拟失败响应均保留 B 的观察范围、URL 和提示，A 仍可按原请求查询。新版 Vue 制品位于 `platform/target/wp09-verification/t06-browser-selection/workbench-ui.zip`。迟到控制应答〔本地归档〕 制品摘要〔本地归档〕
- 修订后的 Chrome 另经控制服务查了真实外部目标的历史责任。持有交付查询答复期间可以看到已捕获结果，页面展示查询中。释放答复后，未知用例显示同一目标的 3 项待派发和 1 项确认未知，并按原效果匹配帧摘要及空凭证。已确认用例显示 4 项已确认，并能打开原帧摘要与目标凭证。复测未修改历史派发或确认。未知目标〔本地归档〕 已确认目标〔本地归档〕
- A22 使用本批已准入的保存图创建了新的运行 `ref-37bbb1c32307`。真实 Chromium 双击启动和自然收尾，各只有一次 POST。丢弃真实 HTTP `202`、`200` 成功应答后，均用原请求 `ref-c1b4e73cb0ed` 查回同一运行。实际四个窗口、两次 `PARTIAL`、Worker 和运行门关闭、两个包运行引用释放及 Unit 撤销均有持久证据。启动〔本地归档〕 收尾〔本地归档〕 实际结果和释放〔本地归档〕 Maven 复跑日志〔本地归档〕
- 一次较早尝试同样通过了启动应答丢失测试，随后因历史 T04 包验证的 SDK 摘要与当期制品不同而无法准备 Worker。复跑使用已在当前宿主准入的绑定，并保留旧验证证据。历史验证摘要〔本地归档〕

已有测试运行的浏览器复核使用 `-Dit.test=PeriodApplicationsIT#readsCompletedTestRunThroughRealBrowserWithoutReexecuting` 和 `-Dt06.completed-test-proof=<测试运行 facts.json>`，保留上述凭据文件、Node、Nginx 和 Vue 路径。使用 T04 正常测试证据复核迟到控制响应、无绑定和查询异常；使用 T05 `external-delivery-no-lookup/facts.json`、`external-delivery/facts.json` 分别复核未知和已确认的交付。

A22 的快捷复跑使用同一测试入口和 `-Dt06.fresh-run-from-proof=true`，并将 `t06.completed-test-proof` 指向 `browser-quota-peer/facts.json`。保持包安装的验证 SDK 与本次 Worker 和包宿主一致，并提供原 `t04.package`。若重建 SDK 导致摘要变化，使用 §3 的新空间正式安装路径完成验证及启动。这项验收覆盖有界自然收尾。检查点停止和原计划续跑沿 T05 的独立验收。
