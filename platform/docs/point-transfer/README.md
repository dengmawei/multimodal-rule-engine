# 均温版本交接与反向接续

[版本交接 #25](https://github.com/dengmawei/multimodal-rule-engine/issues/25) · [编排 FE07-G #36](https://github.com/dengmawei/multimodal-rule-engine/issues/36) · [运维 FE08-E #37](https://github.com/dengmawei/multimodal-rule-engine/issues/37)

## 操作

在工作台打开 G1 均温规则，确认「执行计划与诊断 → 版本与启停」显示运行版 V3 和目标 A R7。在结果输出节点的高级设置中将版本改为 V4，保留 A R7，增加 B R1。按[配置说明](../../config-examples/README.md#单机均温换版和固定回执目标)预先批准两份配置和对应目标。保存并发布后，先核对运行版和已发布版的差异，再单独确认「切换版本」。

运行监控和编排页都显示本版本提交帧数、接续位置和历史版本的交付责任。每个旧段按目标列出最早未结项，结清后显示最后一条确认。审批不兼容时查看受影响的节点及变更原因。查证未决命令只读取原请求。收到历史确认后仍须刷新当前控制修订才能判断规则是否在运行。

「回退版本」仅针对上一次正向交接前的版本。它会重新申请原计划、快照、包与目标的许可，保留此刻已提交的来源位置和成员贡献。如果删除目标将留下未结责任，先等待原责任结算。没有可用的逆向转换器时，拒绝格式、上游配置或绑定不同的接续。停止后不再提供回退。

## 控制和恢复边界

- [兼容性判断](../../control-service/src/main/java/io/gewu/platform/control/domain/PointCompatibility.java)逐节点比较冻结依赖、成员快照和状态描述。只有结果输出配置允许更换版本和目标。发布、运行和候选分别持有资源。候选失败只释放自己的引用。生效后原材料仍保存在规则历史或分区日志中，原运行的远程引用按命令清理，回退需重新申请。
- [控制事务](../../control-service/src/main/java/io/gewu/platform/control/application/PointLifecycle.java)沿用空间、操作者、原请求和完整意图。准备期间原版按有效许可继续。锁定规则行后重核控制修订，从权威日志取最后一帧，将旧段终点、新段首许可、规则和终局回执一并提交。超时或停止已生效时不安装候选。原请求查询返回 202 表示尚未决定。
- [单机执行](../../control-service/src/main/java/io/gewu/platform/control/application/PointSessions.java)保留运行范围。各段使用独立日志键，第一段沿用原运行 ID，后续使用新实例持有者 ID。写权代次跨版本递增，每段帧序号重新起算，逻辑位置连续。新段的起点摘要绑定原头、位置、上一代次及新计划。重放只应用增量，缺失或不匹配时停止推进。旧段禁止追加计算和授权，只能按当前控制修订结算原目标。原尝试回执未知时仅执行 GET，同一目标后续输出排队。
- 适用范围沿用 [#24 的单控制实例和单机组约束](../point-lifecycle/README.md)。保留所有分区日志，恢复时间随历史长度增加。未配置接收端时只登记责任。固定测试目标的实效与生产环境分开核算。

## 2026-12-21 本机实测

[构建与回归](checks.txt) · [控制回执、来源、状态、原帧和双端逐笔核账](results.json) · [目标落盘正文、摘要及请求次数](receivers.json)

本轮 A 实际写入 3 次，顺序为 25、30、35 ℃。B 实际写入 1 次，值为 35 ℃。丢回执后 A 的 83 次 GET 指向同一笔 30 ℃，其中 82 次受阻。V4 原帧重放返回 COMMITTED，前后分区头和交付进度一致。第 5 代 V4 首批只有一帧状态变化。第 6 代 V3 接续后 P101 保留第 15 秒的采样，P102 仍然到期，下一位置为 5。

服务代码与测试基于 b03de07。目标明细由同轮接收端原始日志另行提取，已纳入复跑脚本。本轮使用独占空间内的 reviewer 测试身份。Chrome 通过本机 Nginx 加载工作台生产构建，服务通过本轮 Nacos 注册和发现。MySQL 8.0.46 从空库执行 44 项控制迁移，四个算子包来自本轮 MinIO。两个 JVM 使用不同的测试身份、端口和持久化目录，同一轮不更换 A R7、B R1 的接收端。

| 用例 | 期望与核对方法 | 本轮证据 |
| --- | --- | --- |
| C23 · 固定目标交接 | 基础报文 100～103 对应独占 Kafka 分区 0 的偏移 0～3。前三帧属于 V3。位置 3 起由 V4 第 2 代接续。目标 A 每笔各一次，应为 25、30、35 ℃，B 只应收到 35 ℃ | [发布和运行版对照](candidate.png) · [切点](transfer-switch.json) · [重开后的提交头](transfer-resume.json) |
| C24 · 被拒的接续 | P101 从 D1 改绑到 D3，冻结 R2。原运行仍持 R1。输入和成员关联均应标为受影响节点，服务端拒绝自动接续。另一项独立测试关闭候选的包引用，旧版仍可提交下一帧 | [依赖对照](transfer-incompatible.json) · [界面拦截](incompatible.png) · [失权回执](transfer-denied.json) |
| C25 · 责任和原请求 | A 的 30 ℃ 落盘后丢回执，暂时禁止查证。V4 激活丢响应后，浏览器按原请求查证，再向代理重复提交同一意图。旧 A 仍使用原尝试，B 可独立确认。重新开放旧回执查询后，A 的新结果才继续发送 | [待核实](activation-unknown.png) · [原命令](transfer-switch.json) · [旧责任](transfer-previous.json) |
| C26 · 只更新状态 | 再次从 V3 切到 V4。首条输入换成 15 秒样本，P102 恰好到期，不产生均温。反向接续应继承位置 5 和到期状态 | [正向](transfer-again.json) · [回退](transfer-reverse.json) · [确认](reverse-ROLLBACK.png) |
| C27 · 等待和停止 | 临时锁定候选的快照持有记录。先查原操作为 202，再分别等待超过 30 秒或在另一浏览器完成停止。迟到准备应被拒绝，不得增加写权代次 | [超时](transfer-timeout.json) · [停止](transfer-stop.json) · [迟到回执](transfer-race.json) |

控制库共 21 条命令记录。逐项核对浏览器写入的请求 ID、原请求查询和重发回执，每个 ID 只对应一条终局记录。超时按原修订拒绝，保持 V3 第 1 代。并发停止使用 R2 下独立启动的 V5 实例，激活先到达待决状态，另一窗口停止成功。随后激活返回 CONTROL_REVISION_CONFLICT，最终 STOPPED，仍为第 1 代。双目标没有新增写入。

### 两项前端验收

- FE07-G 使用同一张已保存的图。通过输出节点设置版本和目标，发布后另行确认交接。页面核对实际控制修订、实例和版本。兼容性失败不显示切换入口。丢响应时不生成新的请求 ID。
- FE08-E 在运行诊断中展开旧段，核对原目标、效果、尝试和状态。通过同一运行命令完成暂停、恢复、回退与并发停止。390 像素宽度另测定位节点、返回总览、按图查询并重开原运行。本记录仅覆盖 #25 配套内容。

[1920×1080](handoff-1920.png) · [1440×900](handoff-1440.png) · [1366×768](handoff-1366.png) · [1038×617](handoff-1038.png) · [390×844](handoff-390.png)

## 复跑

按[本机独占环境说明](../local-integration/README.md)准备 Java 17、Node、Chrome、Python 依赖和回环隔离。先执行全量 Maven verify，联验探针需要控制服务测试报告中的 classpath。传入新的输出目录。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -ntp -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci
npm.cmd run build
npm.cmd test
npm.cmd run test:browser
Pop-Location
python -B -X utf8 platform/build-support/local-integration/point_workbench.py --case transfer `
  --mysql "$mysqld" --kafka "$kafkaLibs" --redis "$redisServer" `
  --nacos "$nacosJar" --minio "$minioExe" --nginx "$nginxExe" --output "$evidence"
```

[联验驱动](../../build-support/local-integration/point_transfer.py)启动独占环境、注入输入与故障并核账。[Chrome 脚本](../../workbench-ui/tests/acceptance/point-transfer.mjs)通过本轮 Nginx 操作正式界面。[原帧探针](../../build-support/local-integration/PointReplay.java)对控制库导出的原许可与原帧重放，禁止任何追加。Kafka 保留相同偏移，重新生产相同载荷会取得新偏移，属于新的输入。
