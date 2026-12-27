# 固定窗口统计与同窗关联

`window-statistics` 逐设备汇总，`same-window` 按冻结机组清单关联，并对共同截面的合格成员等权计算。两者独立装包，运行只依赖公共 SDK。复用原 period-aggregate 的按键隔离、样本统计、定时结算思路，原一分钟算子、原钟和有限尾窗行为均保留。

从 platform 运行以下命令。默认验证在测试阶段从本轮编译的白名单类生成 `target/packages/{window-statistics,same-window}-1.0.0.zip` 以及摘要。使用 Java 17，按各自 ZIP 绑定 Planner 和 Factory。整模块 JAR 不能替代 ZIP。专项 profile 使用 service 的测试类路径，在 Spring Boot 重打包前运行。

```powershell
mvn -B -ntp -pl operator-examples/window-aggregation -am verify
mvn -B -ntp -pl operator-examples/window-aggregation -am -Pwindow-pipeline test "-Dtest=WindowPipelineIT" "-Dsurefire.failIfNoSpecifiedTests=false"
```

## 接线和配置

1. 输入映射按设备键隔离单个标量字段。按 [窗口示例](package/window-statistics.example.json) 生成 [输入契约](src/main/java/io/gewu/examples/window/WindowPlan.java)。`windowReading` 仅接收 APPEND，毫秒事件时间、稳定 sampleId、带字段含义和单位的 DECIMAL(30,6) value。GOOD 要求有效数值，BAD 表示明确失效。HELD 必须传原始独占截止 validUntil（INT64 毫秒），GOOD 要求晚于事件时间。不能混设备、按到达时刻刷新寿命或把过程快照当成新样本。
2. [配置约束](package/window-statistics.schema.json) 中 window 是毫秒基准窗，startMillis 和 endMillis 按计划公共协议传十进制文本。FIXED 按采样时刻左闭右开连续对齐，长度 1 毫秒到 24 小时。observedFromMillis 为冻结可靠观测起点，向上对齐取第一完整窗。窗前读数只可贡献仍有效的保持区间。业务时间与展示时区分开，样本按北京时间 10:00:00 作相对零点。
3. 采集分支必须使用 **ORDERED**，动作阶段为 **CLOSE_INTERVAL**。TIMELY 用可靠截止驱动 RUNTIME_CLOCK，STRICT 用可信进度驱动 EVENT_TIME。两包均要求 PORT_DISCOVERY_V1、KEYED_STATE_V1 和对应的 `MANAGED_CALLBACKS_V2.EVENT.{RUNTIME_CLOCK|EVENT_TIME}.VALUE` 组合。每个键由首次输入启动，静默键须由上游在首窗提供明确失效或初始化依据。没有任何报文的未知成员不能推定已结。启动后由单槽动作持续结算空窗，恢复沿用原状态与动作代次。
4. 统计结果经冻结关系从 devices 换键到 group，保留原 event.entityKey（设备）、UPSERT 身份和修订。关联的 current.businessKey 为组。按 [关联示例](package/same-window.example.json) 从上游复制整份窗口配置，另选 relation 和参与门槛，计划解析时逐字段核验。relation 指向具 readMembers 的 RELATION 资源，description.group 为组 ID，description.members 为成员 ID 到命中次数的对象。固定依赖校验内容摘要，调度端同时核对真实资产授权和换键关系。示例测试的两泵快照仅供回放。
5. 默认 refreshMillis 缺省或 0，仅发 FINAL。显式配置小于窗长的正整数间隔时同时发 UPDATE。上游的过程截面须有对应的进度或截止依据。输出以运行、节点、对象、定义和窗起确定 resultId，按 revision 整版替换。组端无二次倒计时，只有同窗、同截至的清单齐备才更新，成员明确不可用也算已结束。未齐备保留上一个共同截面，不能向下游补零。

## 成员明细及失败条件

- SAMPLES 按有效样本数求均值，minimumSamples 默认 1。HELD 的 segments 逐条给出原报 id、from、to 和 value。按下一条接替、显式失效、原截止和统计截至的最早者截断，count 只计窗内新增有效采样。coveragePercent 默认 100，分母为有效时长，为零时无均值。两种口径都保留 min、max、numerator 和 denominator，时间口径的极值只计正时长片段。普通瞬时值不作为可加用量发布。
- 组结果 members 是按设备排序的共同截面。默认全员，也可选 minimumMembers 或 memberPercent。participating / expected 与 partialCoverage 分别说明参与数和未全时覆盖数。等权均值用各成员原始分子分母运算，最终取 18 位小数。mean 为空时读取 reason 和 UNAVAILABLE，目标应识别不可用状态。只把授权所需字段投影给目标。
- 同一设备内样本重投按 sampleId 去重，冲突报错。跨已释放窗的重放由入口原位置与进度约束。组内低修订不回退、同版异文拒绝、已定稿不自动改写。保留未对齐的截面和最近连续完成窗，连续前沿之前的已释放结果只防重。交接丢失需要查原批，不能以缺员方式强制定稿。
- 这是有界的逐窗基准实现。单组最多 16 个成员，每个节点每键受管 VALUE 上限 16 KiB，含待用的成员和样本明细，实际可容纳数量取决于编码长度。超限整轮失败，不能截样或提前封窗。未开放滑动窗、日历窗、跨设备共同有效区间求交、区间用量、无依据超时定稿和无序直投。

包页面复用既有配置校验桥。工作台编辑、按权限呈现明细以及实际阶段间交接另行联调。详见[验证记录](verification.md)。
