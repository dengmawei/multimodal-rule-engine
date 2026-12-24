# 发布准入与执行查证联验

2026-12-24 北京时间，[#75](https://github.com/dengmawei/multimodal-rule-engine/issues/75) 的 F3、F5。合入基线 `e5ec8d3`，[测试和本轮证据 f7947bc](https://github.com/dengmawei/multimodal-rule-engine/commit/f7947bcb9a7202833df63a59d5052877091188b7)。复用[原有发布面板和控制协议](../rule-admission/README.md)。服务和代理静态页来自 `9842a69` 的本地构建。两轮均走独立 Nginx，数据库和身份互相隔离。未改变业务配置默认值。

## 压差依赖与写权

[浏览器实测](points.json)由同源请求调用 `POST /api/control/spaces/{space}/assets/point-preflight`，用发布页面的 checkReport 检查返回的实际写点、修订和依赖。pressure 图 R8、目录 9，写入 P101.dp。

| 预检输入 | 结果 |
| --- | --- |
| P101.unbound | UNBOUND_INPUT，阻断 |
| P101.direct，未引用前次发布 | POINT_PRODUCER_CONFLICT，阻断 |
| P101.direct，previousRequest=publish | 依赖查询为 BOUND，activity 为空。预检问题列表为空，无须先有读数 |
| P101.extra 触发边与预留状态边组成环 | DEPENDENCY_CYCLE，阻断 |
| 过期目录 | STALE_DIRECTORY，阻断 |

[影响与订阅截图](assets.png)展示资产详情。上述判断取自接口原文。[两个 Worker](workers.json)独立进程执行冻结压差计划，P101 提交 0.70 和 0.65 MPa，旧代次未提交。沿用[测试宿主手动调度](../point-dependencies/joint.md)，没有将预检无问题当作成功发布。

## 均温发布与激活

1. [检查](create.json)对应同一份 G1 草稿 R1 和计划指纹。0 秒有效期不合法，90 秒越权，15 秒通过。发布和启动分别为 PUBLISHABLE、STARTABLE。
2. 对 `/api/control/spaces/{space}/point-rules/{graph}/commands` 分别发出两条[独立命令](publish.json)。发布确认后 IDLE，运行列表为空。[改草稿到 R2 并新增 P103](versions.png)后才确认启动。测试丢弃服务已经成功的启动响应。[待核实](start-unknown.png)时浏览器 GET 原 requestId，回执逐字段一致。[实例](running.png)仍使用 V3、R1 和原成员。页面每条命令仅提交一次。探针另发同文重放，结果相同，同 ID 改内容返回 409。
3. [进度与命令核账](progress.json)显示首个 Kafka 输入前实例 RUNNING，计算 WAITING，P101、P102 均缺首值，帧与交付均为空。只读身份携带真实运行、版本、控制修订和代次，向 `/runs/{operation}/commands` 提交 ACTIVATE，返回 403 FORBIDDEN。复读运行身份不变，数据库无该请求。
4. 暂停、恢复、停止各确认一次。MySQL 合计五条确认命令，只有一次启动。三个提交帧的代次为 1、1、2，均温分别输出 25 和 30 ℃。撤回运行包授权后自动暂停，第 4 条输入未提交。停止释放运行持有的引用，发布引用仍有效。

## 复跑与限制

按[本地环境](../local-integration/README.md)准备独占资源和依赖。Windows 11、Chrome 159、Node 24、Java 17、Python 3.11、MySQL 8.0.46、Kafka 4.1.2、Nacos 2.5.2。完成[基线构建](README.md#复跑)后在 platform 执行，变量指向本机授权的工具路径。

~~~powershell
$services=@('--kafka',$env:GEWU_JOURNAL_KAFKA_LIBS,'--mysql',$mysql,'--nacos',$nacos,'--nginx',$nginx)
python -X utf8 -B build-support/local-integration/point_dependencies.py @services --output (Join-Path $env:TEMP ([guid]::NewGuid().ToString()))
python -X utf8 -B build-support/local-integration/point_workbench.py --case lifecycle --planning-budget-millis 60000 --redis $redis --minio $minio @services --output (Join-Path $env:TEMP ([guid]::NewGuid().ToString()))
Push-Location workbench-ui
node --test --test-concurrency=2 tests/unit/*.test.mjs
node node_modules/@playwright/test/cli.js test --workers=1 graph-pressure.spec.mjs graph-temperature.spec.mjs run-monitor.spec.mjs home.spec.mjs
Pop-Location
~~~

首次均温保存返回 503 GRAPH_ANALYSIS_UNAVAILABLE，未计通过。新环境单独将规划预算设为 60000 毫秒，完整流程 PASS lifecycle。该参数仅适用于本地 lifecycle 脚本，省略时沿用原配置。未证明默认预算下的性能。前端 203 项单测通过，合入 #107 后上述 55 项 Chrome 用例通过。

[#64](https://github.com/dengmawei/multimodal-rule-engine/issues/64)、#65、#74 已关闭。上游已绑未启动、未就绪后手动重试、未决后 202 与 403 仍按原 ID 查证，使用[压差页面请求样本](../../workbench-ui/tests/browser/graph-pressure.spec.mjs)。真实压差预检、均温等待首值分别核对。通用压差图的正式跨规则启动与激活留给 [#104](https://github.com/dengmawei/multimodal-rule-engine/issues/104) 和 C50 联验，外部交付和双模式部署另验。
