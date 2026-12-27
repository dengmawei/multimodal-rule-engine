# 压差通道 · 运行中的分段查证与目标核账 · #148 / #174

2026-12-27 北京时间，分支 `dengmawei/m3-fe26-release-transfer`。本次核对隔离环境单次有界通道。主线集成和最终签收另计。

## 版本与入口

- 先保存 [51291c5 普通采样](../sampling-pressure/README.md) 和 [2309aa0 签发与普通回归](../sampling-signed/README.md)。本轮干净起点 `6a6db6033c409a1a705231037e4234d973835c0a`。核实远端 C103 `53a9eb94eb6d0da3b36fd72119323614ef4cc63a` 后正常合入，提交 `442594469db78a8bdf31d2566d8fa7e76b8849fc`，树 `e7beaa47f9f3239d658b5bde5a3a7342ddd88926` 与预合一致。工作台和联验代码 `8572a962f7c12c44b7ae4fa503a5833ccfa2fadb`，在 workbench-ui 执行 `git log -1 --format=%H -- tests/review/sampling-channel` 查询证据版。
- [联验入口](../../acceptance/sampling/pressure.py) 仅显式 --channel 启用通道，调用 [sampling_services.py](../../../../build-support/local-integration/sampling_services.py) 原 exercise，Git blob `ad15811df04b77609fb322e5184151be14b3b90e`。只读对照 2b0ad86 的 pressure-channel.json 字段，未引入新版服务。上游记录 verified 后立即同步启动 [Chrome 原号查证](../../acceptance/sampling/pressure.mjs)，采集运行中视图后才交回上游。此基线没有后续撤权操作。
- [四服务与脚本](services.json) 包含制品、Nginx 配置、入口页摘要及脚本核账。临时 MySQL、Nacos、Kafka、MinIO、独立目标 A 和四服务按轮次隔离。[代理记录](proxy.txt) 只保留方法、路径、状态。[无许可](denied.json) 和 [获准](approved.json) 分别记录 Chrome 实际调用，浏览器不访问通道或目标原文，不注入响应。

## 本轮实测

轮次 `85e19d917a8d`，Nginx 62498，工作台 57555，控制服务 51379，Worker 53802。原图 `aebcfb7e-edb2-4afe-8ed8-28904607f890` R1，组 G1，运行 `run-11e15b56-e01e-42be-90b8-aa26862a4f66` V1。脚本和页面使用同轮授权，页面全部为 GET。经代理共四次 POST，分别为脚本发布、启动、prepare 和空体 channel，均返回 200。无 502，静态 favicon 返回 404。

| 核验项 | 原件和实际结果 |
| --- | --- |
| 许可、原修订与原命令 | 脚本和[页面](denied.png)未获准均为 403 SAMPLING_PUBLICATION_DENIED。精确授权后确认原稿仍 PARTIAL。[发布](publish.png) IDLE 修订 1，[启动](start.png) RUNNING 修订 2。Chrome 逐一比对原回执 |
| 签发 | 以单独的受管许可，规则 stage-planner-v1 和原运行号查 [prepare](managed.png)。原意向 START，决定与现状均 V1，受管修订 1。五个 p0 原点的继承序号仍为 0，不能当作当前提交头。页面确认按钮禁用 |
| 分段进度 | GET 同运行 /progress?after=0&limit=16 返回 200，与脚本直读完整响应相同，未截断。逐项匹配授权图、修订、计划阶段、代次与分区。[source](source.png)、[join](join.png)、[calc](calc.png)、[out0](out0.png)、[out1](out1.png) 每个 p0 提交头均为 2。通道 unresolved 为 0，各阶段无未决提交 |
| 目标 | out0 的 A、out1 的 dp 绑定修订均为 7，扫描至 2，各自累计确认 2、积压 0、在途 0、未知 0。每个末帧尝试与脚本同目标最后一次发送的 effect 和 attempt 相同。耗时、原始备份、计算队列与最老等待缺测，保留未提供或未观测。不能推定所有队列零积压 |
| 脚本独立核账 | 来源偏移 0、1，下一位置 2。A 首次发送后丢回执，原尝试 attempt-b8fb78b31fe4… 用同一 effect 和 attempt 查证确认。另一次发送为第二笔，合计两次 PUT 和一次原号 GET。A 落盘值与 dp 订阅值均依次为 0.7、0.8。依据 services.json 的 channel.effects、channel.values 与 verified，进度接口只返回末帧尝试与累计确认，页面不推断首次查证过程或订阅值 |
| 摘要差异与返回 | [运行总览](summary.png)的 /runs 仍返回 WAITING_INPUT、提交和交付 NONE、无帧和交付明细。独立分段快照单列当前分区提交和目标累计，保留列表口径。[运行诊断](detail.png)提示摘要缺曲线，可按运行号单查。返回后同版本原行恢复焦点。若需统一摘要读数，需控制端提供对应投影 |

## 复跑和边界

Windows 环境和启动依赖沿用[普通模式说明](../sampling-pressure/README.md#复跑)，按[签发轮说明](../sampling-signed/README.md#复跑)在 Maven 列表加入 ManagedRunLifecycleTest，并保留算子档案构建、工作台构建、单测和固定响应回归。已准备依赖后，从 workbench-ui 运行以下命令。

```powershell
python -B -X utf8 ../build-support/local-integration/test_sampling_modes.py
python -B -X utf8 tests/acceptance/sampling/pressure.py --channel
```

每轮新建 node_modules/sampling-channel-*，核对退出码、services.json 的 verified、approved.json 的 passed 和 proxy.txt 的写入次数。无参数及 --managed 使用原来的空进度断言和两次、三次写入审计。前两种实测见上一轮，当前候选仅实跑 --channel。不得在已有会话重发命令。

[回归摘录](regression.txt)包括 Maven 定向打包 14 + 18 项、工作台构建、292 项单测和 30 项固定响应 Chrome 回归，均通过。Vite 入口 631.76 kB 有体积警告。另跑上游入口模式单测 2 项通过。固定响应单独验证切换历史时点、撤销查询权限后清空目标确认和耗时零值。

未覆盖连续调度、重启恢复、真实撤权后读取、其他业务图、跨宿主迁移、压测、全量 Maven verify 或全部 Chrome 套件。后续在指定撤权候选上分开采集撤权前和撤权后，复核失权清除和原意向留存。
