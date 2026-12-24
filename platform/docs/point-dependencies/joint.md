# 压差依赖、双 Worker 与浏览器联验

后续[同机多 Worker 自动调度联验](automatic.md)覆盖容量互换、进程退出和自动接管。下文保留手动换权的原始记录。

2026-12-24 北京时间，关联 [#88](https://github.com/dengmawei/multimodal-rule-engine/issues/88) 的 F3、F4。主线基线 `9576e4c`，联验代码 `28b5de2287b2fb642d8d9b8276581bd498fa7034`。本轮延续[并发次序和环路报告](verification.md)，不修改生产服务、前端实现或数据库结构。

## 同一轮的提交和查询

首轮通过的编号为 `f674938b130c`。[Worker 与数据库记录](joint/workers.json)包含冻结计划、四个包的 SHA-256、会话摘要、Kafka 回放正文和旧代次裁决。[Chrome 原始响应](joint/browser.json)包含两个页面读取的详情、浏览器发出的预检请求和对应响应。截图取自同一轮的 Chrome 159.0.8154.113。

| 顺序 | 执行和断言 |
| --- | --- |
| 1 | 资产库完成 9 次迁移，22 张 InnoDB 表。四个服务账号的 24 次跨库读写均收到 1142。R4 预检派生 10 条边，R6 时压差已绑定，绑定修订 7。 |
| 2 | `pressure-1` 持代次 1，入口 0.50、出口 1.20，提交 0.70 MPa 及关联和发布状态。随后 Nacos 同时列出两个健康实例，两个 JVM 的会话不同、SDK 摘要相同。 |
| 3 | `pressure-2` 以代次 2 接管。旧宿主仍持本地许可，用入口 0.90 迟到提交，收到 `InvalidProducerEpochException`。旧会话封存，新宿主在同一前驱用原尝试查证为 `NOT_COMMITTED`，才继续提交。 |
| 4 | 接管方恢复第一批的出口和发布状态，只更新入口为 0.55，得到 0.65 MPa。代次 3 是第二个 JVM 重开日志查证。已提交前缀仅有两批，下一位置为 2，未出现 0.30。资产投影在代次 2 后收到代次 1、序号 3 的观测，拒绝并返回 `STALE_POINT_WINDOW`。 |
| 5 | 在同图 `branches` 建立两个实际输出。换版中 `extra` 改读 `dp`，`direct` 仍读出口。决定未知，R9 保留待决边。浏览器以 `previousRequest=publish` 预检压差 R8。读 `direct` 通过，读 `extra` 返回 `DEPENDENCY_CYCLE`。闭环为 `dp → extra` 的 RESERVED / STATE 和 `extra → dp` 的 CANDIDATE / TRIGGER。携带 R6 的请求返回 `STALE_DIRECTORY`。三次 HTTP 都为 200，按 issues 裁决。 |
| 6 | [写权限页面，1440 × 1000](joint/assets.png)显示 0.65 MPa、持有代次 2、位置 2。10 条上游中入口、出口各有五种影响，另有一条待决下游。事件 ID 对应第二条 updateId 去掉摘要前缀后的完整内容，原时间为 2026-12-24 00:00:01 UTC。预检后重新查询，目录修订和详情未被修改。 |
| 7 | [只读页面，390 × 1000](joint/viewer.png)保留可读目录和来源类型，接口返回 restricted、两个空路径和空观测。只读身份提交预检、无资产权限身份查询路径都收到 403 FORBIDDEN，响应无具体点、图或值。 |

## 主线整合与构建

[构建摘要](joint/build.txt)按执行轮次记录，不累加重复用例。

- `28b5de2` 的全量 Maven verify 复跑 23 个模块成功，923 项，失败、错误、跳过均为 0。首次全量 verify 在 Windows 清理回执目标临时日志时失败，已排除该轮。
- `503ab9b` 合入 #97、#98 后，7 个测试类共 43 项通过。均温执行归属和百泵用例不作为本次压差接管的依据。
- `efe46af` 合入 #99 后重建前端 dist，重新打包后端，覆盖 10 个测试类共 73 项，含采样试算、计划编译、依赖守卫、资产接口、分区日志与调度。失败、错误、跳过均为 0。此轮为专项构建。

### 整合后的完整联验

在 `efe46af`（含主线 `44387f4`）以全新数据库、主题和 Worker 会话运行 `a0d1d5f44519`。新版采样编译测试增加了发布模式，计划摘要由 `f1739e6d…` 变为 `0f6d4fe8…`，四个算子包摘要相同。两轮实际提交的两条点更新逐字段相同，旧代次再次被拒。比较两份浏览器 JSON，仅排除运行时生成的观测时间 `observedAt`，全部其余内容相同，包括原始采样时间、事件标识、换版环路、权限响应和修订。

[整合后 Worker 日志](joint/merged/workers.json) · [浏览器请求与响应](joint/merged/browser.json) · [写权限截图](joint/merged/assets.png) · [只读截图](joint/merged/viewer.png)

## 复跑

按[本机联调说明](../local-integration/README.md)准备隔离的 Windows 环境和 Python 依赖。使用带 Chrome 的本机，限制外部入站，工具路径由调用者指定。仅接受工具和全新输出目录，不接受现有服务的地址或凭据。本轮使用 Temurin 17.0.19、Maven 3.9.10、Python 3.11.9、Node.js 24.14.1、MySQL 8.0.46、Kafka 4.1.2 单节点 KRaft、Nacos 2.5.2、Nginx 1.31.10。以下命令在 `platform` 执行，每步须成功。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US -XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
mvn.cmd -o -B -ntp -fae verify
npm.cmd --prefix workbench-ui ci --prefer-offline --no-audit --no-fund
npm.cmd --prefix workbench-ui run build
& $python -B -X utf8 build-support/local-integration/point_dependencies.py `
  --mysql $mysqld --kafka $kafkaLibs --nacos $nacosJar --nginx $nginx `
  --output target/pressure-joint
```

[启动脚本](../../build-support/local-integration/point_dependencies.py)复用本地联验的建库、鉴权和注册发现。独占本轮的库、主题、服务进程、工作目录及账号。临时配置和认证材料留在仓库外，进程结束后清理。输出只包含核对数据和截图。重跑时使用新的空路径，主题身份、会话摘要和时间会改变。

## 验收边界

[编译夹具](../../workbench-service/src/test/java/io/gewu/platform/workbench/graph/application/SamplingCompilationTest.java)使用实际 ZIP 摘要和 SDK 规划器。P101 双角色快照、样本时刻、包目录回执和授权来自测试输入。[控制探针](../../control-service/src/test/scenarios/point-dependencies/DependencyProbe.java)将同一冻结计划交给依赖守卫，在独立 MySQL 的资产目录完成预留、未知结果查证和确认。两个 JVM 各自启动 Worker 服务，注册后由[测试入口](../../build-support/local-integration/DependencyWorker.java)以本轮会话派发分区许可，执行源、关联、四则计算和点输出。HTTP 分支只参与编译。测试宿主负责传递已提交结果，控制侧使用原命令核对写权后提交观测。

[浏览器脚本](../../workbench-ui/tests/acceptance/point-dependencies.mjs)从工作台登录并操作“影响与订阅”，通过同源 fetch 调用换版预检，没有拦截或替换接口。未覆盖正式多 Worker 自动调度、包安装与运行准入、HTTP 外发、多机断网、订阅消费或跨组负载。换版预检的环路是接口证据，页面截图仅证明资产影响详情与权限。

## 复核与失败记录

- 两张页面截图均在登录表单消失后保存，写权限截图内已含预留下游，滚动复拍与它的文件摘要相同，仅归档一份。列表可以滚动，十条上游的全量内容见 JSON。只读身份仍能看见目录中的点名，路径检查限定在详情响应与弹窗内。
- 首轮 Nacos 配置读取失败，包服务未绑定本轮指定端口，整轮作废。为本机联验进程设置 30 秒配置读取超时，在全新环境重跑。两个 Worker 的 SDK 摘要相同、会话摘要不同，直到浏览器核验结束均在线。
- 首轮归档时独立核对页面与日志的事件、值和时间，整合后已通过复跑入口自动核对。分别改动内存副本的事件 ID、值或时间，三次均被拒绝。另跑本机脚本的 3 项清理及错误报告测试和原有 V008 → V009 真实 MySQL 升级演练，均通过。
