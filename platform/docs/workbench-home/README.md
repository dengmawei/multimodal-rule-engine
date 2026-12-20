# 首页与跨页定位验证

[前端 #32](https://github.com/dengmawei/multimodal-rule-engine/issues/32) · 2026-12-20 · [构建与测试摘录](checks.txt)

前端回归构建 [c5f175a](https://github.com/dengmawei/multimodal-rule-engine/commit/c5f175a29ad3797ba8ba8035c795572075c41fc8)，工作目录为 `platform/workbench-ui`。验证环境为 Windows、Node 24.14.1、Chrome 159.0.8154.112、Playwright 1.65.1 和回环 Nginx 1.31.10。登录根地址后默认进入首页。带空间和页面的深链接维持原定位。访问记录仅存于当前浏览器，按管理前缀、空间与主体隔离，跨终端同步未启用。

## 浏览器与代理

[首页用例](../../workbench-ui/tests/browser/home.spec.mjs)用独占回环代理转发到 Vite 和 HTTP 样本，未调用生产服务。采集时将 `HOME_EVIDENCE` 指向独立输出目录，`HOME_FIXTURE_PORT` 指向样本上游，`HOME_PROXY_PORT` 指向仅转发至该上游的 127.0.0.1 管理端口。未设置后两个变量时，直接使用测试进程的回环端口。

| 范围和身份 | 预期 | 实测与证据 |
| --- | --- | --- |
| A · plant 空访问记录，operator 与 reader | 先提示接入和资产准备。只读用户能浏览，不能创建。空态无业务写入 | [编辑用户](editor.png)与[只读用户](reader.png)的第三步分别为编排与查看。进入画布后核对创建权限，返回首页。两个样本均无业务写入 |
| B · operator，temperature 修订 7 | 按节点搜索并收藏，回到同一修订和节点，返回保留筛选 | 搜索无匹配后改查 associate，收藏后定位并检查地址、焦点和可见比例。五档均无整页横向溢出。若点击前服务已变为修订 8，阻止覆盖，保留本地名称并[提示比较](conflict.png) |
| C · operator，G1，运行版 V3 | 首页与详情定位到同一运行事件，恢复后返回可见，事件失效有提示 | [等待 P102](waiting.png)进入[运行诊断](detail.png)，操作 op-1，范围 run-1，事件 wait-102，节点 associate，原观测 2026-12-20T04:00:31.000Z。服务样本更新后[返回显示恢复](recovered.png)，[原事件失效](expired.png)时提示。未发送控制命令 |
| D · 同一主体切换空间，同一空间切换为 peer | 隔离收藏，失权不展示旧引用。停更保留标时快照 | [切至 other](other.png)后收藏为空。peer 也看不到原记录。原账户再登录可定位，草稿拒读时清除本地引用并卸载原画布。观测返回 503 后[当前未知](stale.png)，重连重新读取，403 后不再展示 P102 |

[1920×1080](home-1920.png) · [1440×900](home-1440.png) · [1366×768](home-1366.png) · [1038×617](home-1038.png) · [390×844](home-390.png)

本次手机走查发现，已有运行但未访问草稿时，首次引导把等待事件推到了首屏之外。调整后优先展示可见运行。最初一次编辑用户测试因本机代理目录尚未就绪而拒绝连接，修复独占代理配置后整组复跑。换空间回归新增一次返回以覆盖首页历史项。单节点调试的 HTTP 夹具补齐了登录后只读的运行摘要请求。

## B · 真实草稿服务

[脱敏回执](service.json)和录像取自构建 [90af5dd](https://github.com/dengmawei/multimodal-rule-engine/commit/90af5dd9b81f8977b685b73634296575347eaa9b)，当时已接入共享摘要。之后合入分区日志的帧查证更新，重新执行前端构建、单元和浏览器测试。

复用 [#36 画布联验](../graph-workspace/README.md)的 [GraphPlanningApplicationsIT](../../build-verification/src/test/java/io/gewu/platform/verification/GraphPlanningApplicationsIT.java) 与 [Chrome 脚本](../../workbench-ui/tests/acceptance/graph-nginx-runner.mjs)。独占回环 MySQL 8.0.46、MinIO、包服务、工作台服务与 Nginx 管理和插件双源。以同一测试编辑主体开两个窗口。复跑沿用画布联验的定向 Maven 命令和全新隔离库桶，在构建 UI 后将 `HOME_GRAPH_VIDEO` 设为仓库外可写的 WebM 文件路径。两段录像均在重新认证完成后开始。

- [节点往返录像](return.webm)核对第二窗口恢复修订 4 的本地修改，选中 clean-a，首页回到同一节点，再返回并定位。焦点在原节点，未保存名称保持不变。
- [修订比较录像](conflict.webm)核对第一窗口保存至修订 5，第二窗口按修订 4 保存被拒。返回首页后提示比较，进入画布仍保留原修订、名称和差异表，保存被禁用。第一窗口模拟丢失保存响应后仅按原请求查询，一次提交得到修订 5。

## 真实联调边界

- 真实草稿验证使用集成夹具的角色算子，覆盖本次回访与冲突路径。[#16](https://github.com/dengmawei/multimodal-rule-engine/issues/16) 的实际资产和字段联动仍按自身条件验收。
- [#37](https://github.com/dengmawei/multimodal-rule-engine/issues/37) 的空间观测和状态解释由首页与详情共享。浏览器样本扩展了可选的 `eventId` 与 `eventExpired`。首页不生成事件身份，不从等待时长推断恢复。当前控制服务未提供该正式运行投影的真实 G1 事件。C 的证据只证明代理链路和前端交互，[#26](https://github.com/dengmawei/multimodal-rule-engine/issues/26) 的真实缺员、恢复及 [#27](https://github.com/dengmawei/multimodal-rule-engine/issues/27) 的实机走查待联调。
