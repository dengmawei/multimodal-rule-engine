# 运行分段诊断与控制服务联验 · [#148](https://github.com/dengmawei/multimodal-rule-engine/issues/148)

2026-12-27 北京时间。**受控宿主联验通过，生产签收待 C103。** [前一轮固定响应](../backlog/README.md)保留原状。开发依赖 FE17、C73 的版本及原容量限制沿用该记录。

## 同候选范围

仓库 `dengmawei/multimodal-rule-engine`，工作区 `m3-fe20-run-diagnosis`，分支 `dengmawei/m3-fe20-run-diagnosis`。复用前工作树干净，HEAD 和远端分支均为 `984b34cd64e7578d2f5846cba7f850de78c71d19`。核实 [C100](../../../../docs/stage-observation/README.md) 远端 `057844ca46b06cd4f6e06b0a649ff0749e91d43f`。合入提交 `b402f99ab9a67664c330439186f3aed8d557f98b` 的树与预合结果均为 `718c2be268326b62b277b6879fc134b924657d7a`。

工作台与夹具提交 `cbe585e4415dc161b87f978d4387ae78bc1c0a5a`。在工作台目录执行 `git log -1 --format=%H -- tests/review/stage-observation` 回读证据提交。合入后仅改工作台与联验材料。未改服务接口、权限配置、依赖或主线。集成提交待协调端登记。

- 运行总览的“查询分段进度”按运行 ID 请求，或用“定位最近异常”读取 alerts。原 runs 摘要不枚举新宿主登记。新入口显式读取 progress，最多 8 页各 16 点，截断时提示，按版本、节点、对象、分支、来源、分区、代次分组。缺测留空。旧摘要曲线和历史回放继续独立使用，不向新入口填充固定响应。
- 定位节点固定原事件、分支、修订和毫秒时刻，回读依据、状态、提交和原尝试。切点、失权、离开时释放受限内容，运行轮询更新时复核原窗权限。快照需重新查询才能更新。仅末点提供限时取样，唯一性由控制服务裁决。阶段页没有冻结计划指纹，因此此处不提供转试算，旧版试算仍保留。
- 从旧窗口入口进入时，同窗冲突只追加原时刻，仍有歧义则停止展示。原尝试查证仅 GET，查证后不覆盖原窗。

## 实测边界

[版本和请求](checks.json)记录 Chrome 159.0.8154.113、Node 24.14.1、Nginx 1.31.10 二进制及运行配置、dist 入口和锁文件摘要。Windows 11、JDK 17.0.19、Maven 3.9.10、npm 11.11.0、Vue 3.5.46、Vite 8.3.8、Playwright 1.65.1、Tomcat 11.0.27。代理端口和临时目录按轮次生成，配置摘要随之变化。

**实际执行**　[联验脚本](../../acceptance/stages/proxy.mjs)用本机 Nginx 提供生产构建，Chrome 1440 × 1000 经回环 HTTP 登录并调用原接口，未拦截浏览器响应。嵌入 Tomcat 和 Spring MVC 装配原 StageObservationController、PointRunObservationController、StageObservations、DiagnosticCapture 和 SampleResultPolicy。operator-access 走 InstallationController。控制服务通过 HttpRunPreparationAuthority 的 HTTP 调用进入独立的 RunReferenceController 和 RunReferenceService。窗口使用真实单调时钟。[代理日志](proxy.txt)保留方法、路径、状态和上游状态，查询参数见 checks.json。日志未收集授权头。

**受控输入**　[StageHost.java](../../acceptance/stages/StageHost.java)直接装配上述服务切片，按 C76 v2 原件构造 17 条登记、只读原窗和回执档案及固定位置 42 取样器。设备、队列、投影、备份、回执和时间均为演练数据。TestIdentityRealm 使用临时会话，同主体分三套授权实例。开始授予 READ、RUN_VIEW、SAMPLE_RESULT_READ，随后切换控制服务授权目标，依次撤下样本权限和运行权限。入口 operator-access 保持原实例。字段授权为 entityKey、eventTime、payload.temperature、payload.mean。未启用整套 Spring Boot、Nacos、生产存储、真实慢端或线上身份变更。

| 检查 | 预期 | 代理及浏览器结果 |
| --- | --- | --- |
| 分页和六段 | 保留业务等待，独立展示来源、计算、动作、投影、目标、备份 | [第 1、16、17 点](points.json)从两页实测响应抽取。after 从 0 到 16，末游标 17。12 秒[业务等待](waiting.png)，来源 54 条最老 200 ms，计算 0。到期 0，仍有未到期动作。 |
| 未提交 | 提交和交付分开，空目标不补零 | [13 秒计算峰值](compute.png)为 6,446 条，最老 1,340 ms，明确 NOT_COMMITTED，无原尝试。切点撤下原窗。 |
| 已提交但外发未知 | 回执未知属于在途，计算头与各位置单列 | [13.5 秒目标](target.png)计算 0、头 42，投影 41、检查点 40、交付扫描 41。动作 2 项中到期 1。A 未结 0，B 已确认 4,510、未结 490，含待发送 489 和在途未知 1，最老 3,500 ms。备份重试 5 条，最老 50 ms。 |
| 查证与返回 | 只查原尝试一次，原始证据不变 | [原窗和确认](confirmed.png)固定修订 8、run-1、window、t5，值 28 ℃。B-1 在第 14 秒确认，发送 1 次。复读 13.5 秒仍 UNKNOWN。历史等待点可返回分段页，无取样入口。 |
| 时限 | 浏览器和服务端都清除，重复位置不计新样本 | [浏览器 15 秒后](expired.png)由 1 条归零，主动停止回 STOPPED。另开窗口不发送 stop，等待与回读共 15,139 ms，原窗口返回 EXPIRED、sample 为空。 |
| 撤权 | 清除样本及原窗，概况和受限读取分别鉴权 | 取样返回 REVOKED 且无样本，28 ℃ 和面板撤下。原窗 403，progress 仍 200，重查原窗仍拒绝。再撤运行权限，[摘要](denied.png)和进度均 403。 |
| 错误 | 拒绝越界、缺失、冲突、匿名 | 匿名 401，limit=17 返回 400，运行缺失和错误时刻 404，同窗不带时刻 409。Chrome 页面异常 0。静态 favicon.ico 404 单列。 |

[测试输出摘录](results.txt)包含控制服务定向 16 项、授权 7 项、工作台全量单测 254 项、类型检查和生产构建。固定响应 Chrome 回归运行、首页、原窗口 50 项通过，另增同窗 409 消歧及二次拒绝 1 项通过。覆盖旧修订、返回、迟到、权限和窄屏。单测还直接读取 C100 [跨模块原件](../../../../docs/stage-observation/stage-progress.json)，其绑定与本次宿主不同。固定测试和受控代理分别计数。

## 复跑

从 platform 目录执行。需本机 Chrome、可用的 Nginx 可执行文件、本地 Maven 与 npm 缓存。将环境变量 `NGINX_EXE` 设为该可执行文件的绝对路径，TEMP 使用 C 盘可写临时目录。各步成功后继续。

~~~powershell
mvn.cmd -o -B -ntp -pl control-service -am test '-Dtest=StageObservationControllerTest,StageProgressTest,DiagnosticCaptureTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -pl package-service -am test '-Dtest=RunReferenceAuthorizationTest' '-Dsurefire.failIfNoSpecifiedTests=false'
Set-Location workbench-ui
npm.cmd ci --offline --no-audit --no-fund
npm.cmd test
npm.cmd run build
npm.cmd run test:browser -- run-monitor.spec.mjs home.spec.mjs window-evidence.spec.mjs
$out = Join-Path $env:TEMP ("stage-evidence-" + [guid]::NewGuid())
powershell -NoProfile -ExecutionPolicy Bypass -File tests/acceptance/stages/run.ps1 $env:NGINX_EXE $out
~~~

首轮 Nginx 尚未监听，首次请求 ECONNREFUSED，该轮未通过。增加静态首页就绪检查后保留所有业务断言，最终脚本退出码 0。Vite 提示部分包超过 500 kB，javac 提示弃用 API，Tomcat 关闭时提示 HttpClient 工作线程仍活动、Java 模块未开放部分泄漏检测，宿主进程已退出。Git 提示共享 packed-refs.lock 已存在，未清理共享锁，提交按父链和远端回读核实。

C103 尚缺。需同候选接入正式登记、冻结成员和固定 Worker、授权变化、真实慢目标与计算积压，核对来源、投影追平、备份、原日志和查证，复测旧修订、到期、撤权和多实例切换。当前未跑生产负载、全仓构建或主线回归。保留议题与工作区，等待集成和签收。
