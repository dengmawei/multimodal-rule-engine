# 双模式前端复核与交接

2026-12-26 · [FE16 #46](https://github.com/dengmawei/multimodal-rule-engine/issues/46) → [C58 #125](https://github.com/dengmawei/multimodal-rule-engine/issues/125)

**独立文件和混合只读 API 各六条路径，在下表所列范围内通过。** 复用 [C56 #123](README.md) 的 8 个实机部署、1914 条 Nginx 请求及原始浏览器记录。本次复核归档、重建前端并补跑交互回归，未重新启动八套服务。F1/F2、F5/F6 各自共享部署，按轮次去重。两种模式物理来源不同，授权空间可同名。

- 产品候选 [af0e2e9](https://github.com/dengmawei/multimodal-rule-engine/commit/af0e2e9ca185725f8d5ba2c193539caea2b74172)，取证工具 [5c6f63c](https://github.com/dengmawei/multimodal-rule-engine/commit/5c6f63cff89ad35c5b880177815ebcf56f5618af)，复核基线 [de3642a](https://github.com/dengmawei/multimodal-rule-engine/commit/de3642a216c23aa7ba9e91764286ef467203868a)。期间服务生产源码、UI 源码、公共资源和前端锁文件无差异。字段算子新增依赖仅用于测试。
- [实机索引](index.json)按格记录对象、修订、UTC 时段、主录像、输入与结果摘要。[前端索引](frontend.json)固定原索引、播放记录及各格 record.json 的 SHA-256，给出代理行号、失败和复查文件。受控目录为 `review-123-7cb8/archive/<模式>/F<n>/`。其中 permission.json、version.json、expected.json、browserResult.json、controlResult.json 分别定位授权、部署、预期和两侧实测。证据引用按模式和路径查找，不能跨轮借用命令或收据。
- API v1，目录快照 7，流 R1。百泵本地解析 R1、混合 R2，均温 R3。使用 Windows 11 回环、Chrome 159.0.8154.113、Nginx 1.31.10、Java 17、MySQL 8.0.46、Nacos、Kafka 4.1.2。各链的数据库版本、来源实例与权限以 round.json 和 directory.json 为准。没有冻结生产 Nacos 配置版本。

## 逐格复核

表中的链接指向实机代理文件，行号从 1 起。程序按日志原有顺序匹配方法、空间、对象、状态和上游状态。混合百泵第 357 行附近墙钟回拨，保留原行序，并按草稿修订与回读判定因果，不据此计算延迟。

| 路径 | 独立轮次及代理 | 混合轮次及代理 | 前置、预期与实测 |
| --- | --- | --- | --- |
| F1 接入与资产 | [30dd63b487d4](local/batch/proxy.log#L7) | [0b2b096a40df](hybrid/batch/proxy.log#L13) | 文件断页或对端两次 503 后重取三页，登记只读 403、授权 200。初始 98 台，P061 缺出口，P062 直报。两次保存之间补绑 D061.outlet，预期与实际均为 99 台、198 点，逐点一致。 |
| F2 模板与画布 | [30dd63b487d4](local/batch/proxy.log#L366) | [0b2b096a40df](hybrid/batch/proxy.log#L376) | 草稿 R2 拆分为 60/39，消费分母 60/40。旧修订 409，第二组写入拒绝 403 后查无回执 404，再授权创建并按原身份回读 200。均温图错接阻断，四个包、三条连线和有效计划另核。 |
| F3 结果与发布 | [e75ea83ef1f4](local/transfer/proxy.log#L129) | [73ef17f54f6f](hybrid/transfer/proxy.log#L142) | 包引用撤销，HTTP 200 内为 REJECTED，未取得写权。激活丢响应后两次查原请求，再显式重放，只有一个控制决定。运行版/代次 V3/1 → V4/2 → V3/6，逆向下一位置 5。旧责任结清前回退受阻。A 收到 25、30、35 ℃，B 收到 35 ℃。 |
| F4 测点与订阅 | [bb2e5a0bcc4f](local/subscriptions/proxy.log#L20) | [26bd463d6ecb](hybrid/subscriptions/proxy.log#L32) | P101.dp 绑定 R7，详情 200 → 403 → 200，受限查看无活动。双 Worker 接管后旧代次拒写，新事件与位置 2、代次 2、0.65 MPa 对应。受控订阅计数 2/1/2。 |
| F5 运行与诊断 | [27ac9ae5dad7](local/diagnosis/proxy.log#L117) | [c4087195b538](hybrid/diagnosis/proxy.log#L126) | 缺员位置 2，补齐至 3。交付查询依次 200、404、400、403、200，目标 A 按原尝试确认，接收端一次实效。事件时间回退拒绝，位置仍为 3。 |
| F6 首页与跨页 | [27ac9ae5dad7](local/diagnosis/proxy.log#L108) | [c4087195b538](hybrid/diagnosis/proxy.log#L118) | 运行列表 401、403 后授权 200。分别从缺员和回执进入，返回原节点、事件、筛选与焦点。最新 V4 时仍定位 V3、G1、A、绑定 R7。两次观测单独对账。 |

## 失败、修复与复测

1. 首轮 F6 索引的 objects.event 是缺员事件，versions.observation 却来自稍后的回执。原始[独立](local/diagnosis/browser.json)和[混合](hybrid/diagnosis/browser.json)两次返回均正确。按前端索引 returns 的缺员、回执顺序分别读 event 和 observedAt。修正打包后在临时目录重打 verified，原索引仅两项 F6 观测时间变化，原档未覆盖。补查节点、分组、筛选和时间错配。bp101de 是夹具定位值，未据此认定测点页往返已验证。
2. 首次全目录核对发现[原清单](manifest.json)仅含 4 个 JAR、入口和 assets 共 22 个前端文件，遗漏根目录 business-bindings.xlsx。候选 Git 对象、C56 留存模板与本次重建文件一致，摘要见 bindingTemplateSha256。修正采集范围后对留存构建执行 joint.manifest()，27 项逐份相符。模板属于事后补核，未追认首轮八套部署都已记录其首尾摘要。
3. C56 改绑后重启失败的 b 轮排除，修复进程持有后两线均使用 c 轮完整重跑。首次提前回退超时按原请求查到拒绝。详见[原始失败及复跑](README.md#失败与复测)。连接失败、空结果、受控注入和业务拒绝分别处理。

## 复跑与边界

从 platform/workbench-ui 运行，需要 Node 24、Python 3 和 Chrome。每步检查退出码。无参数只核对仓库，原件模式须将 $archive 指向上述受控 archive 根目录。最后一项只读对照既有播放记录。新一轮采集另按[完整步骤](../../workbench-ui/tests/acceptance/proxy-review/joint.md)运行并独立归档。

~~~powershell
npm.cmd ci --prefer-offline --no-audit --no-fund
npm.cmd run build
node --test --test-concurrency=2 tests/unit/*.test.mjs
$env:CATALOG_PEER_PYTHON=(Get-Command python).Source
node node_modules/@playwright/test/cli.js test --workers=2
node tests/acceptance/proxy-review/handoff.mjs
node tests/acceptance/proxy-review/handoff.mjs $archive
node tests/acceptance/proxy-review/verify-video.mjs $archive --check
~~~

- 类型检查、生产构建、218 项单测及 180 项 Chrome 交互回归通过，构建有主包超过 500 kB 提示。70 段 WebM 均重新解码和定位，按两线六路径抽看关键帧，未逐帧审片。开发服务器回归使用固定响应或受控对端。跨空间撤权、迟到响应、激活角色撤销、模板升级、隔离试算和限时取样等未在双模式代理逐项重演。F3 包引用拒绝与用户撤权分列。
- [FE14](../transfer-report/README.md) 和[双分区专项](dual/activate-query.json)复核 12 个切点、2 次决定、9 笔实效、1 次查证。单机交接位置 5 与双分区切点分别判定。[FE15](../pump-journey/linked/README.md)复用实机范围、算子、Kafka 和接收端，GB20 为 40 → 39 → 40，恢复 0.79 MPa。受控时钟、订阅投影、功率样本、[五笔窗口](windows.json)的 5/1/5 及补 3 与 F4 双笔提交分开。
- 交 C58 按候选对照制品、配置复建、管理库迁移回退、M1 与来源隔离。换版重验受影响链，不能把此索引移给新候选。本次未重跑全量 Maven、跨机生产、全链自动订阅或负载故障测试。容量分别看 [C55](https://github.com/dengmawei/multimodal-rule-engine/issues/121)、[C57](https://github.com/dengmawei/multimodal-rule-engine/issues/124)，生产准入独立签署。
