# 电量、周期与差额核对 · [#158](https://github.com/dengmawei/multimodal-rule-engine/issues/158)

2026-12-27 北京时间，第 3 批独立验证。进入「规则编排 → 电量核对」。样本试算只在面板内选主路径、周期、计量点、交班依据、截止或功率有效期。已发布资源按当前账户选择资产位置、日历及范围精确版本，预览周期和计量覆盖。两个入口不互相填数。关闭返回原画布，不改图、不生成正式试算凭据、不发布。

## 基线与消费版本

- 仓库 dengmawei/multimodal-rule-engine，工作区 m3-fe23-energy-review，分支 `dengmawei/m3-fe23-energy-review`。启动干净，首次 ls-remote 连接重置，重试确认远端 main、origin/main、HEAD 均为 `fea59ddb1da4c3a4efe5d4c1932c99a5e7363b80`，无同名远端分支。开发中复查 main 至 `6935e43a1fd218d17ebaa4383daaf91deff8dfca`，新增 #200～#202，无工作台差异，保留启动基线。
- 代码及测试 `8532115d4fd9908684af886c62c946a8d52aed1d`。提交时出现共享 packed-refs.lock 提示，未处理共享锁，已核对分支、HEAD、父提交及工作区。证据提交从仓库根执行 `git log -1 --format=%H -- platform/workbench-ui/docs/energy-review`。本任务尚无集成提交，由协调端在同候选联验后补录。
- GitHub CLI 读回本议题。下列交付均以 git merge-base --is-ancestor 对启动基线核对通过。

| 前置与交付 | 合入版本 | 使用证据 |
| --- | --- | --- |
| FE17 #139 · 6d5f2ee | 23372c6 | [画布入口](../../src/components/GraphWorkspace.vue)沿用空间、图 ID、修订与节点定位，复用只读会话和 readFailure，回归 [工作台](../../tests/browser/workspace.spec.mjs) |
| C75 #137 · 1a705ee | c752185 | [v1 向量](../../../contract-json/src/test/resources/metering-calendar/v1) 的 calendar-v3、calendar-v4 和 scope 经 readResource 原版校验，使用绝对毫秒和版本字符串 |
| FE18 #146 · 5f8a313 | ea12e8f | [资源面板](../../src/graph/energy/PublishedCoverage.vue)使用 AssetApi、meteringResources、checkTotal 和同一时区工具。目标对象独立选择，检查包含、重叠、未穷尽、方向、单位和有效期 |
| C88 #154 · 35e3aba | e6b45cb | [单测](../../tests/unit/energy-review.test.mjs)逐笔比对 [P101 区间](../../../operator-examples/measurement-change/verify/raw-intervals.csv) 的起止和用量。另按[泵样本 v2](../../../docs/pump-samples/v2)四种 shifts CSV 核实接管、端点、差额、班报和直接日报。未执行线上算子 |

## 固定输入与 Chrome 固定响应

[输入和算法](../../src/graph/energy/energy-sample.js)仅支持列明的合成场景，三班样本为零点日切，与真实资源预览的 08:00 日切分开。表底按来源已处理倍率读取。样本中每个班次的缺口引用整段，整段只进入核对一次。日报直接遍历原始区间。试算的计量状态、定稿阶段和未发送回执分列。

| 操作及预期 | 实际结果 |
| --- | --- |
| 缺交班表底，点击任一受影响班次，20 只出现一笔 | [同一原段](unallocated.png) 07:50 至 08:10，1000 → 1020。两班各 470/480 分钟，完整量为空，80 + 100 + 60 = 240，另有未分配 20，直接日报完整 260。延至 08:15 仍不能均分 |
| 08:06 接管，08:05 原定稿不变 | [一班 80](late.png)，二班 114，三班 60，254 + 截止后确认 6 = 260。另选 08:15，假设上游仍接纳，86 + 114 + 60。08:04 接管、08:06 计算也得到完整三班 |
| 换表缺终值不能填零 | [换表](replacement.png) 旧表 1000，新表 20，全天 1420/1440 分钟，已确认 240，完整量为空，20 分钟未知，无可加的未分配电量 |
| 总表与两支路不能相加 | [预览阻断](blocked.png) 260 + 160 + 90 = 510，隐藏结果表。单选两支路 250，未覆盖 C，不推算全车间用量 |
| 半小时选择表计或积分，两路不补差 | 正常分别 27.5 kWh。有效期改为 10 分钟，[窄屏](mobile.png)积分 25/30 分钟，仅确认 25，完整量为空，切换表计仍为 27.5 |
| 只读、返回和失败处理 | energy 修订 8 的 shift 节点保持选中，无写入。修订 7 不借用 8。错版、404 缺版、403 撤权分别停止预览，撤权清除位置与正文 |
| 三种视图 | 独立验证 17 日夜班跨午夜、18 日白班 13 小时和夜班 11 小时、19 日未排班。生产日从 08:00 起，自然日从零点起，检修不扣时长。首个自然日缺前段及范围提前 1 ms 失效分别阻断 |

构建通过，保留主包 537.77 kB 超过 500 kB 的 Vite 警告。全量单测 254/254，无跳过。Chrome 固定响应回归 40/40，含[电量](../../tests/browser/energy-review.spec.mjs) 4、画布温度 14、计量资源 9、工作台 11 和调试工作台 2。首次电量专项 2/4，周期精确标签定位和资产位置等待超时。改用组合框角色定位，修正目录夹具缺模板，专项重跑 4/4，再执行以上组合。桌面试算 1366 × 1000，窄屏 390 × 844。

## 真实资产接口与代理

[隔离启动脚本](../../tests/acceptance/metering_proxy.py)调用原有 [C80 场景](../../../control-service/src/test/scenarios/metering-http/README.md) 的 --serve，再由[浏览器脚本](../../tests/acceptance/energy_proxy.mjs)打开 dist。包服务、控制服务、两层 Nginx、回环 OpenFeign 及独占 MySQL 8.0.46/InnoDB。包、控制、工作台、资产库分别 20/45/7/10 个迁移，25/75/15/26 张表，跨库拒绝 24 次。没有修改部署配置。

1. 首轮资产断言完成，但整轮代理审计报 proxy status changed，未计通过。画布附带的图目录请求被页面 Nginx 本地拒绝，缺少上游状态。修复隔离脚本，使该请求也经过场景网关，保留逐条状态一致断言。
2. 第二轮[浏览器回读](checks.json)与[资产代理日志](proxy.txt)吻合。测试准备账户发布两项，POST 均 200。只读浏览器 8 次 GET 返回 200，无写入。设备 A 继承 lineA 的 line/3，显示夜班 720 分钟及检修。选择 line/4 后定位 18 日，验证 780/660 分钟。workshop/1 的 M11 和 M12 覆盖 A、B，追加 M01 后[拒绝混加](coverage.png)。再按 line/3 回读旧版成功。无权账户另一次 GET 403，无资产位置。
3. 隔离场景未部署图服务。两次 graph-directory 实际均为 404/404。真实验证仅覆盖画布入口下的资产链路，未验证真实图目录、规则权限、节点返回和旧图修订。图定位与撤权清屏按上节固定响应记账。

## 环境与复跑

Windows，Temurin 17.0.19、Maven 3.9.10、Python 3.11.9、Nginx 1.31.10、Node 24.14.1、npm 11.11.0、Vue 3.5.46、Vite 8.3.8、Playwright 1.65.1、Chrome 159.0.8154.113。package-lock.json Git 对象 `a5da520d00e3ee8d5e021271904f5ea4c9d24ed8`，verify.py 对象 `06cdb388da4dc352d511b79d66671941efe5c0a4`。生产包 index.html SHA-256 为 `76FA6C1D2BB2358B310586EC53153C695F396F33F36D1D4A916883F91085D3F0`，EnergyReview-7_oGoFMI.js 为 `D99B1A4303A8B6B108A0DDD269CC82CC7EA84EB3DC1308035DB4F060E369DD9B`。

从 platform 运行。MYSQLD 和 NGINX 分别指向本机二进制，输出目录选新路径。Maven 仅打包隔离服务，未执行全量 verify。

```powershell
$env:MAVEN_OPTS='-XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:PYTHONUTF8='1'
$env:PYTHONDONTWRITEBYTECODE='1'
mvn.cmd -o -B -ntp -pl control-service,package-service -am package -DskipTests
python -m pip install -r build-support/local-integration/requirements.txt --target asset-service/target/pydeps
$env:PYTHONPATH=(Resolve-Path asset-service/target/pydeps).Path
Set-Location workbench-ui
npm.cmd ci --no-audit --no-fund
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- energy-review.spec.mjs metering.spec.mjs workspace.spec.mjs graph-temperature.spec.mjs --output=playwright-report/energy-regression
python -u tests/acceptance/metering_proxy.py --energy --mysql $env:MYSQLD --nginx $env:NGINX --output playwright-report/energy-proxy
```

## 第 5 批仍需同候选联验

FE19 #147、C94 #163、C95 #164、C101 #172 在本次核对时仍开放，基线没有上述正式接线。保留 #158。由 FE19 和 C101 提供真实端口、时间表单与计划预览后，按原图修订、节点、主路径和精确资源版本冻结输入。用 C88、C94、C95 的实际区间、覆盖、班报定稿和差额替代试算证据，重跑同一对照表及重放、截止后不改写、真实拒绝、错版、返回定位和旧修订。尚未验证持久化结果、交付回执、Nacos 发现、主线集成回归及 C104 联验。
