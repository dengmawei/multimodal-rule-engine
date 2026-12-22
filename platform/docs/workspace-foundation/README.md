# 工作台导航与公共状态

## 组件约定

| 边界 | 持有者与规则 |
| --- | --- |
| 空间 | App 在授权通过后创建访问代次。退出、撤权和切换空间销毁本次访问的页面位置与请求。历史地址只用于重新定位。 |
| 导航 | navigate 新增历史项，locate 只更新本页对象。后退与前进恢复各自的筛选副本。筛选不进地址、浏览器历史数据或本地存储。 |
| 定位 | 首页区分最近访问与收藏。数据接入携带来源、流和两种修订。业务资产按类型和对象 ID 定位。算子目录按安装记录核对。画布与调试使用草稿修订。正式运行使用操作、机组、规则、运行范围、版本和观测时间。地址是定位意图，显示和操作以对应服务回读为准。 |
| 列表 | ObjectList 只在 READY 下展示匹配行或空态。LOADING 显示读取中，DENIED 清除可见内容，其他读取失败显示未知并允许重读。只有相同范围和修订才恢复选中位置。 |
| 观测 | 首页与监控共用空间投影。失败后最后快照仅供对照，当前状态未知。拒绝读取清除快照。 |
| 命令 | 领域页持有原意图和回执校验。createCommand 固定原请求 ID，超时或查证失败保留待核实状态。CommandConfirmation 只提供原请求查证，关闭弹窗不重发。 |

读取失败的样稿为「读取失败，当前状态未知。重试读取」。写入未决的样稿为「结果待核实 · 原请求 ID · 查证原请求」。两条路径分别重读资源和查证命令。

## F6 三页实机评审

2026-12-22，北京时间。[任务 #43](https://github.com/dengmawei/multimodal-rule-engine/issues/43) 的用户在本次交付会话中确认已实机查看，三页交互通过。以下是实际 Vue 页面和只读 HTTP 样本，截图尺寸以 1440 × 900 视口为基准，长页完整截取。

| 页面 | 评审路径 | 后续衔接 |
| --- | --- | --- |
| [采集目录](directory.png) | 筛选 D1，区分同设备的驱动端与非驱动端。选 cp1de，查看流修订 1 和解析修订 3。 | FE04 核对来源与列表定位，沿用选中和返回约定。 |
| [机组差异](asset.png) | 查看 G1 候选修订 3，选择 R1 只读快照。原成员为 P101、P102，新增 P103 缺绑。 | FE05 核对资产对象及修订差异。 |
| [首页](home.png) | 从 G1 进入诊断，核对运行版 V3 和最新发布版 V4，再返回首页。计算、提交、交付分别显示。 | [FE12 #45](https://github.com/dengmawei/multimodal-rule-engine/issues/45) 接续运行列表和正式观测。 |

本轮由工作台使用已有业务组件组合代表视图，未引入平行业务实现。评审结论限于上表交互。未将其他工作区未合并的运行页改动或后续各模块独立交付计入本轮。

### 本机复跑

在 Windows 的 `platform/workbench-ui` 使用 Node.js 24.14.1、Vue 3.5.46、Playwright 1.65.1 和 Chrome 159.0.8154.112。

```powershell
npm.cmd ci --no-audit --no-fund
npm.cmd run build
npm.cmd test
$env:REVIEW_EVIDENCE = "$env:TEMP/workspace-review"
npm.cmd run test:browser
node tests/acceptance/workspace-review.mjs
```

最后一条单独启动[回环评审服务](../../workbench-ui/tests/acceptance/workspace-review.mjs)。打开终端输出的三个地址，分别使用该进程输出的模拟凭据。该服务只响应样本 GET，关闭终端或按 Ctrl+C 停止。请勿输入真实凭据。

### 接口和异常路径

未修改服务端接口、数据库和部署配置。[路由](../../workbench-ui/src/shell/routes.js)新增可选 `category=assets|templates|groups`，用于资产分类下尚未选中对象时的定位。继续支持原有对象链接。已有 `installation` 现在按安装 ID 恢复管理区，尚未加载到时提示继续翻页。正式运行的精确地址和草稿修订不可互换。首页和监控共享已读快照，后退只恢复筛选和目标，不从历史恢复授权或命令。

| 验证入口 | 断言 |
| --- | --- |
| [工作台](../../workbench-ui/tests/browser/workspace.spec.mjs) | 六入口、混合与浅深主题、两档密度、五档视口。延迟同空间第一次规则目录响应，离开再返回后只显示第二次结果。同名规则切空间不串页。 |
| [公共组件](../../workbench-ui/tests/browser/shared-interaction.spec.mjs) | 区分加载、空目录、无匹配、拒读和失败，覆盖选择取消、修订失效、乱序返回。 |
| [首页](../../workbench-ui/tests/browser/home.spec.mjs) | 刚读到空列表再断流，只显示[当前状态未知](unknown.png)及快照时间，不能继续断言暂无运行。拒读撤下明细。 |
| [运行](../../workbench-ui/tests/browser/run-monitor.spec.mjs) | G1 缺员、G3 回执待确认两组筛选分别前进后退。样例启动查证晚到不替换正式运行。暂停响应丢失后[查证原请求](command.png)，离页返回仍是同一请求，仅一次 POST。 |
| [资产](../../workbench-ui/tests/browser/assets.spec.mjs) | 返回 P101 恢复查询，切换分类取消旧对象定位。另用 [#40 百泵清单](../pump-samples/README.md) 映射初始只读目录，核对 [P061 缺出口](pressure.png) 与 P062 单独直报压差。与上面的温度机组分开执行。 |

首次回归中隔离调试的样本每次都返回序号 1。重复快照被拒后，旧页面仍显示空列表，新页面显示未知，原空态断言因而失败。修改[样本](../../workbench-ui/tests/browser/debug-workspace.spec.mjs)使每次新观测递增，保留空态断言和重复序号拒绝检查。

## 构建与真实代理

候选 [2c51c08](https://github.com/dengmawei/multimodal-rule-engine/commit/2c51c08661aa16676e1968c39592647b5200cb43) 基于 `a908590`。前端类型检查、生产构建、111 项 Node 单测和 [111 项 Chrome 用例](browser.txt)全部通过。另按[泵样本复算步骤](../pump-samples/README.md)核对 13 条温度记录、22 条交付及订阅记录、216 条计算记录，12 项反例测试通过。

原演示入口 18080 未连接，不计入结果。独占回环环境按[双空间联验步骤](../workspace-shell/README.md)配置空 MySQL 8.0.46、MinIO、新桶和临时连接文件。在 `platform` 用 Java 17、Maven 3.9.10、Nginx 1.31.10、真实包服务和工作台服务运行以下定向验证。三个环境变量分别指向 Nginx、Node 和专用测试连接文件。

```powershell
mvn.cmd -B verify `
  "-Dverification.compact-fixture-processes=true" `
  "-Dtest=B1PackageArtifactTest" "-Dsurefire.failIfNoSpecifiedTests=false" `
  "-Dit.test=GraphPlanningApplicationsIT,ArtifactsIT,VerifierArtifactIT" `
  "-Dfailsafe.failIfNoSpecifiedTests=false" "-Dworkbench.sessionBrowser=true" `
  "-Dt09.nginx=$env:NGINX_EXE" "-Dt07.node=$env:NODE_EXE" "-Dt02.connections=$env:CONNECTIONS_FILE"
```

[脱敏结果和产物摘要](proxy.json)记录 8 项制品测试与 7 项集成测试，失败和跳过均为零。原图直达、重新认证刷新和延迟释放的原空间目录请求均为 200。切换同名规则后保留目标空间的对象，退出后退不恢复工作台。撤权返回 403，撤下画布。只读、编辑两次预览均完成关闭审计并释放授权。未执行全量 Maven 测试。

## 交接限制

本次真实代理覆盖会话、空间、草稿和预览。百泵目录、运行版诊断和命令异常使用协议样本。没有在此轮写入真实百泵绑定，未对独立和混合来源做带载联调。[性能基线 #41](https://github.com/dengmawei/multimodal-rule-engine/issues/41) 的进度和吞吐结论由该任务提供。后续 [FE02 #44](https://github.com/dengmawei/multimodal-rule-engine/issues/44)、FE03 和 FE06 分别复用来源、目录选择和命令查证约定，由 [FE16 #46](https://github.com/dengmawei/multimodal-rule-engine/issues/46) 汇总双模式真实回归。
