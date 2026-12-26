# 版本交接与逆向接续核对

2026-12-26，北京时间。[#105](https://github.com/dengmawei/multimodal-rule-engine/issues/105) 的基线为 `c9de632`，[受测实现 a76606b](https://github.com/dengmawei/multimodal-rule-engine/commit/a76606b114978d9a4fe5a0cf47bd97105fca7280)，[超时查证脚本 d99102d](https://github.com/dengmawei/multimodal-rule-engine/commit/d99102da66518f7001d2e2a6396f399519399dfe)。工作台在「规则编排 → 版本与启停」和「运行监控 → 运维操作」共用[交接报告](../../workbench-ui/src/run/TransferReport.vue)。

## 两个分区的只读核对

按 C54 草案与《准入与切换样例》使用连续业务序号。[控制端测试](../../control-service/src/test/java/io/gewu/platform/control/application/TransferProjectionTest.java)使用实际分区协调器、两份内存日志和夹具许可。p0 在 V4 提交第 53 条，只更新 P061 的贡献，输出清单为空。关闭重开后查证原帧，重放仍仅有一条许可和一帧，p1 未推进。[分区头](../../workbench-ui/tests/transfer-heads.json)取自该测试，复跑会生成新许可，帧摘要会变化。

[浏览器用例](../../workbench-ui/tests/browser/run-monitor.spec.mjs)将这两个头与[固定的旧段、接管上界、回执和兼容性报告](../../workbench-ui/tests/transfer-fixture.mjs)组合。以下截图均是样本。浏览器没有提交交接命令。

| 路径 | 操作与结果 |
| --- | --- |
| F3 结果与发布 | 展开 V3 封存段，核对 A 的绑定、效果和原尝试。回退将移除 B。A 回执未知时[回退受限](sample-unsettled.png)，没有回退入口或预计接续结论 |
| F5 运行与诊断 | 重查后原尝试已确认。[预计接续位置](sample-positions.png)为 p0 从 54、p1 从 38。p0 已接管到 54，新接管从 55 开始，不能跳过待计算的 54 |
| F4 测点与订阅 | 模拟 P061 改绑后原贡献无法还原。[390 像素视图](sample-blocked.png)显示受影响节点和阻断原因，隐藏预计位置。没有自动跟随新绑定 |

## 接口与操作边界

- 沿用 `GET /api/control/spaces/{space}/runs` 与 `GET /api/control/spaces/{space}/point-rules/{graph}`。兼容时也显示目标增删和绑定变化。逆向比较使用上次交接保留的版本，最新发布不替代该版本。
- [均温观测](../../control-service/src/main/java/io/gewu/platform/control/application/PointSessions.java)保留原单分区字段，增加 `transfer.deliveries` 和 `transfer.partitions`。当前段按分区头读取起点、帧序号、摘要和下一计算位置。有提交才返回最近输入位置与是否仅更新状态。新接管起点 `acceptedNextPosition` 只在样本提供，缺失时显示「未提供」。所有位置和序号均为十进制字符串。
- [界面检查](../../workbench-ui/src/run/diagnostics.js)按阶段和逻辑分区独立核对，拒绝重名、缺失、倒退或封存切点不符的观测。旧接口回放保留单分区显示。多分区只展示证据，现有命令回执只携带一个位置，不能据此开放多分区写入。
- 交接命令结果未知时从「查看请求」查证原请求。交付回执未知时由控制端查询原目标，页面「重查交接记录」只刷新权威记录。回退事务锁定规则后再查所有段，发现未知回执时返回 `PREVIOUS_TARGET_UNSETTLED`。正向切换仍允许原目标保留责任。未改存储、锁顺序、登录授权或 Worker 写权。

## 本机代理联调

[联调入口](../../build-support/local-integration/point_transfer.py)经 Nginx、工作台和控制服务，使用 Kafka 的 G1 均温输入、MySQL 分区日志和两个独立的 HTTP 测试接收端。以下是同一轮单分区运行的记录。浏览器故障注入只丢弃控制端已返回的切换响应。接收端 A 对第二次交付写入后丢弃回执，在测试放行前阻塞查询。

- **F3 结果与发布**　撤销运行包引用时拒绝切换。发布[有效候选](candidate.png)后，V3 仍在运行，V4 新增 B R1。[阻塞候选引用](transfer-timeout.json)超过 30 秒得到 `POINT_TRANSFER_TIMEOUT`，V3 写权代次保持 1。另一次[切换响应丢失](activation-unknown.png)后按原请求查到[已生效的 V4](transfer-switch.json)，浏览器只提交一次。测试另行重投相同意图核对幂等回执。
- **F5 运行与诊断**　切点 3 保留 V3 的 A R7 原尝试。[运行监控](handoff-1038.png)和[窄屏](handoff-390.png)显示回退受限。[刷新](transfer-previous.json)仅读取。直接调用命令接口时，测试客户端等待 15 秒超时，按原请求查询到 `PREVIOUS_TARGET_UNSETTLED`。查证前 B 可独立接收 35。查证后 A 结清，重放原提交帧、暂停和恢复均未重复写入。
- **F5 逆向接续**　再次激活 V4 后，[位置 4 仅更新状态](state-only.png)，无交付，下一计算为 5。[回退到 V3](transfer-reverse.json)后起点和下一计算均为 5，成员贡献相同，封存摘要与原帧一致。
- **F4 测点与订阅**　暂停并将 P101 改绑至 D3，冻结快照 R2。恢复后发布 V5。[正向切换被拒绝](incompatible.png)，影响输入和成员关联两个节点。直接提交得到 `POINT_STATE_INCOMPATIBLE`，原 V3 保持 R1 和位置 5。逆向不兼容由上方双分区样本覆盖。

[控制记录](results.json)中的 22 个请求互不重复，17 项确认，5 项按预期拒绝。最后一次新实例上并发停止先提交，迟到切换返回 `CONTROL_REVISION_CONFLICT`，实例仍为 STOPPED。[目标记录](receivers.json)中 A 写入 25、30、35，B 只写入 35。A 的 200 次查询均指向同一原效果，前 199 次由夹具阻塞，放行后确认。原尝试仅有一次 PUT。[回归用例](../../workbench-ui/tests/unit/transfer-joint.test.mjs)还独立核对了历史单分区回放，旧档案未修改。

## 复跑与交接

Windows、Temurin 17.0.19、Maven 3.9.10、Node 24.14.1、Chrome 159.0.8154.113、Python 3.11.9。按[本机联验说明](../local-integration/README.md)准备独占依赖、私有目录和入站隔离。本轮以既有本机回环限制启动 Nacos 并核对四个监听。MySQL 8.0.46 从空库迁移，Kafka 4.1.2 单节点，MinIO 使用新桶，Nginx 1.31.10 只访问本机工作台和接口。不要向共享环境注入故障。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
mvn.cmd -o -B -ntp -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci --no-audit --no-fund
npm.cmd run build
node --test --test-concurrency=2 tests/unit/*.test.mjs
$env:RUN_EVIDENCE = $screenshots
node node_modules/@playwright/test/cli.js test --workers=1 run-monitor.spec.mjs transfer-archive.spec.mjs graph-temperature.spec.mjs --grep '交接|归档|激活权限'
Pop-Location
& $python -B -X utf8 platform/build-support/local-integration/point_workbench.py --case transfer `
  --planning-budget-millis 55000 --output $freshPath --mysql $mysqld --redis $redisServer `
  --kafka $kafkaLibs --minio $minioExe --nginx $nginxExe --nacos $nacosJar
```

- [构建摘要](checks.txt)记录串行 Maven verify 23 个模块、945 项通过。首次并行构建在打包结束前检查服务 JAR 失败，独立导出受测提交后串行复跑通过。工作台构建通过，主入口压缩前约 509 kB，保留 Vite 的分块警告。初版 206 项单测、7 项交接专项浏览器用例通过。
- 12 月 25 日的代理联调中断。26 日第一次复跑时，直接回退请求超过测试客户端 15 秒等候，未取得决定。调整为只查原请求。第二次复跑发布 V4 得到 `START_UPSTREAM_RESULT_UNKNOWN`，没有执行切换。这些轮次不计通过。[脚本修订 95012c4](https://github.com/dengmawei/multimodal-rule-engine/commit/95012c4bdeab10c2367a689ffe362ae4d1eb93fc)允许在独占 Nacos 指定整图规划预算。本轮采用 55 秒，交接超时仍为 30 秒，保留兼容性、权限及回执检查。
- 前置 [#74](https://github.com/dengmawei/multimodal-rule-engine/issues/74)、[#75](https://github.com/dengmawei/multimodal-rule-engine/issues/75)、[#45](https://github.com/dengmawei/multimodal-rule-engine/issues/45) 均已关闭。C54 仍需在正式 Worker 上联验多分区统一决定、逆向转换、旧写隔离和下游订阅接续。交给 [#46](https://github.com/dengmawei/multimodal-rule-engine/issues/46) 和 C56 的材料仅覆盖 F3、F4、F5 专项，不计入双模式整格验收或容量结论。

## 合并前复核

- `3eba61d` 已同步 #116。串行 Maven verify 共 23 个模块、951 项测试通过，Chrome 执行 `node node_modules/@playwright/test/cli.js test --workers=1`，178 项通过。浏览器套件包含固定响应和归档回放，真实代理联调单列在上方。
- `9f3a587` 再同步 #117。工作台类型检查和生产构建通过，210 项单测、7 项交接专项浏览器测试及控制端 `PointRuleTest`、`TransferProjectionTest` 共 12 项测试通过。此轮未重复完整代理故障注入。实机记录取自 `95012c4`，后续本分支仅补测试、证据及同步主线。
