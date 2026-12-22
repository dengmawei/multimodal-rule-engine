# 首页、运行列表与跨页返回

[#45](https://github.com/dengmawei/multimodal-rule-engine/issues/45) 第一批交付基于 `c212a94`，实现和测试见 [a510e0e](https://github.com/dengmawei/multimodal-rule-engine/commit/a510e0e287b9ec981dd175045886186b9b1e6205)。2026-12-22 在 Windows、Node.js 24.14.1、Vue 3.5.46、Playwright 1.65.1、Chrome 159.0.8154.112、Java 17 和 Maven 3.9.10 下验证。

## 读数和返回规则

首页、运行总览与诊断共用当前授权空间的 `GET /api/control/spaces/{space}/runs`。本轮未修改 HTTP 契约、路由参数、服务端、数据库或部署配置。[汇总规则](../../workbench-ui/src/home/run-summary.js)只处理经过[投影校验](../../workbench-ui/src/run/diagnostics.js)的记录。

| 页面所示 | 数据依据 |
| --- | --- |
| 已核实异常 | 每条运行按服务指定的一个首因计一次。节点和原因须存在。缺员核对等待状态与缺失或到期成员，执行失败核对失败节点和计算结果。目标异常核对交付状态和目标记录，回执待确认还须有原尝试。阶段积压、提交待核实、恢复缺口分别核对队列、原帧和恢复记录。 |
| 状态未知 | 事件过期或首因证据缺失、矛盾。投影停更、乱序或读取失败时隐藏当前计数，只保留快照供核对。拒读撤下数据。成员采样到期由服务确认，与观测失效分开处理。 |
| 计算进度与交付 | 分开读取实例、计算、分区帧和目标状态。待结清笔数取自 `deliveryBacklog`，可见队首数不代表积压量。查证不重发，等待阈值只改变优先顺序。 |
| 定位与返回 | 空间、操作、规则、机组、运行范围、运行版、节点、事件与观测时间用于回读定位。原运行换版后不复用同名新行。历史采样选点不改实时链接。首页关注分类、展开状态和原行，以及总览搜索、首因和阈值，按访问历史在会话内恢复。切空间重新授权，筛选和快照都不跨空间复用。 |

## F6 浏览器样本

使用 Vite 回环 HTTP 样本驱动实际 Vue 页面。下表数据只用于交互回归。类型检查、生产构建、113 项 Node 单测和 114 项 Chrome 用例通过，保留[相关 26 项及全套结论](browser.txt)。Maven 离线 verify 的 20 个模块构建成功，按本轮测试报告汇总 774 项，失败、错误和跳过均为零。

| 操作 | 预期与证据 |
| --- | --- |
| 展开[首页](home-evidence.png)的五条运行 | G1 原事件过期，G2 缺少对应交付记录，已核实异常 3 条，状态未知 2 条。 |
| 选择异常中的 G3，返回后进入[总览](filtered.png)，查 V4、回执待确认、10 秒 | 计算正常，提交待核实，A 回执待确认，B 已确认。待结清 18 笔。进入[诊断](diagnosis.png)核对输出节点、两份责任和 B 的回执。 |
| 总览和首页逐级返回 | 原行获得焦点，保留运行版与各页筛选。[390 像素返回页](mobile-return.png)与桌面沿用同一身份。 |
| 更新版本、失去新鲜度或切换空间 | V4 不接管原 V3 地址。[停更](expired.png)后不显示有效异常计数。原空间请求在新空间同名运行打开后才释放，新空间仍显示已恢复的成员。 |

[首页用例](../../workbench-ui/tests/browser/home.spec.mjs)覆盖读失败、拒读和迟到响应。[监控用例](../../workbench-ui/tests/browser/run-monitor.spec.mjs)另覆盖 1920、1440、1366、1038 和 390 像素视口下的历史冻结与返回。[单测](../../workbench-ui/tests/unit/home.test.mjs)核对九种首因的支持材料和反例。

## F5 与 F6 代理联调

按[均温运行诊断复跑说明](../run-diagnosis/README.md)使用独占的 MySQL 8.0.46、Kafka 4.1.2、MinIO、Nacos 2.5.2 和 Nginx 1.31.10。扩展[浏览器断言](../../workbench-ui/tests/acceptance/run-diagnosis.mjs)，在首次缺员和下一条采样之间从首页重新进入原运行，检查事件、运行版和原总览筛选。沿用原脚本的身份、回执与重开日志对照。

首次启动 Worker 未在 95 秒内监听回环端口。第二轮在 Worker 初始化时被工作环境重启中断。第三轮探针从控制服务启动起等待全部材料，300 秒到期时页面仍在补绑，探针退出，浏览器等不到缺员观测。三次均不计通过。[469556c](https://github.com/dengmawei/multimodal-rule-engine/commit/469556c) 将测试宿主准备过程拆成工作台就绪、建图完成和运行材料齐备三步，分别等待对应成功标记，每步限时 300 秒。服务启动时限、运行断言和正式服务均未调整。

第四轮从空目录复跑通过。浏览器经 Nginx 访问实际服务，受控宿主登记均温分区并驱动确定的故障时序。对照[浏览器记录](proxy/browser.json)和[重开事务日志与独立接收端记录](proxy/journal.json)，运行接口请求共 9 次，均为 GET。未授权、无权限、跨租户、错误尝试和重复参数分别验证拒绝。

| 步骤 | 结果 |
| --- | --- |
| [缺员诊断](proxy/MISSING.png)与[返回首页](proxy/home-return.png) | G1 的 P101 满 15 秒到期，第 2 帧已提交，暂无交付。首页保留异常分类和原行。再次打开总览，首因仍为 MISSING，搜索仍是成员关联节点 ID。运行版 V3 和受控发布对照 V4 分开。 |
| [待发布](proxy/PENDING.png)与[回执待确认](proxy/UNKNOWN.png) | 第 3 帧全员有效，目标 A 生效后丢回执。两次页面查证和协调器核实均指向原效果，目标日志只有一次写入和一次生效。 |
| [执行失败](proxy/FAILED.png) | 后续采样时间回退，偏移 3 未提交。此前已提交帧仍为第 3 帧，原目标回执仍已确认。 |

## 影响与交接

先比对了另一个工作区基于 `2bb8538` 的未合并运行页、历史观测与验收脚本。保留该工作区原状。本次在当前主线接口上实现历史节点隔离。未引入另一套运行登记、帧查证或草稿联调脚本。现有路由、命令协议、预览和草稿授权保持不变。

本次只确认当前可用的均温观测和浏览器交互。C52、C53 是计划中的后端前置，和 GitHub 工单编号 52、53 含义不同。第 7 批需按正式投影复核因果关联、过期边界及双模式跨空间回归。FE13、FE14、FE15 接续诊断时沿用冻结版本、原节点与原尝试，FE16 [#46](https://github.com/dengmawei/multimodal-rule-engine/issues/46) 汇总端到端结果。未验证新投影的真实多目标并发和跨空间乱序，未做本轮实机人工签收。

## 复跑

在仓库根目录执行以下命令。设置截图目录后，运行监控用例还会保存本轮的样本请求记录。

```powershell
mvn.cmd -B -ntp -o -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci --offline --no-audit
npm.cmd run build
npm.cmd test
$env:RUN_EVIDENCE = "$env:TEMP/fe12-samples"
node node_modules/@playwright/test/cli.js test
Pop-Location
```

离线执行需已缓存依赖。实机演示可按[工作台三页评审](../workspace-foundation/README.md)启动只读服务。原评审确认限于当时的版本。
