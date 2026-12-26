# 万台实时均温单规则容量

**[双目标批量交付基准](batch/README.md) · [流水处理与连续交付复测](pipeline/README.md)**。以下保留逐笔交付的历史结果。

[#121](https://github.com/dengmawei/multimodal-rule-engine/issues/121) · 2026-12-26 北京时间 · [受测提交 9e51c92](https://github.com/dengmawei/multimodal-rule-engine/commit/9e51c92cf80d06c269538966a111775622dc701b) · [环境、计量口径和复跑](protocol.md)

**一小时取证完成，端到端未达到每秒 5,000 条。** 17:35:57 至 18:35:57，Kafka 收到 18,000,000 条。预热已填满所有机组，每条都应向 A 和 B 各输出一次。一小时内各确认 71,703 条，平均 19.92 条/秒。冷却 30 秒后每端仍差 17,927,762 条，其中 17,927,700 条尚未提交，62 条已提交待交付。不能据此认定数据已丢失。测试到此截止，未实测排空时间。

## 逐目标结果

[原始发送和积压曲线](hour/curve.csv) · [每批耗时](hour/batches.csv) · [逐笔确认 CSV 压缩包](hour/receipts.csv.gz) · [入口延时直方图](hour/broker.csv) · [末端读数](hour/end.json) · [复核摘要](hour/summary.json)

| 目标 | 一小时应发 | 截止确认 | 冷却后生效 / 确认 | 未知 / 暂停 | 发送至提交 P99 | 提交至确认 P99 | 发送至确认 P99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| A | 18,000,000 | 71,703 | 72,238 / 72,238 | 0 / 0 | 3,574.366 s | 4.981 s | 3,575.148 s |
| B | 18,000,000 | 71,703 | 72,238 / 72,238 | 0 / 0 | 3,574.366 s | 4.997 s | 3,575.163 s |

**仅统计已确认子集。** 两端合计 144,476 条确认的组、均温、来源位置、效果身份、收据号和阶段时序均通过离线复算。不同阶段的 P99 不能相加。绝大多数输入到截止仍未确认，全量端到端 P99 无法给出。入口发送到 Kafka 回调 P99 落在 [17,18) ms。最后一条在起发后 3,599.997992 秒调用发送，末端偏移 18,010,000 含预热 10,000 条。计量期 value 共 1,402,002,000 字节。

| 起发后 | Kafka 确认 | 输入提交 | 未提交 | A 确认 | B 确认 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 10 分钟 | 3,000,000 | 11,800 | 2,988,200 | 11,768 | 11,768 |
| 20 分钟 | 6,000,000 | 23,900 | 5,976,100 | 23,891 | 23,891 |
| 30 分钟 | 9,000,000 | 35,900 | 8,964,100 | 35,858 | 35,858 |
| 40 分钟 | 11,999,950 | 47,800 | 11,952,150 | 47,781 | 47,781 |
| 50 分钟 | 15,000,000 | 60,000 | 14,940,000 | 59,917 | 59,917 |
| 60 分钟 | 18,000,000 | 71,800 | 17,928,200 | 71,703 | 71,703 |
| 停发后末读 | 18,000,000 | 72,300 | 17,927,700 | 72,238 | 72,238 |

**受限阶段是逐笔交付。** 723 批的计算及组装累计 7.824 秒，提交累计 26.270 秒，交付与回执核验累计 3,595.749 秒，占三项之和的 99.06%。每批 100 条，三个阶段的批级 P99 分别为 18.087 ms、49.699 ms、5,682.054 ms。每端至多有一笔在途，每对都要完成原尝试预留、回环 HTTP、确认落日志和核账才继续，驱动又等一批交付完成才计算下一批。因此积压集中在提交前，不能把这段时间都归给均温算子或外部 HTTP。单分区、同步驱动的结果不能外推到多 Worker 部署。

[环境](hour/environment.json)为 Windows 11 x64 26300、Ryzen 7 PRO 4750U、8 核 16 线程、可见物理内存 15.37 GiB、Java 17.0.19。探针堆上限 2 GiB、可见 4 个处理器，Kafka 4.1.2 堆上限 384 MiB。[主机采样](hour/host.csv)整机 CPU 平均 11.27%，探针和 broker 子进程 RSS 峰值分别 687、476 MiB。同机换版进程重叠采样 0。独立进程和数据卷使用同一台主机，其他桌面活动未隔离。[预热](hour/start.json)约 8.90 秒，含 1 秒间隔。[事务状态段](hour/broker.json)设为 512 MiB，事务日志采样最高 165,690,643 字节。

## 热点、诊断与隔离试算

完成一小时主测后，四档各用新进程重新预热，发送 90 秒，再冷却 10 秒。每档计划与 Kafka 实收均为 450,000 条，每个目标各应收到 450,000 笔。下表斜线左为 A，右为 B。末读两端计数相同，差额按单端列示。均值、效果身份和回执号均已复算，未发现回执未知或暂停。

| 档位和明细 | 截止确认 A / B | 末读提交 | 末读每端确认 | 每端差额 | 已确认端到端 P99 秒 A / B | 整机 CPU 均值 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| [均匀](steady/summary.json) | 1,435 / 1,435 | 1,600 | 1,600 | 448,400 | 98.755 / 98.767 | 61.25% |
| [同键](hot/summary.json) | 1,513 / 1,513 | 1,700 | 1,675 | 448,325 | 98.697 / 98.712 | 71.07% |
| [诊断](diagnosis/summary.json) | 1,412 / 1,412 | 1,600 | 1,574 | 448,426 | 98.766 / 98.782 | 66.09% |
| [试算](trial/summary.json) | 1,451 / 1,450 | 1,700 | 1,615 | 448,385 | 98.695 / 98.710 | 51.22% |

- [热点](hot/batches.csv)全部命中同一个机组键，100 台轮转。[均匀](steady/batches.csv)则在 100 组间轮转。平均每批计算及组装 26.36 ms 对 30.23 ms，差 −3.87 ms。固定 G0 的设备号更短，原文总量从 35,050,050 降至 34,155,000 字节。
- [诊断帧与原批读取](diagnosis/batches.csv)每批一次，共 16 次，平均增加 11.683 ms，中位 6.546 ms，首次 81.116 ms。相比均匀档，这轮 90 秒内每端少确认 23 笔。
- [隔离均温回放](trial/batches.csv)每批新建状态，独立重放一组 100 条，共 17 次，平均增加 1.227 ms，中位 1.163 ms，最大 1.572 ms。90 秒内 A、B 分别多确认 16、15 笔。两端收据完成时刻可跨过截止线。
- 每档仅一轮，均无换版进程重叠，整机 CPU 负载差异明显。交付阶段每轮累计都超过 98 秒。只能将 extraUs 归为探针直接计量的额外成本。不能把吞吐差归因于单个变量，不能据此宣称热点或试算有加速效果。

## 依赖联调

[#113 正式发布](https://github.com/dengmawei/multimodal-rule-engine/issues/113)、[#114 运行诊断](https://github.com/dengmawei/multimodal-rule-engine/issues/114) 已关闭。另同步了 [#120 换版](https://github.com/dengmawei/multimodal-rule-engine/issues/120) 经 #122 合入的控制与 Worker 改动。在 [ddaa2ac](https://github.com/dengmawei/multimodal-rule-engine/commit/ddaa2acd2956e80e05091bcd657adc0d39cea467) 先后使用两套全新回环 MySQL 8.0.46、Kafka 4.1.2、实际 Worker 和 Chrome，执行 [pressure_release.py](../../build-support/local-integration/pressure_release.py) 普通模式和换版模式。两轮各执行包、控制、工作台、资产迁移 20、45、7、9 份，每轮 24 次越库操作按预期拒绝。两泵输入为合成报文，身份、授权、包材料和部分传输为夹具。下列接口、控制库、Worker 及目标证据与万台负载分开。

- [发布、启动、停止](release/release.json) 都已确认。P101、P102 各有三次[正式点更新](release/points.json)，[归档端](release/archive.json)六次、[通知端](release/notify.json)四次生效。[响应丢失后的 GET](release/lookup.json)使用原效果和原尝试。
- [已提交批的六次取样](release/confirmed-samples.json)与原始输入逐条一致。只读概况不返回原值，指定事件才读取原批。[Chrome 报告](release/trial.png)和[两版结果](release/trial.json)显示 R1 通过，R2 因刻意改写归档字段而有两项预期不符。[试算前后](release/isolation.json)六阶段边界相同，点值未变，HTTP 请求未增加。
- [换版](transfer/activate-submit.json)发生响应丢失后，[原命令查证](transfer/activate-query.json)返回同一决定，[12 个旧许可](transfer/fenced.json)被隔离。[未知交付](transfer/unknown.json)先阻断回退。核对[归档](transfer/archive-requests.json)、[通知](transfer/notify-requests.json)和[回退收据](transfer/rollback-submit.json)，六个阶段均从 p0 的 54 和 p1 的 38 接续。[回退页面](transfer/rollback-confirmed.png)、[独立订阅](transfer/subscription.json)、[结算](transfer/settled.json)及[并发停止](transfer/commands.json)由同轮导出。

## 失败轮次和限制

| 轮次 | 可复查的事实 | 处理 |
| --- | --- | --- |
| [短测](interrupted/preflight/failure.txt) | 单目标 1 KiB 额度容不下 100 个结果，DELIVERY_BATCH_TOO_LARGE | 仅在压测夹具明确设为每端 100 笔、64 KiB，保留拒绝检查 |
| 同机非独占 | [均匀](overlap/steady/summary.json)、[热点](overlap/hot/summary.json)、[诊断](overlap/diagnosis/summary.json)、[试算](overlap/trial/summary.json) 有其他工作区进程重叠 | 只作排查。早期主机采样周期不同，热点轮运行中调整过进程识别脚本，具体摘要见各轮 environment.json。正式五档在换版联调结束后重跑 |
| [首次长测](interrupted/curve.csv) | 16:49:26 报 [KAFKA_STORAGE_ERROR](interrupted/failure.txt)，末读入口 11,427,200、提交 45,900、每端确认 45,838 | 回执等待超时，保留[确认明细](interrupted/receipts.csv.gz)，未完成冷却和终态查证 |
| [入口 LZ4](interrupted/compressed/curve.csv) | 17:30:22 再报[存储错误](interrupted/compressed/failure.txt)，末读入口 11,352,350、提交 45,900、每端确认 45,829 | 保留[确认明细](interrupted/compressed/receipts.csv.gz)。仅缩小来源体积未解决，前两轮 broker 缺少有效日志实现，无法直接确定服务端根因 |
| [1 MiB 小段复现](interrupted/roll/host.csv) | [broker 原始错误节选](interrupted/roll/failure.txt)显示事务状态分区在偏移 5509 滚段，清理时 Windows 拒绝把占用中的 timeindex.cleaned 改为 timeindex.swap，broker 关闭日志目录 | 使用 slf4j-jdk14 1.7.36 补齐服务端日志。早先尝试 384 KiB 低于最小 1 MiB，被 Kafka 拒绝，未进入计量。正式独占夹具使用 512 MiB，未关闭清理或调整服务默认值 |

中断轮次按最后一次可观察确认量记录。在途尝试的最终状态未知，禁止将其认定为未生效或补发。原始曲线的 final 行只表示驱动末读，缺少 end.json 的记录不参与达标判断。实际滚段、持续清理与恢复需在目标部署文件系统复测。

## 影响范围与交接

本次改动仅涉及 build-support 脚本、Worker 测试夹具与取证目录。普通测试保留无参 broker 启动。未改生产服务、库表、配置、权限、提交协议或重试策略。联调基于合入 #122 后的同一生产代码，容量夹具的滚段参数只用于后续压测。首次并行构建出现服务 JAR 尚未就绪，串行全量验证通过。前端构建、212 项单测及两轮浏览器联调通过。另有 7 项离线反例与口径测试，归档按相同脚本回读。未复跑完整代理、跨主机、真实厂商目标、多副本、服务崩溃或多规则稳定性。

后续 C58 可从[提交与交付的批级时间表](hour/batches.csv)开始，分开测量计算与交付调度、目标间相互等待及 Kafka 预留/回执事务。保持同键顺序、每个目标的交付责任和未知先查原尝试，先复测停发后的追平与存储清理，再判断扩大并发的收益。当前只完成单规则基础工程取证，不能作为放量依据。
