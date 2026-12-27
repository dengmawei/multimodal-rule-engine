# [#174](https://github.com/dengmawei/multimodal-rule-engine/issues/174) 受管版本交接与运行诊断联验

2026-12-27 北京时间。**控制库实测、受控浏览器和 FE20 受控宿主通过，真实代理两次 502，待 C103 联调签收。** [前次交付](../release/README.md)的 FE17、C87 基线与发布、启动验证继续保留。

## 版本和范围

仓库 `dengmawei/multimodal-rule-engine`，分支 `dengmawei/m3-fe26-release-transfer`。接续时工作区干净，HEAD 与远端同为 `fdb7f501623f083854a64c76a64c209e00da0bdf`。核实远端后顺序合入，两次实际树均与预合树一致。

| 依赖 | 远端提交 | 本分支合入 | 树 |
| --- | --- | --- | --- |
| C102 #173 | d6cc30f949c579a44852ace3756bc4175aee08f6 | c7eb8d9b7c65820f16a4e2845383c01834659913 | 38dbb23b5c560eb3103de3ffff24dd688302869c |
| FE20 #148 | e3d98282830fc221c3709734e45b063c344967a1 | 896fd02dd40afab417790cb167421e9cd37cfb53 | 97ae361d8f05b80304fc33b748f8c65ca11ef847 |

工作台代码与联验夹具 `0ce93248763797c3fe3f015350749f776a152d4f`。在工作台执行 `git log -1 --format=%H -- tests/review/managed` 取证据提交。主线集成提交待协调端登记。仅改运行页、命令保护和工作台测试。未新增服务接口、生产配置或凭据。

## 验证方式

1. 按[控制协议](../../../../control-service/ManagedRunLifecycle.md)复用 C102 测试宿主。[Java 夹具](../../acceptance/managed/ManagedProjection.java)调用实际 execute、lookup，经原 Mapper、事务和 V046 在一次性 MySQL 8.0.46 中落库。主体、预案、证据来源、切点和恢复资料受控。新连接池重查决定，独立读当前 State。只导出[14 份白名单投影](../../fixtures/managed-transfer.json)，不导出许可、固定会话、检查点或恢复材料。
2. Chrome 经 Nginx 使用 dist 和固定响应。[适配夹具](../../fixtures/managed-run.mjs)把投影放到原运行摘要的可选字段 managedTransfer。分段曲线、机组、时刻及旧信封的运行级代次仅承载导航，不作为受管权属或真实进度证据。刷新只 GET 观测，原命令 lookup 已在 Java 侧完成。C102 没有对外 HTTP。本次未把夹具协议登记成生产 API。
3. 在同一构建上单独复跑 [FE20 宿主](../stage-observation/README.md)。真实 Nginx、Tomcat、Spring MVC 和授权服务调用，使用临时身份、受控登记和取样器。[请求、角色与配置摘要](stage-checks.json)中的取样 POST 仅属于该宿主，与受管运行无关。

## 预期与结果

| 核对项 | 预期 | 实测 |
| --- | --- | --- |
| 运行往返 | 保留 FE20 时间点、焦点和原运行 | 峰值 04:00:16、320 条，进入交接定位后返回链接，URL 和选点不变，回总览聚焦原行。换版后旧入口失效，重入 v2 |
| 启动与接管 | 对齐 [C102 原件](../../../../control-service/src/test/scenarios/run-transfer/run-transfer.txt)，只换指定分区 | v1 修订 1 两分区。MOVE 后 [report/p0](managed-move.png) worker2 代次 2，p1 worker1 代次 1 原登记未变，共 16 键。A1、W1、交付未结定位到 p0。原件中的 attempt1 未在投影提供，不能跳到猜测的尝试 |
| 未知与拒绝 | 未命中、丢响应不判成功，原主体查原命令，拒绝不重发 | 执行前 lookup 为空，提交后遮去决定模拟丢响应。重连后其他主体查询被拒，原主体取回原决定。页面收到无关 stale 时仍未知，原 move 返回才确认。授权变化、旧修订、原计算批待查、告警、窗口和前驱未结均为确定拒绝 |
| 日历 | 显示当版约束与申请冲突 | line V3、Asia/Shanghai、生产日和班次，申请自然日时[冲突定位 meter](managed-calendar.png)。另读 [UTC 原件](../../../../control-service/src/test/scenarios/run-transfer/report-transfer.txt)校验 28800000 拒绝、86400000 换版四分区，本轮未重跑该独立场景 |
| 换版、回退与中断 | 回退前一计划使用新版本，原点与实时头分列，不复用旧权 | v2 两并一代次 3，v3 恢复前一指纹，一拆二代次 4，两分区原点提交 0、in 位置 10。重查 v1 修订 1 的拒绝未覆盖 v3 修订 4。撤权修订 5 保留登记并提示中断。旧固定用例的 54/38 不用于这里 |
| 权限与异常 | 受管标识损坏不能降级到旧命令，失权撤下内容 | 错范围、版本、修订、分区或目标拒收。空投影即使携带 STOP、PAUSE 也无命令。403 撤下详情。390 像素宽回退页无横向溢出。[受控代理](proxy.txt)仅见 GET |
| FE20 服务切片 | 精确回读、失权清空、过期不返回样本 | 17 点两页，未登录、缺运行、越界、窗歧义和错时刻依次 401/404/400/409/404。原尝试 B-1 仍为 UNKNOWN，发送次数 1。15135 ms 后 EXPIRED 无样本，撤权后原窗和列表 403 |
| 真实控制服务 | 无凭据 GET 需明确 401 或 403 | 19:31:54、19:37:10 两次 127.0.0.1:18084 连接拒绝 10061，均返回 502，脚本退出 1。[失败原文](proxy.txt)与前次 502 一并保留，未验证真实鉴权或受管 HTTP |

[构建与测试摘录](checks.txt)包含控制服务 15、包服务 7、工作台单测 264、相关 Chrome 27 项。Nginx 固定响应再跑其中 3 项受管交接，全部通过。未跑全量 Maven verify 或全部浏览器套件。Vite 提示入口 583.36 kB 超过 500 kB，受控宿主编译有弃用提示，Tomcat 退出时有 HttpClient 线程及模块泄漏检测告警。

## 给 C103 的接线和复测要求

- 宿主按空间、规则、运行、原请求、原主体核权，保持原命令完整身份。提供受权的当前运行读取、独立预案、确认执行和原命令查证能力。分别返回当前状态和历史决定，区分拒绝、未知和无权，禁止用最新成功覆盖未知。FE20 提供同运行的版本、修订、分区、代次和精确观测位置。
- 授权、目标固定会话、计划指纹、成员和资源预算、准入依据、确认修订与边界、切点、预留、检查点和恢复证明均由可信宿主核验。浏览器只表达操作意图，不能提交证明。发布与启动独立。缺少候选、偏好、兼容与日历差异、明确操作许可时保持只读，禁止复用点规则命令。
- 补受权的实时提交头、原告警和窗口定位、交付独立写权与目标、绑定修订、效果及原尝试身份。origin 只表示接管时状态。需真实环境复测并发换权、旧写者隔离、断连重查、跨版本旧责任、撤权、回退进度及页面返回，登记部署配置与主线版本后再签收。

## 复跑

Windows，JDK 17，Maven 3.9.10，Python 3.11.9，Node 24.14.1，npm 11.11.0，Vue 3.5.46，Vite 8.3.8，Playwright 1.65.1，Chrome 159.0.8154.113，Nginx 1.31.10。V046 与代理脚本 Git blob 分别为 `1f6eb0ac`、`a9600c4b`。在 platform/workbench-ui，按锁文件准备依赖和本机 Chrome、离线 Maven 缓存。设置 MYSQLD 为 MySQL 8.0 的 mysqld.exe 路径，NGINX 为 nginx.exe 路径。代理端口与临时目录按轮次变化。

```powershell
mvn.cmd -o -B -ntp -f ../pom.xml -pl control-service -am test '-Dtest=ManagedRunLifecycleTest,StageObservationControllerTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn.cmd -o -B -ntp -f ../pom.xml -pl package-service -am test '-Dtest=RunReferenceAuthorizationTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 tests/acceptance/managed/project.py
git diff --exit-code -- tests/fixtures/managed-transfer.json
npm.cmd run build
node --test --test-concurrency=2 tests/unit/*.test.mjs
node node_modules/@playwright/test/cli.js test graph-temperature.spec.mjs graph-pressure.spec.mjs run-monitor.spec.mjs transfer-archive.spec.mjs window-evidence.spec.mjs --workers=1 --grep '候选|发布|启动|归档|交接|接续|激活|controlScope|commands|授权拒绝|原版本|运行换版|失权|managed-|backlog-|原窗|同窗'
node tests/acceptance/release-proxy.mjs $env:NGINX --managed
powershell -NoProfile -ExecutionPolicy Bypass -File tests/acceptance/stages/run.ps1 $env:NGINX node_modules/stage-final
node tests/acceptance/release-proxy.mjs $env:NGINX 18084
```
