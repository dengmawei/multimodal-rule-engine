# 端口契约与通用画布实机评审 · F2

[#56](https://github.com/dengmawei/multimodal-rule-engine/issues/56) · [SDK 声明](../sampling/sdk.md) · [首页与返回](../workbench-home/README.md) · [场景模板 #57](https://github.com/dengmawei/multimodal-rule-engine/issues/57)

2026-12-22，Windows 11 x64，Chrome 159.0.8154.113，Node 24.14.1，Vue 3.5.46，Java 17.0.19，Maven 3.9.10。基线 `056fe72`，实现 `2687f86`，同步 #54、#57 后为 `ac0b734`，窄屏用例 `36e91c8`，整合 #55 后为 `925ca37`。样本、代理实测和人工评审分别记录。

## 固定压力样本

[浏览器脚本](../../workbench-ui/tests/browser/graph-pressure.spec.mjs)通过 Vite 运行工作台，Playwright 拦截管理 API，使用测试编辑身份。P001 两条同类型读数均提供 pressure，分别接同一个配对节点的 inlet、outlet。按[独立样本](../pump-samples/README.md)，出口 1.00 减入口 0.30 应为 0.70 MPa。这里仅核对端口和字段归属。双输入由评审夹具声明，SDK 示例包本身只有一个 reading 输入，浏览器没有执行压差算法。

| 步骤 | 独立预期 | 实测 |
| --- | --- | --- |
| [选中读数](candidates.png) | 两个输入均可接，集合端口不能接读数 | 两个输入有勾选标记，分别列出推荐。rows 显示虚线 |
| [误接](rejected.png)后拖连、点击 | 错误落在集合输入，不增加边。入口拖入、出口点击，两个同类节点可同时保留 | 错误指出 members，焦点落在 rows。单行 difference 拖入也被拒绝。paired 可连接 rows |
| [选择出口字段](selection.png)并[应用](paired.png) | 两个 pressure 区分来源，参数只写标量 | 选中 out / reading → outlet，valueField 保存为 pressure，引用单独保留 |
| [断线重开](disconnected.png) | 不能自动改绑同名入口，保留原值并阻止将失效继承应用到节点 | 修订 8 重开仍显示原出口，继承失效。拖回原出口后引用有效，修订 9 回查端点与原点击一致 |
| [目录](catalog.png) | 当前节点契约与参数说明同页可查 | 精确包对应的配对节点展示两个十进制输入、MPa、单行和按组集合输出 |
| [390×844 键盘操作](mobile.png) | 误接滚动到目标，取消后清除候选 | rows 获得焦点，页面无横向溢出。重新选 paired，按 Esc 后没有新增连线 |
| 运行监控 | 允许定位，不允许移动、拖入算子或写草稿 | [运行图用例](../../workbench-ui/tests/browser/run-monitor.spec.mjs)核对原位置、可写控件及网络请求，五档视口复核节点返回 |

## 接口边界和恢复

- 沿用工作台空间内的 `graphs/{id}` 和 `plan-preview`。修订、代次使用十进制字符串。图 ID、保存 ID、预览基准修订、节点 ID、摘要及代次沿用原校验。读取和预览仍由服务端分别核权。
- 编辑响应在 `analysis.nodes[].ports[]` 新增可选 `guidance`，列出事件种类、连接数范围、字段要求、继承输入和候选检查。仅从本轮实际解析的输出或有效冻结计划生成检查。[服务端投影](../../workbench-service/src/main/java/io/gewu/platform/workbench/graph/application/PortGuidance.java)复用规划器规则，超过 1024 对候选时省略检查。缺检查不标为匹配，旧均温提示沿用原规则。未解析连线仍要预览，整图准入以正式规划结果为准。旧摘要和不完整保存可手动预览刷新。
- `GraphCanvas` 负责锚点测量、绘制、选中和定位。父页面持有编辑权限及连线回调。运行监控复用只读模式。图修订内按节点、端口、字段 ID 定位，另核对目标参数、目标输入、包摘要、代次和字段声明。显式选择的来源随 `editorStateJson.fieldReferences` 保存。撤销恢复同一快照，断线不清引用，改值、删除目标或换包清理对应绑定。原业务图、冻结计划和算子参数格式保持不变。模板来源仅从授权回读恢复。
- 首轮回归发现缺绑定位抢占节点键盘焦点、摘要失配后标题多出标识。改为接线问题定位端口，其他问题保留节点焦点，仅同名节点追加区分标识。压力夹具首次拦截范围过宽，误拦前端模块，收窄至管理源 API 后重跑。上述失败均未计入通过。

## 真实服务与首页往返

[代理实测](service.json)使用 `2687f86` 前端制品和同次构建的包服务、工作台服务。Nginx 管理与插件双源、独占回环 MySQL 8.0.46 和 MinIO，测试编辑身份开两个窗口。真实算子是 [GraphHttpPlanningEntry](../../package-service/src/test/java/testplugin/GraphHttpPlanningEntry.java) 的四个实例。第一次跑通代理后，在全新实例复测首页返回和重开端口数。第二次的 8 项制品测试与 7 项集成测试通过。制品摘要见 JSON。后合入的目录、模板和资产页在本地整合构建中验证。

| 操作 | 独立预期与实测 |
| --- | --- |
| 修改角色并保存 | 原边应保留并指出端口变化。重读修订 4 仍有三条边，其中一条待修复。改回处理节点后原边恢复，预览和[修订 5 重开](real.png)均展示 6 个端口提示、3 个执行阶段、2 条阶段交换 |
| [首页](home.png)返回 | 应回原图和原节点。修订 4 重认证后恢复本地标题，经首页返回到 clean-a，键盘焦点和本地修改保留。服务端推进到 5 后从首页打开差异，第二窗口仍基于 4，保存禁用。此次仅启用两项业务服务，首页运行关注显示不可用，未据此判断运行状态 |
| 丢失保存响应 | 预期只提交一次。实测一次写入，按原身份 GET 查得修订 5，重开后移动位置仍为 63、55。4 个配置会话的包授权均已释放 |
| 未授权、旧修订和非法配置 | 委派写入在读取前被拒，过期预览被拒。未准入配置返回 HTTP 422，本地内容保留，服务端仍为 5，配置未变 |

## 复跑与交接

在 `platform/workbench-ui` 使用本机 Chrome。下列命令的最后一项可去掉文件过滤器跑完整浏览器套件。

```powershell
npm.cmd ci
npm.cmd run build
npm.cmd test
$env:PRESSURE_EVIDENCE='../docs/graph-pressure'
npm.cmd run test:browser -- graph-pressure graph-temperature package-catalog run-monitor scenarios
```

Java 在 `platform` 执行 `mvn.cmd -B -ntp verify`。专项可按下列命令复核。全量本地验证 20 个模块成功，808 项。随后新增的投影测试和既有语义、授权测试共 19 项通过。代理复建使用[隔离环境说明](../workspace-shell/README.md#复跑)和[真实草稿定向命令](../graph-workspace/README.md#c--真实草稿服务)，将 `HOME_GRAPH_VIDEO` 设为仓库外本轮独占的 WebM 文件路径，同时生成首页截图。验证时核对 `facts.json` 与 `browser-facts.json` 完成标志。

```powershell
mvn.cmd -B -ntp -pl workbench-service -am test `
  '-Dtest=PortGuidanceTest,SavedContractReportTest,GraphSemanticAnalyzerTest' `
  '-Dsurefire.failIfNoSpecifiedTests=false'
```

同步 #55 时增加的 fflate 依赖使一次在途目录测试加载失败。安装锁文件中的新依赖后重新构建，整合版通过类型检查、生产构建、137 项前端单测及 133 项浏览器用例（两个 Playwright worker，重试 0），含 1440 宽目录定位回归。中途失败的批次不计入验收。

待联合评审的内容包括同名节点区分、端口选中与错误提示、首页返回后的原位焦点。本次没有人工视觉签收。C44、C63、C46 的真实双端口压力包与整图运行仍待联调。FE07、FE09 可按原图修订、节点及端口身份接续配置和诊断，复测真实模板实例的断线保存、换代与恢复。样本结论不覆盖跨泵业务校验、百泵运行吞吐和正式发布。
