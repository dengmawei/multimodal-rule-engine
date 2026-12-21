# G1 均温发布、运行与停止

[运行生命周期 #24](https://github.com/dengmawei/multimodal-rule-engine/issues/24) · [规则编排 #36](https://github.com/dengmawei/multimodal-rule-engine/issues/36) · [运行运维 #37](https://github.com/dengmawei/multimodal-rule-engine/issues/37)

## 怎样使用

在「规则编排 → 执行计划与诊断 → 版本与启停」重查版本。保存有效草稿后可发布。发布固定四个精确包、图修订、资产快照、目标及绑定修订，不会自动启动。启动只使用已发布版本。改草稿或新增成员后，先核对提示和原分母，再单独确认启动。相同的业务版本名不能直接覆盖当前发布和运行版本。

进入「查看进度与运维操作」核对运行、计算、提交和交付。「暂停观察」只冻结界面。「暂停规则」停止继续取数和提交，恢复时沿用同一运行范围、申请新代次。停止后保留最后一次运行记录和原交付责任，不能直接恢复。用户有运行查看权限时可以读投影，控制命令另外要求运行权限。

## 状态与数据责任

- [工作台](../../workbench-service/src/main/java/io/gewu/platform/workbench/graph/api/RunPreparationController.java)在发布时核对最新草稿。启动和恢复按已发布修订重新检查保存证明、原图包引用、规划结果和资源权限。运行期间按同一修订复核图用途和目标许可，不重新选择成员。
- [控制服务](../../control-service/src/main/java/io/gewu/platform/control/application/PointLifecycle.java)保存三类数据。规则行持有控制修订、发布与实例，命令表保存已认证主体、原意图、结果和待释放持有者，分区日志保留许可、来源、贡献增量及逐目标责任。所有命令都要求同一授权空间。相同请求与相同内容返回原决定，换内容拒绝，其他主体不能查证或复用。响应丢失按原请求读取。过期准备只能拒绝并清理其自己的引用。
- 发布和启动分别向包服务及资产库登记不同持有者。暂停保留实例引用，停止只释放原实例，替换发布只释放前一发布。先登记待获取的持有者，再远程申请。生效与待清理责任同事务提交。远端关闭失败保留待清理记录，按原持有者继续结算。
- [单机运行](../../control-service/src/main/java/io/gewu/platform/control/application/PointSessions.java)在控制进程内调用共享的 PointGroup 和 PointUpdate，复核固定 Worker 会话、能力、授权与启动空位。Kafka 按分区显式读取已提交记录，以本地分区日志恢复来源位置，不提交消费组位点。每轮读取与每帧提交前复核权限。规则行锁保护有界取数，分区追加再核对原控制修订，旧计算不能跨暂停、恢复或停止提交。权限或会话失效时暂停。进程重启不恢复用户令牌。
- [部署要求](../../config-examples/README.md#单机均温发布与启停)限定为独占控制实例、单个来源主题、一个冻结机组。该入口没有远程 Worker 槽位预留或跨分区乱序归并。分区日志保存交付责任，本轮没有向 A 或 B 发送。监控按目标展示最早未结责任，核对所有输出时读取逐帧记录。外部实效、版本交接和回退分别由 #27、#25 验收。

## 2026-12-21 本机代理联调

后端 `1b47460`，界面 `9b8f120`。使用本轮隔离的 reviewer 测试身份和 G1，Chrome 经 Nginx 加载生产构建，连接 Nacos 注册的实际服务。MySQL 8.0.46 从空库执行控制迁移 44 项，MinIO 保管实际安装的四份包。Kafka 使用独占主题的分区 0，四条报文分别得到偏移 0、1、2、3。Nacos 额外限制在回环地址。未连接共享库或生产目标。

| 验收项 | 预期与实测 | 证据 |
| --- | --- | --- |
| C22、FE07-F 发布 | 发布不启动。修改名称并保存草稿 R2，G1 新增缺绑 P103 后仍按 R1 的 P101、P102 和 A R7 启动。两份计划指纹相同 | [准入](create.json) · [改稿](versions.png) · [运行对照](running.png) |
| C22、FE07-F 命令 | 浏览器各写一次。丢弃启动响应后按请求 ID 查得原实例。另行向代理重复提交每个原命令均得同一回执，复用请求 ID 更改控制修订均返回 409 | [发布、启动](publish.json) · [丢响应](unknown.png) |
| FE08-E 运维 | 只读身份请求控制详情返回 403。暂停观察时隐藏控制按钮，服务端仍为 RUNNING。确认暂停规则后，另一请求使用旧修订被拒绝，原拒绝可查 | [暂停与冲突](pause.json) · [恢复](resume.json) · [停止](stop.json) |
| C22、FE08-E 撤权 | 撤回运行持有的一个包引用，后续不再提交。系统进入 PAUSED，原因 RUN_PACKAGE_REFERENCE_INACTIVE。停止后四项运行包引用与运行快照均释放，四项发布包引用与发布快照仍有效 | [撤权](revoked.png) · [停止](stop.png) · [逐次进度与持有者](progress.json) |

| 采样或动作 | 实例 | 控制修订 | 持有代次 | 已提交来源偏移 | 提交序号 |
| --- | --- | ---: | ---: | ---: | ---: |
| 前两条采样，均温 25 ℃ | RUNNING | 2 | 1 | 1 | 2 |
| 暂停后送入偏移 2，等待 4 秒 | PAUSED | 3 | 1 | 1 | 2 |
| [恢复](resume.png)后提交均温 30 ℃ | RUNNING | 4 | 2 | 2 | 3 |
| 撤回包引用后送入偏移 3 | PAUSED | 5 | 2 | 2 | 3 |
| 停止 | STOPPED | 6 | 2 | 2 | 3 |

MySQL 重读得到两次授权、三帧提交及五项已确认命令。首帧缺员，没有输出。另有一次旧修订拒绝。这里的 25、30 ℃ 是提交帧内的待交付值。第四条被拦截，不产生 35 ℃。单测还在取数后、提交前撤权，确认没有追加帧。测试进程结束关闭独占 Kafka 时生产者记录一次连接断开，发生在四条消息全部确认、数据库核账和脚本通过后。

[构建与测试摘要](checks.txt)记录全量 Maven、生产构建、108 项前端单测和 102 项 Chrome 回归。暂停后的运维区域对照覆盖 [1920×1080](paused-1920.png)、[1440×900](paused-1440.png)、[1366×768](paused-1366.png)、[1038×617](paused-1038.png) 和 [390×844](paused-390.png)。窄屏还从详情选择节点，返回总览按规则查找并重开相同运行。浏览器样本另测权限拒绝、切换草稿后原命令查证和过时代次。

本轮与 #24 共用 FE07-F 和 FE08-E 的上述证据。FE07-G 及 FE08-E 中涉及换版的竞争和回退仍依赖 #25。其他阶段的既有验收记录不因本次联调而改变。

## 复跑

按[独占环境说明](../local-integration/README.md)准备 Java 17、Node、Chrome、Python 依赖和隔离回环网络。输出目录必须是新路径。脚本启动私有进程和临时数据库，不使用共享环境凭据。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -ntp -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci
npm.cmd run build
npm.cmd test
npm.cmd run test:browser
Pop-Location
python -B -X utf8 platform/build-support/local-integration/point_workbench.py --case lifecycle `
  --mysql "$mysqld" --kafka "$kafkaLibs" --redis "$redisServer" `
  --nacos "$nacosJar" --minio "$minioExe" --nginx "$nginxExe" --output "$evidence"
```

[浏览器脚本](../../workbench-ui/tests/acceptance/point-lifecycle.mjs)只丢弃真实响应，所有业务读写都通过代理。[联验脚本](../../build-support/local-integration/point_lifecycle.py)负责输入、撤回本次运行的包引用和独立核账。联验共用[四节点样例](../../build-verification/src/test/resources/group-temperature/v1/readings.jsonl)的前四条。
