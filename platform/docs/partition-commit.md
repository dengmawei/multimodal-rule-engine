# 分区恢复与可靠提交契约 v1

范围为单输入、按采样推进的逻辑分区。每次提交消费本阶段一个确定的输入区间，允许等待成员时没有输出。计时器、多输入向量和跨版本切换仍需各自的协议。本契约与既有事件时间帧并存，不改写历史帧。

[Java 契约](../execution-plan/src/main/java/io/gewu/platform/plan/PartitionCommit.java) · [双方样例](../build-verification/src/test/resources/partition-recovery/v1/lost-second.json) · [结果与回执](result-delivery.md) · [故障处置与复跑](../build-verification/partition-recovery.md)

[多阶段 Worker 交接与背压](stage-handoff/README.md)记录单机交接槽、来源与机组进度、进程中断和恢复对账。该运行目录只用于同机恢复，不能出具下文的控制服务确认。

[Kafka 分区提交与接管](partition-journal/README.md)记录控制服务事务日志、两次进程中断、响应丢失及双 Worker 换主。可按原帧引用对照源位置、分区进度、状态变化和待交付责任。

[机组状态恢复](point-recovery/README.md)记录 Redis 回退、从 Kafka 补齐已提交贡献、重启后接续采样、目标回执及缺帧暂停。

## 证据由谁提供

Worker 只生产候选帧。控制服务持有授权和分区头，核对权威提交记录后回答原帧查询，并为可恢复前缀中的帧出具确认。Redis 保存可重建的计算状态。输出适配器另向目标查证外部效果。收到候选、Redis 写入成功、来源读游标前移、目标返回 HTTP 成功码，均不能单独证明计算已可靠提交。

| 字段或记录 | 约束与含义 |
| --- | --- |
| `format` | 固定为 `partition-commit-v1`，与业务版本分开 |
| `Partition(spaceId, runScope, version, stageId, partitionId)` | 独立进度键。空间内一次业务运行的重启和接管沿用 runScope。version 指向不可变计划、资产绑定和状态编码。逻辑分区归属于阶段，独立于物理 Worker 和原始来源分区 |
| `Permit(partition, ownerEpoch, permitId)` | 控制服务按分区单调递增持有代次，初值至少 1。许可与当前持有者及租户授权绑定，失效即撤销。身份字段本身不授予权限 |
| `Authority(head, current)` | 写事务内的当前权威头和有效许可。过期、撤销、冻结或无权时 current 为空，拒绝新增写入。与旧代次相同的许可编号也不能跨代次使用 |
| `Boundary(partition, commitSeq, nextPosition, frameDigest)` | 分区边界。序号 0 标记控制服务固定的起点，摘要绑定初始材料。此后每帧递增 1。完整引用区分同序号的不同历史 |
| `predecessor, commitSeq` | 引用上一完整边界并声明本帧序号。首帧也要引用起点。禁止跳号、溢出、接错分支或隐式跨版本 |
| `Input(position, nextPosition, trigger, inputDigest)` | 本阶段读取区间左闭右开，起点等于前驱 nextPosition，终点严格递增。上游接管记录固定合法终点。trigger 沿用原采样，inputDigest 覆盖本阶段冻结的输入字节 |
| `deltaDigest, outbox` | 原状态增量的字节摘要及有序的[交付责任](result-delivery.md)。同一帧的责任必须同空间、同运行范围、同触发，effectId 不重复。无输出也要提交状态和位置 |
| `Lookup(requested, outcome)` | 针对原帧完整引用的查证答复。使用 COMMITTED、NOT_COMMITTED、UNKNOWN 三值，详见下表 |
| `Confirmation(frame, head)` | 控制服务查实该帧属于指定权威头的有效前缀，且截至该帧的恢复材料和清单可用。头改变时重新查证。相同或更大的序号本身不证明前缀归属 |
| `Checkpoint(at, snapshotDigest)` | 可验证的完整快照，绑定一个确定边界和原快照字节。检查点清单还须能定位此时的编码、输入切点及未结交付责任 |
| `Projection(applied, head)` | Redis 已原子应用的完整边界与本次恢复目标。状态应用序号 `appliedSeq = applied.commitSeq`，从完整引用派生，追平时两个边界完全相等 |

这里的记录是参与方交换和校验的值。只有控制服务可依据权威记录给出 Authority、Lookup、Confirmation 和历史材料清单。消费方必须先验证调用方和数据归属，不能接受 Worker 自报的授权、未提交结论或恢复证明。

## 提交和恢复

1. 控制服务按分区固定授权、前驱、输入区间和原始材料。Worker 使用该前驱对应的状态和冻结版本生成候选。按 `WorkerPreparationCodec.write` 写出紧凑 UTF-8 JSON，对整帧原字节取 SHA-256 得 frameDigest，摘要中包含写许可、前驱、输入、状态摘要和全部交付责任。以 `reference()` 的完整边界查原帧，保留原字节。展示用 JSON 的缩进不参与计算。
2. 在同一提交边界内，控制服务复核未撤销的原许可和当前头（`requireAppend`），核实输入、增量及输出材料可取且摘要一致，原子登记整帧、下一位置、状态恢复材料及待交付责任。材料可用受保护的不可变引用。头变化或许可过期时不能写入部分结果。重复请求查原记录，不再追加一次。旧持有者的迟到写入一律拒绝。
3. 失联后 Worker 停止调度受影响分区。控制服务按原引用查证，须能排除在途迟到提交才可判定未提交。确认已提交后，单独核实在约定故障域内可读取的连续前缀，再允许恢复和派发。已经提交但恢复材料缺失时保留原责任，禁止重算覆盖。
4. 控制服务核实 Redis 镜像所属边界及摘要。缺失、领先、异分支或无法核实时，隔离该镜像，从有效的原检查点重建。用 `Checkpoint.load` 核对检查点，逐帧用 `Projection.next` 校验确认、前驱、帧摘要和增量原文。每步将状态和应用边界原子更新，失败保留上一步。补齐过程中不调算子、不再生成输出、不向目标发送请求。
5. 追平后重新核对最新头和当前授权，再从本阶段 nextPosition 接续。发生接管时，控制服务先隔离旧持有者，查清原提交并固定可继承的完整边界，再发新许可。旧授权不能借查询结果复活。其他阶段依自己的已接管输入和前驱推进，依赖此分区未确定输出的下游等待相应输入。

| 原帧查询结果 | Worker 动作 | 允许继续的条件 |
| --- | --- | --- |
| UNKNOWN，包括超时、查询不可用、仅暂时查无记录 | PAUSE_AND_QUERY，保留输入和候选，继续查原引用 | 取得终局证据前不重做、不推进、不派发该帧 |
| NOT_COMMITTED，已排除原请求继续落地 | REDO_ORIGINAL | 许可仍有效、权威头和已应用状态均为原前驱、原输入区间与触发及重算摘要都匹配。任一失败则停下，由控制服务重新核实或接管 |
| COMMITTED | RESTORE_COMMITTED，核对原帧与恢复前缀 | 恢复材料完整并追平当前头后接续，永不因 Redis 落后或目标未确认重做已提交帧 |

## G1 的一次中断

样例将 100～103 映射为模拟来源偏移 700～703。均温阶段从 20 开始，100 缺成员也提交第 1 帧。102 产生 30 ℃ 时消费 [22, 23)，其前驱为第 2 帧，本帧序号 3。另一个阶段可从 900 开始，它的下一位置不能取 23。

若权威头已到第 4 帧而 Redis 只完成第 1 帧，先应用第 2 帧。缺第 3 帧时停在第 2 帧、下一位置 22。第 4 帧的最新读数不能代替第 3 帧的状态。原材料补齐后依次应用 3、4，下一位置为 24。已提交的第 3 帧和原交付责任始终保留。控制服务在有可验证后继检查点且未结交付、查证及重放责任均有材料覆盖前，不得回收唯一副本。
