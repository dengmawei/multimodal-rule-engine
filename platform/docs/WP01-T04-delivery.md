# WP01-T04 交付记录

日期：2026-11-26。依据开工清单 V0.3 §5.5、SDK 专题 §5.2/§6.2/§7.1，以及用户明确确认的 T04-D1、T04-D2。

## 1. 本轮实际交付

- 沿原签名补齐真实 Planner/Factory 公共类型闭包：事件/端口、规划结果、固定资源上下文、状态声明和业务回调接口；没有空壳 Worker 或假的状态实现。
- 精确空间＋包摘要可信许可，默认拒绝；原材料只读快照及 T03 复用，实际 profile 不匹配拒绝。
- 独立 `plugin-verifier` 模块和三 JAR 运行目录；不携带管理服务或存储框架类路径。
- 真实子 JVM 的类型来源/方法检查、初始化与无参构造；插件 TCCL、私有资源发现、加载器关闭及新增线程观察。
- 进程请求、结果和凭据绑定 attempt/space/原包摘要/SDK摘要/profile摘要；有界 Wire 修订2。不会通过 stdout 接受成功信号。
- 查询原进程、重复启动幂等、取消、截止保护、PID＋启动时间核对、协调者真实 JVM 退出后重新接管；未知终结保留材料。
- 本地 Session 清理与读流占用；清理中断后保留已取得的真实终结观察；取消晚于完成不覆盖原结果。

详细接口、运行拓扑及限制见 [T04实施说明](WP01-T04-entry-validation.md)。本轮没有数据库/对象存储写入、生产调用或中间件安装。

## 2. 决策状态

| 项目 | 状态及依据 |
|---|---|
| K2b / T04-D1 | U：用户接受内部审核可信插件、精确许可、独立 JVM；明确不接纳不可信插件 |
| T04-D2 | U：用户接受原 Planner/Factory 签名；只检查/初始化/构造，不执行业务方法；不增加入口 close |
| Java17、双业务服务、Vue3及既有存储方向 | 沿用已确认方向，本轮未重新选型 |
| 新增公共接口细节 | 真实编码的首批候选闭包；不代表全部 SDK、时间 profile 或恢复兼容已冻结 |
| K5、K3b、生产认证 | 保留原状态；T04不替其批准 |

## 3. 验收映射及证明范围

下列后缀是 T04 子项，不重编号或宣称父场景全部通过。

| 原验收/新增后缀 | 实际验证 | 证据范围 |
|---|---|---|
| A01-S12-01-WP01-05-T04-01 | 真 SPI 签名、状态/端口/资源声明不变量 | E01/E12；EntryClosureTest、PlanningContractsTest、EventContractsTest |
| A01-S12-01-WP01-05-T04-02 | 同摘要静态材料→真实隔离构造；默认拒绝、不同 profile 拒绝 | E01/E12；MaterialPreparationTest、TrustedPluginPolicyTest、ControlledEntryValidationTest |
| A01-S12-01-WP01-05-T04-03 | SPI不符、构造异常、JAR改变、线程泄漏、私有资源TCCL | E01/E12、V02；VerifierProcessTest，均使用真实 JAR/class |
| A20-S12-02-WP01-01-T04-01 | 同请求重查原进程、无限构造截止、取消、启动失败、完成后迟到取消 | E12、V02；ProcessSupervisorTest |
| A20-S12-02-WP01-01-T04-02 | 确认终结后才清理、清理部分完成重试、不把退出码未知当PASS | E12；ProcessSupervisorTest、ControlledEntryValidationTest |
| MS01-T04-local-process | 协调者 JVM 真实 halt 后，另一个监督器按持久 PID/start 接管并取消原子 JVM | E12；SupervisorCrashFixture；仅本地适配故障域，不是两服务/数据库安装协调验收 |
| A01-S12-01-WP01-05-T04-artifact | 用实际 runtime 三 JAR 构造编译的插件；双服务与Java17制品检查保持 | E12；VerifierArtifactIT、ArtifactsIT |

未调用 `validateConfig/resolve/create/onEvent` 的测试夹具在这些方法中直接抛出异常；正常验证仍通过，证明本次没有依赖业务执行来验证构造。这个结论不等于业务方法正确。

## 4. 审查与验证记录

只读代码审查发现并修复：TCCL 未设置、静态材料跨 profile 复用。审查已复核调用点和请求/结果绑定。开发过程另修复迟到取消覆盖完成、清理中断丢失终结观察等问题。

| 内容 | 失败复现 | 修复验证 |
|---|---|---|
| 迟到cancel改写完成 | 22-terminal-cancel-red.log | 23-terminal-cancel-green.log及最终全量 |
| OS启动失败及部分清理 | 24-launch-cleanup-red.log、25-cleanup-red.log | 26-launch-cleanup-green.log及最终全量 |
| TCCL私有资源不可见 | 27-tccl-red.log | 29-review-green.log及最终全量 |
| 更严格class限额被绕过 | 28-profile-red.log | 29-review-green.log及最终全量 |

全部日志位于 `platform/evidence/t04/`。早期编译错误和预期红测保留为修正过程；不得拿其中的通过子集代替最终 reactor 结果。`30-final-verify.log` 存在制品测试局部变量命名冲突导致的编译失败，已经修正；最终结果以随后成功的完整验证记录为准。

最终完整构建、统计和制品结果见下一节；红测及中间失败不作为最终判定依据。

## 5. 完整验证结果

`platform/evidence/t04/31-final-verify.log`：**BUILD SUCCESS，8个reactor项目全部SUCCESS；161项测试，0失败、0错误、0跳过**。使用已确认Java17/Maven及项目settings执行完整 `mvn verify`，未跳过失败测试或关闭兼容检查。

- `test-summary.json` 从本次日志逐测试类汇总；没有计入T02 target中历史外部集成XML。
- 两个业务应用制品、公共依赖/SQL边界、真实子进程及独立runtime制品检查均在本轮执行。
- 结束后检查：VerifierMain / SupervisorCrashFixture 存活进程为0。
- 使用仓库外配置中的实际凭据值扫描源码、文档和证据：3个敏感值、0命中；未输出凭据内容。
- 本轮没有执行 `t02-external`，也未将普通verify冒充真实MySQL/MinIO安装集成验收。

## 6. 退出与 T05 交接边界

本次完成的是 **T04内部验证器及本地进程/材料闭环**。安装 AVAILABLE、原安装操作查询、DB审计和跨服务引用接续尚未实现；不将 T04 测试通过解释为安装闭环或 WP01 完成。

T05必须：

1. 在检查前持久化安装状态、attempt、权限/审计与精确绑定。
2. 取得 T02 稳定原材料用途引用，协调者持有整个验证期限；不把读取流的短期占用当作完整 attempt 保护。
3. 持久保存宿主和本地目录定位，准备与运行目录放在同一明确拥有的 attempt 根下，分别管理；协调者故障后的准备材料回收不能靠扫描任意临时目录猜测归属。
4. 对报告、终结和目录代次分别裁决。迟到、旧attempt、profile/摘要不匹配、退出码未知不能登记AVAILABLE。
5. 持久记录结果后再释放本地Session及DB用途；存活未知或宿主不可达时保留责任。
6. 接通真实两服务、MySQL、MinIO后完成对应B1/MS01集成验证；本次未重跑T02外部profile，既有外部验证只是历史证据。

不可信代码、OS级网络/文件沙箱、任意外部副作用证明、业务Planner/Worker、页面及状态恢复均不在本次交付范围。资源观察不等于证明任意代码无副作用。

两项用户确认已足够继续当前范围，无需再次确认同一信任或入口边界。后续按既有持续推进授权衔接T05；真正的新实质决策再集中列出。
