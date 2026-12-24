# 规则发布、启动与原命令查证

后续[写权预检、等待首值与未授权激活联验](../run-joint/admission.md)单独记录。

2026-12-24，北京时间。[任务 #75](https://github.com/dengmawei/multimodal-rule-engine/issues/75)，基线 `50ecf4ea62de0e73e5bf590c45b07c0d8f392d51`，前端实现及测试 `cbb1e3dfe6478aee15a93d38f0dce641ad4d17c2`。

## F3 与 F5 的真实均温链路

通过本机 Nginx，以 Chrome 操作独立空间，使用本次构建的算子包及服务、MySQL 8.0.46、Kafka 4.1.2、Nacos 和 MinIO。合成输入只写入本轮临时主题。脚本返回 `PASS lifecycle`，已清理私有进程和临时卷。[接口回执与进度摘录](live.json)包含原请求、控制修订和实例身份。

1. 从 G1 选择驱动端温度并连线。有效期 0 秒报 VALIDITY_INVALID，90 秒报 VALIDITY_SCOPE_DENIED，恢复 15 秒通过。读者查询正式版本返回 403。发布与启动检查都指向同一份 R1 计划。
2. 发布 V3 后回执为 IDLE，运行列表为空。将草稿保存至 R2，给机组添加未绑定的 P103。[版本详情](live-versions.png)标出差异。独立确认启动后拦截并丢弃已成功的响应，[只能查证](live-unknown.png)。GET 返回的请求与原回执完全一致，[运行仍使用 R1 的 P101 和 P102](live-running.png)。
3. 浏览器对发布、启动、暂停、恢复、停止各提交一次。测试探针另行同文重放，回执一致。复用 ID 改控制修订返回 409。新 ID 携带旧修订暂停，拒绝结果可查。数据库共五条已确认命令。
4. 独立预期均温 25 ℃、30 ℃，分区日志实测一致。暂停时提交序号停在 2，恢复后持有代次升至 2，提交序号到 3。撤回本轮运行包引用后自动暂停，原因 RUN_PACKAGE_REFERENCE_INACTIVE，未提交第 4 条。停止后释放实例引用，发布引用仍在。未把待发送结果计作外部交付成功。

## F3 与 F5 的浏览器固定样本

以下压差图使用 Chrome 与 Playwright 拦截的接口，结果只说明前端行为。预期由测试指定，未使用生产业务数据。

| 场景与预期 | 观察结果 |
| --- | --- |
| 压差 R7 将 P001 的入口变化写至 dp。未绑定、另一来源占用、实际点不匹配、环路或预检 503 均须阻断 | 「运行此修订」不可用。独立分支预检通过才打开版本详情。目标绑定从 R2 变化到 R3 时，未调用正式准入 |
| 恢复 R2 并检查发布。确认前零写，发布后仍无实例 | [已发布 v1，运行实例为空](published.png)。草稿和已发布版的指纹分别用于发布、启动，未跳到样例启动 |
| 启动返回未绑定，再返回无空位，均不可启动 | [未就绪](capacity.png)。检查只由用户重试。三次启动检查后，只有 STARTABLE 进入确认 |
| 已绑定的上游尚未提供读数。丢弃启动响应，刷新并重新登录，依次返回 202、403 和同一请求的确认 | [未决时仅可查证](unconfirmed.png)。命令写入共一次 PUBLISH、一次 START。三次 GET 都携带原启动 ID。[已启动并等待读数](waiting.png)，等待原因取自服务端样本 |
| 兼容报告齐全，未授予 ACTIVATE。授权后更换交接目标或撤权 | 无授权时不显示激活，原确认作废，零写。另测交接丢响应后进入运行监控，核对同一请求 ID，回规则页 GET 确认。已停止的实例未被迟到回执恢复 |

复核入口为[压差图](../../workbench-ui/tests/browser/graph-pressure.spec.mjs)、[均温图](../../workbench-ui/tests/browser/graph-temperature.spec.mjs)、[运行监控](../../workbench-ui/tests/browser/run-monitor.spec.mjs)和[准入单测](../../workbench-ui/tests/unit/rule-admission.test.mjs)。单测读取 [C66 八节点图及计划](../sampling/compilation/README.md)，用计划路由构造上游端口，独立提供三个目标。撤回 http 授权、变更 summary 绑定、将 point 的单位从 MPa 改为 Pa，分别定位到对应分支。

## 接口与边界

沿用基线请求路径和命令正文，未新增数据库、配置项或写入端点。下列控制路径相对 `/api/control/spaces/{space}`。

| 接口 | 核对条件及失败处理 |
| --- | --- |
| [实际点与写权预检](../point-impact/README.md) | 保存稿、计划指纹和预检必须一致。提交发布前按最新授权目标复核字段、绑定及重复写入。预检不创建测点 |
| `GET /point-rules/{graph}` | 正式版本与当前实例独立。运行授权依据控制服务的显式 actions 和兼容报告，图编辑权限不能替代激活授权 |
| `POST /sample-starts/admission/{PUBLISH或START}` | 只读检查，仅接受同阶段、同图、同修订、同指纹、无矛盾差异的 PUBLISHABLE 或 STARTABLE。通用图预留识别 UNBOUND_INPUT、POINT_PRODUCER_CONFLICT、DIRECT_SOURCE、STALE_DIRECTORY、DEPENDENCY_CYCLE 等资产拒绝码。当前通用图用样本返回，现有均温服务未签发通用准入 |
| `POST /point-rules/{graph}/commands` 和 `POST /runs/{operation}/commands` | 发布确认不得改变原实例和运行身份。启动必须获得实际运行身份。运维确认核对原运行、预期状态、目标版本及切点。控制修订只递增一次。旧均温版启动由控制端按原引用重新核验，避免改稿替换已发布的成员 |
| 对应命令路径后加 `/{requestId}` 的 GET | 未决时恢复查证身份，不恢复授权。请求不匹配、网关异常、查证失败或未决回执都不能解锁重发。标签页存储按管理路径、账户、空间及图或运行隔离，禁用存储或关闭标签页后须保留原请求 ID |

## 复跑

Windows、Java 17.0.19、Node 24.14.1、Chrome 159.0.8154.113。使用已缓存的 Maven 依赖，在仓库根目录执行。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci --no-audit --no-fund
npm.cmd test
npm.cmd run build
$env:ADMISSION_EVIDENCE = (New-Item -ItemType Directory -Force "$env:TEMP/m2-fe11-evidence").FullName
node node_modules/@playwright/test/cli.js test --workers=2
node node_modules/@playwright/test/cli.js test graph-temperature graph-pressure run-monitor --workers=1 --grep "发布|交接|激活权限|commands|controlScope"
Pop-Location
```

Maven 23 个模块、905 项测试通过，失败、错误、跳过均为 0。前端构建及 179 项单测通过。Chrome 全量 163 项通过。收紧拒绝回执并补充交接跨页断言后，单独复跑上述 8 项重点用例通过。

真实联调按[隔离工具准备](../local-integration/README.md)和[均温复跑命令](../point-lifecycle/README.md#复跑)执行 `point_workbench.py --case lifecycle`。使用仓库外独立目录和新输出路径。[浏览器脚本](../../workbench-ui/tests/acceptance/point-lifecycle.mjs)核对请求，[联调脚本](../../build-support/local-integration/point_lifecycle.py)独立读取分区及命令表。

## 依赖与交接

- #64 尚未关闭，表单与试算代码 `45d47df` 已在主线，浏览器覆盖同修订编辑和试算。#65、#74 已关闭，使用 `45a950c` 的目标、实际点及防环接口。#72 已关闭，使用 `f5bd433` 的编译产物。
- C70、C71、C48 尚无可对照的通用正式宿主联验结果。[现有测点准入](../../execution-plan/src/main/java/io/gewu/platform/plan/PointAdmission.java)依赖均温单快照，不能凭编译成功启动多分支图。待宿主接入后需实测写权预留、发布决定、上游未启动等待、资源恢复及未授权激活。未测通用图真实建点、多 Worker、外部 HTTP 交付及双模式部署代理。FE14、FE15、C50 交接时保留这一限制。
