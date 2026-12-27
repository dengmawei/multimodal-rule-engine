# Chrome 本地回归记录

2026-12-27，北京时间。产品代码 257f45c，测试提交 bfb15c4，Chrome 159.0.8154.113，Playwright 1.65.1，Windows。使用真实 Vue 工作台、隔离的 HTTP 固定响应和无头 Chrome。首轮与整改范围见[评审记录](README.md)。

## 全量复跑

运行 npm.cmd run test:browser，使用仓库原配置，单进程、零重试。以下为 Playwright 列表报告汇总，剔除了本地路径、环境噪声及无关业务输出。

~~~text
Running 190 tests using 1 worker
190 passed (5.9m)
~~~

| 测试文件 | 通过数 |
| --- | ---: |
| [acquisition](../../browser/acquisition.spec.mjs) | 16 |
| [assets](../../browser/assets.spec.mjs) | 24 |
| [debug-workspace](../../browser/debug-workspace.spec.mjs) | 2 |
| [graph-pressure](../../browser/graph-pressure.spec.mjs) | 7 |
| [graph-temperature](../../browser/graph-temperature.spec.mjs) | 14 |
| [home](../../browser/home.spec.mjs) | 13 |
| [origin-policy](../../browser/origin-policy.spec.mjs) | 1 |
| [outputs](../../browser/outputs.spec.mjs) | 3 |
| [package-catalog](../../browser/package-catalog.spec.mjs) | 12 |
| [period-aggregate](../../browser/period-aggregate.spec.mjs) | 1 |
| [pump-journey](../../browser/pump-journey.spec.mjs) | 4 |
| [rule-trial](../../browser/rule-trial.spec.mjs) | 7 |
| [run-monitor](../../browser/run-monitor.spec.mjs) | 24 |
| [scenarios](../../browser/scenarios.spec.mjs) | 9 |
| [shared-interaction](../../browser/shared-interaction.spec.mjs) | 11 |
| [source-catalog](../../browser/source-catalog.spec.mjs) | 3 |
| [transfer-archive](../../browser/transfer-archive.spec.mjs) | 4 |
| [window-evidence](../../browser/window-evidence.spec.mjs) | 9 |
| [workbench](../../browser/workbench.spec.mjs) | 14 |
| [workspace-review](../../browser/workspace-review.spec.mjs) | 1 |
| [workspace](../../browser/workspace.spec.mjs) | 11 |

首轮 187 项中 185 项通过，两项失败均为 debug-workspace 的接口白名单不接受自动查询窗口异常。保留原白名单，修正查询时机。复跑还包含后来补入的主动查询、撤权清除及丢失原观察位置用例。

第二轮 189/190。workbench.spec.mjs 的第 327 行用例预期原节点带系数 0.01、精确大整数和 null，实际收到空对象。测试页面在宿主初始化完成前已能输入，INIT 消息可覆盖输入。补充宿主握手就绪、输入值和节点对话框关闭断言，未改生产插件代码、最终 JSON、连线和保存次数断言。该用例使用 --repeat-each 5 独立复跑 5/5，再按默认设置执行上述全量复跑。

## 窗口专项

单独执行 npm.cmd run test:browser -- window-evidence，终版原件 9/9 通过，33.8 秒。以下行号为全量复跑的用例序号和耗时。

| 序号 | 通过的用例 | 耗时 |
| ---: | --- | ---: |
| 156 | 三页首屏、原节点、键盘和主题 mixed | 2.8s |
| 157 | 三页首屏、原节点、键盘和主题 light | 1.7s |
| 158 | 三页首屏、原节点、键盘和主题 dark | 1.6s |
| 159 | 窄屏保留返回、滚动、首页筛选与固定事件，直达两个子页 | 1.9s |
| 160 | 返回时缺少原观察位置不能退回最新帧 | 1.1s |
| 161 | 固定时收到撤权即清除，后退不能复活原事件 | 1.1s |
| 162 | 只读原尝试，断网与迟到响应不触发重发 | 1.1s |
| 163 | 返回重验修订，拒绝清空后退内容，地址不能恢复权限 | 1.4s |
| 164 | 切空间及退出后退无法回看受限内容 | 1.1s |

## 查证现场

[补录脚本](capture.mjs)独立运行，固定响应从 9d3b5a9 读取。实录请求全部为 GET，服务不接受写入。业务接口及评审历史请求如下，不含静态资源、引导文件或凭据。

~~~text
GET /api/t05/spaces/demo/operator-access
GET /api/control/spaces/demo/runs
GET /api/control/spaces/demo/runs/alerts
GET /api/workbench/spaces/demo/graphs/temperature/revisions/8
GET /api/control/spaces/demo/runs/run-1/events/t5/windows/0/COMPLETE
GET /review-history.json
GET /api/workbench/spaces/demo/graphs/temperature/revisions/8
GET /api/control/spaces/demo/runs/run-1/events/t5/windows/0/COMPLETE
GET /api/control/spaces/demo/runs/run-1/targets/B/bindings/2/effects/effect-B/attempts/B-1
~~~

[原时刻诊断](mixed-diagnostic.png)与[查证后](confirmed.png)保留相同的事件、周期及修订。第 14 秒的确认只增加查证结论，发送次数仍为 1。上述请求不能证明真实目标收到了业务消息。
