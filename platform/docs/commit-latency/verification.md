# 失败路径与证据边界

## 实际检验

代码 `83a842a8a651b66b2b6186899f465bcbeed4ba23`。本机真实 Kafka 4.1.2 单节点，外部 HTTP 用本机接收夹具，控制许可由测试提供。[原路径事务记录](journal-evidence.txt)与[复用路径事务记录](journal-reuse-evidence.txt)分别来自 KafkaBatchLogIT 的两次独立运行，仅统一文本换行。逐项结果如下。

| 范围及预期 | 实际结果 |
| --- | --- |
| C74 已提交、未提交与未知证明不能混用。旧计时器不得丢失事件时间语义 | RuntimeCommitVectorTest、RuntimeSamplingVectorTest、RuntimeWindowVectorTest、RuntimeWindowTest 共 14 项和旧 SamplingCommitTest 6 项通过 |
| 新写法应保持原字节，伪造摘要不能进入恢复 | PartitionJournalTest 用状态批、带双端输出和下游交接的两步批、定时删除批逐字节比对旧帧，完整回读相同，异批头被拒绝。前驱错位、输入撤权、切换屏障、重复提交、版本续写测试通过 |
| 事务响应未知不能派发或发起新的未决批 | 两轮 KafkaBatchLogIT 的代次 1 在 send 后、commit 前退出 73。代次 2 回读为 NOT_COMMITTED。代次 2 提交成功后注入响应丢失，当次原引用查证为 UNKNOWN，再提交被拒。代次 3 确认原尝试已提交 |
| 换权必须隔离旧生产者，旧读法可恢复新编码 | 两轮均先拒绝错误主题 ID。复用轮只在代次 3、4 开启优化。代次 3 发送后被新许可隔离，broker 抛 ProducerFencedException。代次 4 查旧尝试为 NOT_COMMITTED，同批重复提交只新增一笔，代次 5 用默认路径恢复。两轮 read_committed 只见 state、timeout、winner，末序号 3、阶段位置 24，winner 摘要相同 |
| 单未决批、目标额度、重放和原效果不变 | PartitionSchedulerTest 12 项、DeliveryBlockTest 1 项、HttpDeliveryTest 13 项通过。HttpDeliveryIT 4 项含两种交付编码的已预留换权、超时隔离与查证、连续事务回放。完整双端实效另按计量输入逐项复算 |

[专项测试](final-selected.txt)共 60 项，含真实 Kafka 的 6 项，零失败、错误和跳过。15:12:04 [全量 Maven verify](final-verify.txt) 的 23 个模块全部成功，1,049 项测试零失败、错误和跳过，含 8 项工程检查。复核 contracts、contract-json、execution-plan 和 worker-service 构建指纹，均与计时环境一致。两份文本从本机构建日志提取测试计数和构建摘要。Python 独立历史复算 8 项、校准 6 项、核账及阶段反例 12 项全部通过。四组 C73 校准原表重建成功。构建、计时、持久化和离线核账各有独立口径，重复用例不累加。

## 未纳入四轮比较的记录

- [10 秒干扰轮](excluded/diagnosis/summary.json)在开工基线上加计时，未提交时执行，按环境中的 classes 和 inputs 指纹定位。500 批中计算日志编解码合计 7.322 秒，批引用和内存帧校验合计 1.848 秒，等前批及检查合计 11.192 秒。40 个重叠采样点，标记 smoke。此版的 poll 包括预热后的等待，rotation 列还含每批切段条件检查开销。仅用于定位重复编码。
- 09:25 至 09:34 独占时段因 Orca 重启中断。[上午旧路径轮](excluded/morning-before/summary.json)有最终标记，完整核账通过，截止共同确认 299,800，冷却后各 300,000。对应的[优化轮](excluded/interrupted-reuse/curve.csv)末条是第 79 秒冷却采样，缺 final、end.json、供给原表和退出证明，原核账器因缺 end.json 返回 1。即使末条已显示两端 300,000 也不计成功。回退和复开均未启动。整组另列，未把上午旧路径与下午优化配对。
- 上午本机目录为 `platform/target/diagnosis`、`platform/target/before`、`platform/target/reuse`。中断轮[文件清单](excluded/interrupted-reuse/files.json)包含原文件字节数和摘要。残留临时卷留在本工作区，未重用。复测前检查到 14:55:25 启动的 Java 进程不属于本工作区，未对它做任何操作。15:00 再查并发数为零。

## 后续

C84 可从同一 v1 事务前缀与原引用验证检查点恢复。C86 接入时仍须每分区一个未决批，禁止并发推进同一前驱。集成候选需由协调端记录实际 SHA 并复跑[同版本开关对照及专项](protocol.md)，检查变更涉及的宿主、交付与恢复路径。正式小时、服务集群、外部目标持久化与跨段接管未在本轮签收。
