# #167 已保存图的隔离试算联验

2026-12-27 北京时间。在本机受控环境中通过真实 Tomcat MVC、Nginx 和 Chrome 验证两条窗口路径及持续告警。六次试算均经原号查证。在非空的 Kafka 正式协议样本上，试算前后与换写者重开后快照相等，两个回环接收端没有新增请求。现场身份、真实保存图和服务装配仍待同一候选联调。

## 版本和复跑入口

- 原分支 `dengmawei/m3-fe25-trial-explanation` 启动时干净，本地与远端均为 `4cdef46e4240610df6653a386418bb86786caaf1`。C98 远端 `bc6d49e8beb001598895fdd274922bcd3aab1a10`，实现 `068dd6e`。合并提交 `c8818eae1bc76a8a5698e319fede2da3632f201c`，树 `1de7f65ddfef635c5cfc9bc46e089a27bf68de10` 与预合完全一致。代码与测试 `4dd304fc9f70ba0ae38d2aa0aa17909fc4dbf260`。证据提交在仓库根用 `git log -1 --format=%H -- platform/workbench-ui/tests/review/isolated-trial/proxy` 回读。未写入 main。
- [复建与运行命令](../../../acceptance/isolated-trial/README.md) · [接口及材料规范](../../../../../workbench-service/isolated-trials.md) · [C98 上游记录](../../../../../docs/isolated-trials/verification.md) · [早期固定响应](../README.md)。只复核本次归档时在 workbench-ui 执行 `node tests/acceptance/isolated-trial/verify.mjs`。工具读取原 [v2 CSV](../../../../../docs/pump-samples/v2/)，复查六份业务输出、原请求、步骤、脚本绑定与三份非空快照。
- Windows 10.0.26300、Temurin 17.0.19、Maven 3.9.10、Kafka 4.1.2、Tomcat 11.0.27、Nginx 1.31.10（本机 ZIP SHA-256 与 config-examples/README.md 一致）、Node 24.14.1、Vue 3.5.46、Vite 8.3.8、Playwright 1.65.1、Chrome 159.0.8154.113。C 盘专用归档构建，发行包 window-statistics、same-window、named-condition、sustained-alarm 均为 1.0.0，逐包 SHA-256 经 joint.ps1 与 C98 记录比对一致。
- 工作台 0.1.0-SNAPSHOT。Nacos 模板、application.properties、V008 的 Git blob 分别为 `5138f771ee07188e3290cd166071cbcaa1112c04`、`1c57923b7dfdb39131c5684d5761267fe75912b2`、`4f7c4fee5cd0c0c6c5132196d6dc22533c05648b`。本轮测试显式装配控制器、独立脚本目录和测试授权，未启用线上开关、发布配置或运行数据库迁移。

## 预期与实测

各场景独立运行于受控 plant / g 修订 1。每个场景打开两次 Vue 面板，使用相同计划、样本和时钟脚本，不同请求号。及时与严格各自编译，使用不同计划指纹。两个结果跨计划对照，未证明一份保存图能同时运行两种策略。

| 样本与证据 | 预期 | 实际 |
|---|---|---|
| [迟到·及时](timely.json) · [截图](timely.png) | 两来源均在 10 秒截止，晚到不回写 | 9 秒重开，12 秒接管的 5 秒读数判为 LATE。两次均为窗尾 10 秒、26 ℃ |
| [迟到·严格](strict.json) · [截图](strict.png) | 两来源分别推进，窗尾前的迟到值参与 | 9 秒重开，12 秒接管后保持缓冲。13 秒 P101、P102 依次推进到 10 秒，待排序数降至 0。两次均为窗尾 10 秒、28 ℃ |
| [告警中断](alarm.json) · [截图](alarm.png) | 40、150 秒缺测中断，110 秒触发、200 秒恢复 | 原脚本在 50.001、170.001 秒重开，两次各输出 TRIGGERED 和 RECOVERED，时间完全匹配。浏览器脚本对每次返回的完整事件另验同一周期、不同事件号 |
| 原请求与异步读取 | 同修订查证不增加执行，旧报告失效，失权清空 | 每场景仅两个 TRIAL / ISOLATED POST，两个独立命名空间。每次通过 GET 查证原报告及输出并逐字段比对，图头改至 2 后原输出 stale=true，表格移除，旧计划 409。撤权后另页原号 GET 返回 403，面板清除 |
| 直连与代理 | 禁止无身份和错误身份，计划一致 | 直连匿名 401、获准 200，代理随机错误身份 403，代理获准计划与直连相等。所有浏览器 API 流量走 Nginx，未用 Playwright 拦截或固定 API 响应 |
| [独占 Kafka 日志与两端效果](journal.json) | 正式协议状态、输入进度、虚拟点、下游与外部回执零新增 | before、after、afterTakeover 全结构相等。提交号 1、下一位置 22、帧摘要 1043208461fc…，两泵状态 10/40，mean 点与下游均为 25。A/B 各保留预置 1 个请求、1 份效果，回执 saved-A-1 和 saved-B-1 |

联验 JSON 包含实际计划、批准投影、HTTP 方法路径及状态、原报告、步骤与比较结果。完整事件在测试时断言，归档仅保留条数。浏览器两次独立重跑的报告号和命名空间允许变化。重启是单次请求内关闭并重建算子，不代表进程故障续跑。

## 回归与失败记录

- 上游 TrialReplayIT 6、IsolatedTrialTest 2、TrialJournalIT 1 均通过。另跑 BrowserJournalIT 1 项，三组场景在同一次非空日志对照内完成。C98 原测试包含受控断言、压力边界、计划差异和未知回执，未将其计入 Vue 实测。
- Vue 构建与类型检查通过，保留 536.96 kB 主包提示。全量单测 258/258。独立于真实代理的固定响应 Chrome 38/38，含试算 9、原规则试算 7、窗口证据 9、工作台 11、调试工作台 2。未复跑全部无关 Chrome 或整仓 Maven verify。
- 首次临时归档使用带盘符的 tar 文件名，当前 tar 拒绝，后续模块命令缺少工作目录。改在专用目录使用相对路径重建。首轮代理缺少 Nginx 临时父目录，连接被拒，BrowserJournalIT 失败。建立本轮 prefix 下的 temp 后全路径复测通过。共享 packed-refs.lock 报占用，未操作该锁，核对原分支和父提交。

## 集成边界

生产改动只在 workbench-ui/src/preview。由 FE19 宿主按授权提供原 base、saved、authorized、生命周期 signal 和本次材料投影，调用 openSavedTrial 后将返回的 service 注入 createTrialSession。已保存图独立预览使用 trial / 0，界面代次另行比较。变更后重新验权和打开，不把隔离计划视为正式图已准入。脚本按完整接管顺序匹配，只发送引用，未匹配的自定义录入不能提交。查证以 /output 的 stale 和报告身份为准。

本轮复用 C98 的受控主体、保存意图、图头和引用查证夹具，进程内保存报告。测试专用 Vue 入口提供三节点字段和授权脚本投影。未接 FE19 公共画布、C101 实际保存与预览投影、C103 正式鉴权及在线服务。后续在原议题以真实授权材料替换夹具，复测同一保存图、变更影响、撤权、数据库持久化及正式运行各状态和接收端。未验证现场目标或发布资格。
