# 窗口统计与同窗关联验证 · #160

2026-12-27 北京时间，仓库 dengmawei/multimodal-rule-engine，分支 `dengmawei/m3-c91-window-aggregation`。开工工作区干净、远端无同名分支，HEAD、origin/main、远端 main 同为 `13ab954433bf46e39108482af34e28ecc2b0dfc1`。实现和样本提交 `61e0dd7767fa1610839507ea158e9aa86f63aee7`，本记录与逐笔输出单独提交。期间 main 前移到 `04a4e203aac0efa2c2653b6aafc88e77526b0617`，本轮使用开工基线。集成提交尚无，留待协调端在同一候选确认。

## 前置与环境

GitHub 插件需重新认证，改用 gh issue view 核对 #160 正文（开放中）及三个直接前置状态（均已关闭）。三个合入提交分别执行 git merge-base --is-ancestor 对开工基线返回 0。

| 已合入版本 | 本次使用 |
| --- | --- |
| #134，#186 的 `84d4a2b8c82e83f4c6c3c4853bf9d627791eea4c` | [v2 原始动作与资产映射](../../build-support/local-integration/pump-samples/v2/)，[按时](../../docs/pump-samples/v2/unit-temperature-on-time.csv)、[迟到](../../docs/pump-samples/v2/unit-temperature-late-reading.csv)手算表，与实现分离 |
| #149，#200 的 `0483a429c5294bcb56c6c62f6918910b8d8aba51` | 运行[真实分支时间线](src/test/java/io/gewu/platform/worker/ingress/WindowIngress.java)和 [ManagedTimeHost 专项](src/test/java/io/gewu/examples/window/WindowPipelineIT.java)，实际 SDK 校验编码、状态和代次 |
| #153，#203 的 `13ab954433bf46e39108482af34e28ecc2b0dfc1` | 两包静态校验、子 JVM 发现与解析、[计划公共时钟与窗口继承](src/test/java/io/gewu/platform/plan/WindowAdmission.java)正反例，另跑整图编译原有用例 |

Windows 11 amd64，Temurin 17.0.19+10、Maven 3.9.10、Python 3.11.9、平台 0.1.0-SNAPSHOT、manifest 1.1-candidate。两包 1.0.0，使用 [窗口配置](package/window-statistics.example.json) 和 [关联配置](package/same-window.example.json)，分别替换 HELD / SAMPLES 与 TIMELY / STRICT。冻结测试关系 unit-members，U01 下 P101、P102，原始有效期 15000 毫秒。无服务配置和存储变更。

## 精确制品与复跑

| target/packages | 字节 | SHA-256 |
| --- | ---: | --- |
| window-statistics-1.0.0.zip | 26884 | `8d74d42ff3a7e6dd03e865bf19fb45dfddc34574b164de87880e92aaa2cfbe6c` |
| same-window-1.0.0.zip | 29853 | `318d9a873108ef08a4d326b44090852996655e0bd38a2d6e8c01d20856244e01` |

从 platform 执行，测试阶段按编译结果生成包，不提交 target 制品。指定类时只允许不含目标类的依赖模块为空，按日志核实实际执行数。

```powershell
$v = 'build-support/local-integration/pump-samples/v2'
python -B -X utf8 "$v/reference.py"
python -B -X utf8 -m unittest discover -s $v -p test_reference_v2.py -v
mvn -B -ntp -pl worker-service,package-service,execution-plan -am test "-Dtest=PeriodAggregateTest,ManagedTimeHostTest,BranchTimelineTest,OperatorPlanAdmissionTest,ManagedPackageServiceTest,StaticPackageValidatorTest,ManagedCallbacksTest,ManagedPlanningTest" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn -B -ntp -pl operator-examples/window-aggregation,operator-examples/period-aggregate,operator-examples/member-aggregation,execution-plan -am verify
python -B operator-examples/period-aggregate/package-operator.py
mvn -B -ntp -pl operator-examples/window-aggregation -am -Pwindow-pipeline test "-Dtest=WindowPipelineIT,ArchiveTest,WindowTest" "-Dsurefire.failIfNoSpecifiedTests=false"
Get-FileHash operator-examples/window-aggregation/target/packages/*.zip
```

## 独立预期与结果

- v2 参考程序按 local、external 各验证 12 个案例，按时均温各 17 行、迟到均温各 22 行。参考程序 16 个测试通过，含串泵、漏重抵消、错窗首差。新包只对照均温案例中的窗口行，不认领实时和外部回执行。
- 前置专项 81 项通过，依次为 PeriodAggregateTest 3、ManagedTimeHostTest 13、BranchTimelineTest 8、OperatorPlanAdmissionTest 10、ManagedPackageServiceTest 4、StaticPackageValidatorTest 35、ManagedCallbacksTest 6、ManagedPlanningTest 2。原一分钟包目录未改动，原宿主覆盖有限完整窗和尾窗、持续模式及重叠槽位。本次本机重打包 SHA-256 为 `807a25457ce3e73505d090cbf106e0c86f130db09fec3c4bd32a394b577acd57`，未宣称与历史安装原件字节一致。
- 定向 verify 于 17:13:05 通过 242 项，contracts 28、operator-sdk 18、contract-json 82、plugin-verifier 31、execution-plan 55、field-calculation 7、member-aggregation 11、window-aggregation 10。与前置专项测试有重叠。新增专项 11 项（含上述新增 10 项）全部通过，各轮通过记录的失败、错误、跳过均为 0。
- [专项日志摘录](replay.txt)中两个 ZIP 均 STATIC_OK。按时/迟到、两种来源、两种时钟、两种口径共 16 轮。每轮逐成员逐区间或样本数对照后再比组值，另加邻窗复测。来源为仓库冻结样本，未访问外部系统。

| 应有行为 | 实际断言 |
| --- | --- |
| 按时每泵样本等权 30、时间等权 28 | 样本 3/1，均值 20 与 40。保持 s1 [0,5)、t5 [5,9)、t9 [9,10)，P101 面积 160000，时长 10000 ms，均值 16，P102 全段 40。两种钟均为 30/28 |
| t5 第 12 秒才接管 | TIMELY 第 10 秒已结，迟到 1 条，P101 只含 s1 [0,9)、t9 [9,10)，均值 12，组值 26。STRICT 等到第 13 秒证明覆盖窗尾，t5 排在 t9 前，组值 28。两个样本口径都得 30，P101 样本数分别为 2 和 3 |
| 首窗与同刻边界 | 从 -4 秒中途启动跳过残窗。-5 秒的 60 到第 15 秒过期，三窗新增样本均 0、有效 10/5/0 秒。第 5 秒失效同刻有两次 20，零值与不同身份同值采样均计入，重复原样本不增加分母，旧窗均值 10，窗尾接替只进下一窗 |
| 真实宿主的邻窗与恢复 | 首窗关闭后送达业务时间恰为 10 秒的 P101=50，第二窗 P101 均值 50。P102 无新增，保持仅覆盖 5 秒，组参与 1/2 且无值。逐次在新旧宿主用同一候选和标记比较完整 Result，含输出、触发身份、动作、缓冲和状态 |
| 两层门槛 | 覆盖 5000/10000 满足 50%，4999 不满足。P102 半窗时默认无值，放宽到一台得 16，单泵覆盖门槛 50% 得 28。2/3 通过 66% 并拒绝 67%。全员未结束前不定稿 |
| [隔离回调](src/test/java/io/gewu/examples/window/WindowTest.java) | 4 秒与 8 秒截面不混用。同截至替换、撤回、恢复和最终依次输出 25、25、30、无值、25、25，同一身份修订 1 到 6。邻窗可以先完结，原窗迟交仍结算一次。低修订与重复重放不二次发出，同版异文拒绝 |
| [能力与反例](src/test/java/io/gewu/examples/window/ArchiveTest.java) | 两包隔离加载互不可见，丢弃候选重放输出与状态相同。旧单项能力报 MANAGED_COMBINATION_MISSING。时钟依据缺失分别报 RELIABLE_CUTOFF_REQUIRED、TRUSTED_PROGRESS_REQUIRED。字段/时钟/刷新不匹配、缺 TTL、快照输入、越界成员、无授权关系、摘要改变和同样本异文拒绝，状态超额报 MANAGED_STATE_BYTES_EXCEEDED 且旧帧保留 |

## 失败复盘和范围

首次编译回放夹具时 encodedBytes 签名误用 int，按 SDK 修为 long。首次精确包解析报 MANAGED_CALLBACK_REQUIRED，原因是工厂声明返回通用接口，改为各包具体 TimerAwareV2 实现后通过。对照 C87 公共字段时发现窗口边界必须为毫秒文本，已调整示例和 Schema，并用实际 ManagedRules 验证。加入第二窗时首次专项有 1 个错误，STRICT 的证明曾复用全局序号，真实时间线拒绝 INGRESS_CONTROL_ORDER。改为每设备每分区从 1 连续递增，原断言重跑。

变更只有新模块与父 POM 登记。采集侧为真实 Worker 时间宿主与分支时间线，内存确认交接、虚拟时钟。组端用原 SDK ManagedCallbacks 和实际包，显式把设备输出交给组键。未实测正式换键队列、注册安装、整图授权发布、数据库/Kafka/Redis 持久化和跨机恢复、代理、浏览器、容量或全仓 verify。不能以隔离回调证明正式交付。

同候选联调应按 [接线说明](README.md) 固定同一关系摘要、时间策略和精确包，从按设备的有序分支经可靠交接到组键。FE21 查验两层覆盖、贡献和迟到说明，C98、C101 复用两份输入和逐笔表复测真实交接积压、重启恢复、初始静默键及试算对照，检查终值只生效一次。等待协调端集成、远端回读和主线回归，议题保持开放。

提交代码时 Git 报共享 packed-refs.lock 已存在，未操作共享锁。回读分支和父提交均符合预期。推送前 git ls-remote 曾出现连接重置，另以 gh api 查询同名远端分支为空。
