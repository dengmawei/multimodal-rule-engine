# 虚拟点、影响路径和逐目标输出验收

2026-12-24 北京时间，覆盖 [FE09 #65](https://github.com/dengmawei/multimodal-rule-engine/issues/65) 与 [FE10 #74](https://github.com/dengmawei/multimodal-rule-engine/issues/74) 的 F3、F4。代码提交 `45a950c85d2df49af184a55a193602b0cb6ac930`，主线基线 `7e1ce94f48793a2d2fe48421d79f501749e24f94`。以下截图来自 Chrome 和本地模拟接口。真实持久化在单独的 MySQL 实例验证。

## F3 结果、写权和依赖预检

| 操作与独立预期 | 实测 |
| --- | --- |
| 将单泵结果按原时间依次输入 0.65、0.80、0.75、0.75、0.85。依据算子包的[时钟记录](../../operator-examples/result-output/verify/clock.csv)核对目标、事件时间、计划时间和字段 | [虚拟点 5 次](point-updates.png)，HTTP 每次 5、变化 4、[周期 2](period.png)。同值新样本仍更新点。周期计划 5 s 和 10 s 对应原时间 4 s 和 8 s |
| 撤销 HTTP 必填 note，恢复映射再改到重复目标 | [缺必填阻止发布](missing.png)，恢复后待预检，重复写入再次阻断。切换 HTTP 策略不改变虚拟点更新次数 |
| 百泵中排除直报对象、确认补建一个点，再撤销 | 复用 98、拟建 1、排除 1。恢复直报对象报冲突。撤销后提示缺点，无建点请求 |
| 在 pressure 草稿 R8 保存并重开 [P001.dp 建点意图](point-intent.png) | 目录 R9、绑定 R2 的选择保存在编辑元数据，未写入算子配置。目录变更至 R10 后要求重新核对 |
| 在 pressure R7 复核实际输入与冻结计划 | 不匹配时阻断。P001.inlet 触发 P001.dp，已绑定的反向值依赖形成[两条边的环](point-cycle.png)。移除反向边后通过，503 后显示未知并撤回旧结论 |
| MySQL 真实目录，P061.inlet 触发 P064.dp，再从 P064.dp 写回入口 | 预检返回实际环并识别直报占用。P064.outlet、P064.dp 独立分支通过。预览不改目录，取消不建点，同一修订并发预留只有一方成功，重试和绑定回读一致。直报争用被拒，只读角色隐藏路径和观测 |

## F4 失效与恢复

- 独立[均温样本](../pump-samples/v1/effects.csv)中常驻、首次、恢复订阅分别收到 5、1、5 次有效更新。恢复者补读位置 103 和 104，均为 35 ℃。浏览器以单点顺序编号展示该结果，plant-a 的 P103 / bp103de 绑定 R3，最后值 37 ℃。见[桌面](subscriptions-1440.png)和[窄屏](subscriptions-390.png)。
- 模拟位置从 5 跳至 7，上游 P101 / bp101de 过期。界面[撤回旧值并展示失效原因与缺口](expired-1440.png)，不推进确认。目录从 R9 变为 R10 时隐藏旧路径并显示未知。
- MySQL 的[独立压力样本](../../asset-service/maintenance/AssetModelProbe.java)使用不同恢复区间。P064.dp 从位置 2 后补至 5，补读 **3** 条，累计仍为 **5 / 1 / 5**。重放同一窗口不重复累计，旧代次被拒，过期原因能回读为 P061.inlet。两组补读数的差异来自恢复终点。
- [观测单测](../../asset-service/src/test/java/io/gewu/platform/asset/PointActivityTest.java)覆盖位置缺口、保留窗口不足及重放。首次起点只初始化。连续失效合并，同值新样本独立计数。窗口最多 1000 条事件、256 个订阅，不能用窗口外缺失记录推算全量。

## 接口与交接

| 接口 | 授权和失败边界 |
| --- | --- |
| `GET /api/workbench/spaces/{space}/output-targets` | 可见目标的 POINT 声明可带 [pointScope](../../config-examples/README.md#虚拟点的写入范围)，调整范围应同步推进绑定修订。无范围不能核准实际点 |
| `GET /api/workbench/spaces/{space}/graphs/{graph}/revisions/{revision}/point-inputs` | 按已保存图重新核权，返回计划指纹以及输入节点、端口、资产和业务点。前端逐个输出沿连接回溯，拒绝混用修订或不同分支的点 |
| `POST /api/control/spaces/{space}/assets/point-preflight` | 需要资产写权限。只读检查目录修订、扩展许可、来源和环，返回问题、影响边和回路。浏览器收到的通过结论不能充当正式写权 |
| `GET /api/control/spaces/{space}/assets/instances/{asset}/points/{point}/dependencies` | 返回来源和目录修订，按权限提供上下游、绑定修订及观测。无观测时不推断值或订阅次数 |

1. 第 5 批 FE10a 供 [FE11 #75](https://github.com/dengmawei/multimodal-rule-engine/issues/75) 使用。正式发布宿主需由已核权冻结计划独立组装实际点，调用 [PointProduction](../../asset-service/src/main/java/io/gewu/platform/asset/PointProduction.java) 的 `reserve`，再按发布决定调用 `decide`。同请求同文重试查证，结果未知时不能径自撤销。只有确认提交时才建点并绑定。取消只释放尚未决定的预留。
2. 第 6 批 C51 提供正式提交的失效事件、原因和实际上游点。第 7 批 C53 提供绑定修订、代次、窗口序列、连续位置和消费者确认区间。受信宿主调用 `observe`，资产侧复核来源、原因和进度。浏览器只读观测，缺口需由原消费者恢复。
3. 本轮覆盖 Vue、控制器和服务契约、Java 宿主入口及 MySQL 回读。正式发布编排和 Worker 事件接入仍由对应宿主完成。未验证线上多 Worker 恢复、真实 HTTP 发送、部署环境 Nacos、独立及混合代理端到端 F3/F4，也未在生产库执行升级。

## 升级与复跑

先停写并备份资产库，在授权副本按[目录维护步骤](../../asset-service/maintenance/README.md)补齐迁移。V006 后依次执行 [V007](../../asset-service/src/main/resources/db/migration/V007__point_production.sql) 和 [V008](../../asset-service/src/main/resources/db/migration/V008__point_activity.sql)。运行账号需对新表具备 SELECT、INSERT、UPDATE 权限。前者保存预留和决定，后者按点及来源修订保存最新观测。旧点无需回填。服务启动不执行 DDL。任何活动预留或绑定都会阻断旧格式回退。已有 Nacos 目标目录按需增加范围声明，默认目录为空。

Windows，Temurin 17.0.19、Node 24.14.1、Chrome 159.0.8154.113、MySQL Community 8.0.46 / InnoDB。分别在 `platform` 和 `platform/workbench-ui` 执行以下步骤。Maven 离线模式要求本地已缓存依赖。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp verify
```

按[隔离演练说明](../../asset-service/maintenance/verification.md#复跑)从本次控制服务制品提取依赖，配置本机 MYSQLD，分别运行 `rehearse.py --fresh` 和默认副本模式。两轮各启动独立回环实例，只用合成数据。共 8 个迁移、22 张 InnoDB 表。旧版基线 `7664da56f1246830e239f63b919f144f192426d2`，副本升级、重复升级、验证、回退、旧版编辑和再升级均通过。旧写冲突和含 3202 个点的超限回退被拒，最终核对 3 个空间。

```powershell
npm.cmd ci
npm.cmd run build
npm.cmd test
node tests/acceptance/output-contract.mjs 45a950c85d2df49af184a55a193602b0cb6ac930
$env:POINT_ACTIVITY_EVIDENCE = Join-Path $env:TEMP 'point-activity'
$env:PRESSURE_EVIDENCE = $env:POINT_ACTIVITY_EVIDENCE
$env:OUTPUT_EVIDENCE = Join-Path $env:TEMP 'point-output'
node node_modules/@playwright/test/cli.js test --workers=3
```

- Maven 23 个模块成功，905 项测试通过。前端构建通过，174 项单测和 161 项浏览器测试通过。重点复查 [建点与防环](../../workbench-ui/tests/browser/graph-pressure.spec.mjs)、[逐目标策略](../../workbench-ui/tests/browser/outputs.spec.mjs)、[影响与订阅](../../workbench-ui/tests/browser/assets.spec.mjs)。
- 首轮浏览器 160 项通过，建点用例超时。模拟读取为 FLOAT64，模拟规划却返回 DECIMAL:8:2，导致映射不可用。统一同一修订的模拟分析后单独复测并完整重跑。一次 MySQL 新库连接中断不计通过，上述结果来自重新执行并完成全部断言的轮次。
