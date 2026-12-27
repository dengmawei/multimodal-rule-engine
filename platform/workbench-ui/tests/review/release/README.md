# 发布与分区交接复测 · [#174](https://github.com/dengmawei/multimodal-rule-engine/issues/174)

2026-12-27 北京时间。独立前端候选完成，真实控制端未接通，原议题继续联调。所有业务回执和截图均来自固定响应。真实代理连接失败单列在下文。

## 版本交接

| 对象 | 版本与用途 |
| --- | --- |
| 启动基线 | dengmawei/multimodal-rule-engine 的 origin/main 与干净 HEAD 同为 `d5b4563157e7ffc23990092ab45d9fa36d0201e5`，同名远端分支不存在。复核时 main 已到 `ec0535e50c125ee3e32141da2de9ec2cd08d7c29`，未合并或改写主线 |
| FE17 #139 | #189 合入 `23372c691475908e012140a6644aca483d7f4f7e`，分支尾 `6d5f2ee686eede3f083c108f3309a9770185142d`。沿用空间身份、返回定位、原请求状态与确认弹窗，复测撤权和离页查证 |
| C87 #153 | #203 合入 `13ab954433bf46e39108482af34e28ecc2b0dfc1`，分支尾 `f59b15d08d60564bcc05c5eb1f68f37aded12b5a`。核对 [计划依据](../../../../execution-plan/OperatorPlanAdmission.md) 和 [上游联验记录](../../../../package-service/src/test/scenarios/plan-admission/result.txt)。测试直接读取 [班次原件](../../../../execution-plan/src/test/resources/operator-admission/v1/shift.json) 的 line V3，偏好枚举对齐 PartitionPlanner。未重跑上游编译服务 |
| 交付 | `dengmawei/m3-fe26-release-transfer` 代码与测试 `39ba8f926564fff3d2a2f7dee554ce6045ca7d1d`，本目录随其后的证据提交交付。集成 SHA 和主线回归待协调端记录 |
| 待联调 | FE20 #148 远端分支见 `984b34cd64e7578d2f5846cba7f850de78c71d19`，未合到本基线。C102 #173、C103 #175 未取得同候选服务及部署版本。三者未在本轮签收，C104 待联调完成后复核 |

Windows，Node 24.14.1，npm 11.11.0，Vue 3.5.46，Vite 8.3.8，Playwright 1.65.1，Chrome 159.0.8154.113，Nginx 1.31.10。配置沿用基线，Git blob 分别为 package-lock.json `a5da520d`、vite.config.mjs `acf17085`、playwright.config.mjs `b65f7598`。代理配置由 [脚本](../../acceptance/release-proxy.mjs) `31f16ee0` 建立独立回环前缀。没有改动 Nacos、数据库、后端或生产配置。

## 预期与实测

| 路径 | 预期 | 本机实际 |
| --- | --- | --- |
| 类型与构建 | 通过 vue-tsc、Vite | 通过，主入口 550.22 kB，gzip 183.93 kB。保留大于 500 kB 及插件耗时提示 |
| 单测 | 校验身份、复核、权限和分区下界，旧观测不能覆盖结果 | 252/252，零跳过。含 [全部 v2 复核原件](../../../../contract-json/src/test/resources/workbench/v2/reviews.json)、旧契约和历史交接回放 |
| Chrome 直连固定响应 | 旧修订、权限变化、路由返回、归档、故障查证无回归 | 开发中 64/64。补充旧修订、命令详情收起和进度校验后，交付版 [22/22 专项](chrome.txt)。两轮有重合，没有全跑其他工作台浏览器模块 |
| Chrome 经 Nginx 加载 dist，固定 HTTP 上游 | 偏好、旧修订撤权、回退三条路径 | 3/3，16.2 秒。[控制请求摘录](proxy.txt) 顺序为方法、路径、代理状态和上游状态。测试主动制造的 504、403 均保留 |
| [候选复核](review.png) | 均衡默认，低延迟缺新报告、节约模式无写权时禁止发布，高吞吐绑定独立计划 | 通过。旧 R8 报告不覆盖当前 R0，撤权后候选清空。偏好不会变更触发、日历或交付策略 |
| [发布和启动](publish-start.json) | 未知后只查原命令，发布不启动，启动另取写权 | 发布 POST 504，按 4b4115f2… GET 后确认控制修订 1、IDLE。再选均衡后独立启动 93e6c78b… 仍用已发布高吞吐指纹，控制修订 2、RUNNING |
| [旧责任](pending.json) 与 [告警](alarm.png) | 定位封存段和原尝试，阻止无共同日历边界、未恢复告警或变更分区数的在线交接 | 定位 V3、A R7、original-52 并聚焦，未重发。无共同边界与告警 A1 分别阻断回退，390×844 无水平溢出。变更分区数、窗口未结、待核准由单测覆盖 |
| [回退回执](rollback.json) 与 [接续位置](rollback.png) | 整组核对，保留无输出的状态提交 | c322fbdc… POST 504，第一次 GET 虽称确认但仅有 p0，继续待核实。第二次 GET 双分区齐全，旧观测仍阻止操作。回读控制修订 5、代次 3、V3 后 p0 从 54 计算，新接管起点 55，p1 从 38 计算 |
| Nginx 转发真实控制服务 | 至少收到服务端明确的未认证或拒绝响应，随后在授权环境做业务联验 | **未通过**。18:02:34 无凭据 GET /api/control/spaces/demo/runs 返回 502，上游 127.0.0.1:18084 连接被拒绝，Nginx 记录 connect() failed 10061，直连 curl 退出 7。未发送真实写命令，未测真实用户授权、Worker 写权、持久化或接收端次数 |

首次构建报 TS2339，已将选择事件移到脚本处理。首次 nginx -t 因缺少 temp 父目录失败，已在独立前缀创建并复跑。早期代理固定样本首页 /runs 返回 404，已补独立空列表，交付版复测 200。代码提交期间出现共享 packed-refs.lock 占用提示，未操作共享锁，已核对本分支 HEAD、父提交和工作区。

## 接线与复跑

- 入口为现有规则编排的“版本与启停”和运行监控的“运维操作”。旧版 point-rules 缺少候选集时按保存稿检查，偏好与日历标记未提供。现有图入口仍受成员关联或结果输出条件限制。
- [样本](../../fixtures/release.mjs) 中的 `releaseReview` 与 `ACTIVATE/ROLLBACK.continuity` 为待对接的可选投影。候选含保存稿指纹、操作许可、四种偏好对应的服务端计划、v2 复核、已认可的试算报告、目标和日历。服务端需将报告与计划、授权、资源版本绑定并重验。当前前端只向已有准入和命令端点传原协议的修订和计划指纹，没有发送线程设置，也未实现正式 v2 发布接口。
- C102 需同向返回控制修订、持有代次、日历共同边界、旧版告警或窗口引用、完整阶段分区及批准结论，整组回执需声明 partitionReceipt。待核对真实字段、单版多日历分支、故障接管及停写转换。旧接口仍按既有规则展示，不能据此推断新能力已部署。FE20 需以同一运行、空间、旧修订与节点核对往返。C103 需给出正式装配、Nacos 版本和获授权样本。
- 在同一候选上按上述顺序重放发布、查原请求、独立启动、拒绝和回退。记录真实请求与控制审计、旧代隔离、每分区提交头、告警自然恢复、原交付尝试与接收端次数。同步复核失权、控制修订冲突、部分回执、过期观测及旧图返回。沿用 #174 追加集成 SHA、代理和主线证据。

从 platform/workbench-ui 执行，`$nginxExe` 指向本机已安装的 Nginx。代理脚本只停止自己启动的实例，记录写入本轮 node_modules/release-proxy-* 目录。最后一条探测命令单独运行，当前环境预期非零退出。

```powershell
npm.cmd ci --no-audit --no-fund
npm.cmd run build
node --test --test-concurrency=2 tests/unit/*.test.mjs
node node_modules/@playwright/test/cli.js test graph-temperature.spec.mjs graph-pressure.spec.mjs run-monitor.spec.mjs transfer-archive.spec.mjs workspace.spec.mjs --workers=1 --grep '候选|发布|启动|归档|交接|接续|激活|controlScope|commands|授权拒绝|原版本|运行换版|失权'
node tests/acceptance/release-proxy.mjs $nginxExe
node tests/acceptance/release-proxy.mjs $nginxExe 18084
```
