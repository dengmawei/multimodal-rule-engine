# 组合负载与故障核账

[任务 #124](https://github.com/dengmawei/multimodal-rule-engine/issues/124) · [总验收 #125](https://github.com/dengmawei/multimodal-rule-engine/issues/125) · [驱动](../../build-support/local-integration/mixed_capacity.py) · [Worker 探针](../../build-support/local-integration/MixedCapacity.java) · [复算](../../build-support/local-integration/mixed_report.py)

## 一小时实测

**输入达到每秒 5,000 条，双端持续交付未达标。** 2026-12-26 北京时间 22:21:00 至 23:21:00，候选 [516509e](https://github.com/dengmawei/multimodal-rule-engine/commit/516509ed2f66a39b6ee2f8a156ac0af6088c38b7)，含主线 #129 与 #131。Kafka 实收 18,000,000 条，最后一次发出在 3,599.995633 秒，逐秒采样最大发送落后 130 条。[五档对照和预检复盘](comparison.md)单列。

![A、B 每 30 秒的确认速率](mixed/rates.svg)

| 经过时间 | A 确认 | A 条/秒 | B 确认 | B 条/秒 | 轮询 P99 ms（A / B） |
|---|---:|---:|---:|---:|---:|
| 0–20 分钟，正常 | 70,960 | 59.133 | 70,880 | 59.067 | 40.903 / 43.446 |
| 20–40 分钟，B 慢 | 5,240 | 4.367 | 5,226 | 4.355 | 16.367 / 234.338 |
| 40–60 分钟，恢复 | 70,919 | 59.099 | 70,934 | 59.112 | 41.391 / 43.391 |
| 停发后 30 秒 | 21 | — | 100 | — | 39.911 / 31.460 |

**B 变慢使 A 的确认速率下降 92.62%。** A 自己的轮询 P99 反而缩短。慢段 1,200 个定时读数中，1,196 次 B 已提交未确认超过 80 条，容不下下一批 20 条。1,115 次 A 已清空当前责任。单端在途槽独立，但批次同时产生两端责任，B 的可用额度限制新批提交。恢复后 A 回到正常速率的 99.94%，仍无法追平输入。该结果只适用于此处的逐笔端点、单分区和调度方式。

**回执丢失只查原尝试。** B 对来源位置 70,873 的效果已登记，1,200.216248 秒 PUT 返回未知。原尝试 GET 在 1,200.667531 秒确认同一回执 saved-B-70882。全轮只有这一次查询，没有重复 PUT。每笔都按来源、点、值、目标、绑定、效果 ID 和尝试 ID 复算。原件见 [A 明细](mixed/A.csv.gz)、[B 明细](mixed/B.csv.gz)、[逐秒曲线](mixed/curve.csv)、[提交记录](mixed/batches.csv)、[复算结果](mixed/summary.json)。

| 每个目标的账目 | A | B |
|---|---:|---:|
| 一小时应发 | 18,000,000 | 18,000,000 |
| 严格截止确认 | 147,119 | 147,040 |
| 截止已提交未确认 | 21 | 100 |
| 冷却后生效 / 确认 | 147,140 / 147,140 | 147,140 / 147,140 |
| 冷却后未知 / 待交付 | 0 / 0 | 0 / 0 |
| 冷却后缺口，全部为未提交输入 | 17,852,860 | 17,852,860 |

阶段按请求完成时刻划分。3,600 秒采样实际在 3,600.010512 秒，此时两端各多确认 1 笔。各端最后一次确认在停发后 0.314801 秒和 1.554871 秒。高压状态规则和跨规则订阅最终都接管了主规则已提交的 147,140 条。按来源位置看，已处理前缀均属于最早 20 分钟的输入，后两段各 600 万条计划输入仍未处理。没有证据将积压判为丢失，亦未验证排完整个来源。恢复段已确认子集从发送到确认 P99 仍约 3,559 秒，全量 P99 未知。

### 持久化、异常与交接

- [归档读回](mixed/archive.json)与[会话状态](mixed/backup-status.json)独立核实。截止采样备份组下一位置 387,482，末读 391,130，ClickHouse 连续前缀 391,194 行。末批 64 行已写未确认，另有 17,608,806 条未落表。停止后复读全表两次，字节、位置和摘要一致。备份落后不计入目标缺口。
- [异常摘录](mixed/exceptions.txt)保留主消费端 22:33:20、23:12:27 两次抓取断连，后续读到连续位置并成功提交。23:21:30 停机中断备份消费线程时有协调器与拉取器关闭报错。未将断连当作成功，也未主张关闭全程无异常。独占进程已回收。
- [换权记录](mixed/transfer.json)显示 V7 到 V8 在位置 20 继承 40 项责任。可对照[正常](mixed/diagnosis-normal.json)、[慢端](mixed/diagnosis-slow.json)、[恢复](mixed/diagnosis-recovery.json)与[冷却](mixed/diagnosis-cooldown.json)的诊断快照。三个上游任务均已关闭，本轮复核具体影响面。整组换权及双模式代理由 [#120](https://github.com/dengmawei/multimodal-rule-engine/issues/120)、[#123](https://github.com/dengmawei/multimodal-rule-engine/issues/123)另行取证。
- [环境与摘要](mixed/environment.json)、[起发参数](mixed/start.json)、[主机曲线](mixed/host.csv)、[末读](mixed/end.json)。Windows 11 26300、Ryzen 7 PRO 4750U，8 核 16 线程，15.37 GiB，Java 17.0.19。探针 4 GiB 堆上限、可见 4 个处理器，Kafka 堆上限 384 MiB，事务状态日志段 512 MiB。ClickHouse 25.3.6.56 运行在两虚拟 CPU、2600 MiB 内存的 QEMU 临时 Linux 实例。主机 CPU 均值 31.66%，探针与 broker RSS 峰值 1,853、486 MiB。未检出同机两项联验并跑，未隔离其他桌面活动。
- [构建摘录](verify.txt)为 0f5a09b 的 23 个模块、967 项测试，失败、错误、跳过均为 0。到 516509e 仅调整测试启动器的小时轮堆上限。未修改生产实现、DDL 或部署配置。交给 #125 的结论为组合取证及故障核账完成，稳态交付容量不足。生产准入仍需在部署拓扑复核目标额度策略、真实端点及备份吞吐，补测长积压恢复、进程故障与多分区并行。候选改变时须按变更范围重测。

## 运行边界

独占本机单节点 Kafka 4.1.2、单分区来源、三个独占事务日志、两个独立回环 HTTP 端。每轮从空主题、空账本开始。备份使用临时 ClickHouse、新建随机测试库及[原表结构](../../worker-service/src/main/resources/db/clickhouse/raw_kafka_message.sql)。不接入已有 broker，不共享授权库。测试进程结束后回收独占 Kafka 卷，完成核账后销毁测试虚机。只有受控压测进程持有临时凭据。禁止上传原始工作目录。

- **受控输入及规则**。每 10 ms 发送 50 条，单独的生产线程按单调时钟推进，Kafka 开启幂等、acks=all、LZ4。位置 i 的入口压力为 180 + i mod 17，出口压力再加 50 + i mod 71。两泵常规交替，热点档每十条首条给 2 号，其余给 1 号。主规则逐报相减，每个位置对 A、B 各有一个预期效果。第二条规则独立记录出口压力 ≥ 280 的状态。规则算术、授权、许可签发、点发布编码及调度由测试宿主提供。未执行 Planner 冻结发布或整套算子包。
- **真实调用**。Worker 的 PartitionJournal、KafkaBatchLog、PointStream、PointSubscription、HttpDelivery、HttpTarget 和 KafkaRawBackup 真实运行。订阅每批对两个点分别读回位置、值和交接内容。每端 100 条、1024 字节上限，一次一个在途请求。每次提交 20 条，两端都能容纳整批才继续。A、B 可独立完成请求，但共同受整批提交额度限制。目标在内存中按效果身份去重，PUT、GET、原尝试、内容摘要及回执逐笔核对。未验证目标进程崩溃后持久性。
- **关联路径**。[#51](../raw-backup/verification.md) 的独立备份组按真实主题身份读取，通过 Admin 获取位点。停机后按顺序核验归档前缀每条原文，最后一个批次可能写入但尚未提交，最多 64 条，另列差额。[#120](../sampling/transfer) 的换权在首批提交后、HTTP 领取前进行，核对 40 项责任、原头、旧许可拒绝和换代后原订阅续读。[#114](https://github.com/dengmawei/multimodal-rule-engine/issues/114) 使用已提交头和两个原目标状态构造并读回限时诊断帧，确认读取不推进头。仅覆盖 Worker 单分区与诊断契约，未重演控制端整组决策、跨机接管、授权撤销、浏览器和代理。
- **独立账目**。实收减去已提交为未计算。各端已提交减去唯一 PUT 效果为已计算未生效。两项之和等于各端效果缺口。原尝试 GET 只能确认已有实效，不增加效果数。未确认数另从交付账本核对。原始备份不产生额外的目标责任。

## 复现

在 platform 目录使用 Java 17、Maven、Python 3.11 与 [psutil](../../build-support/local-integration/requirements.txt)。预备本机 Kafka libs 和只转发 127.0.0.1 的一次性 ClickHouse HTTP 端口。离线模式需要 Maven 缓存。通过环境变量 RAW_TEST_USER、RAW_TEST_PASSWORD 注入仅用于该虚机的建库、建表、读写身份。以下变量 KAFKA_LIBS、RAW_TEST_PORT 和 MIXED_OUTPUT 指向本次依赖、端口及私有输出根目录。每次更换全新目录，原样保存失败轮。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US -XX:ActiveProcessorCount=4'
mvn.cmd -o -B -ntp verify
if ($LASTEXITCODE) { throw 'verify' }
$s = 'build-support/local-integration'
python -B -X utf8 "$s/test_mixed_report.py"
if ($LASTEXITCODE) { throw 'offline checks' }
foreach ($profile in 'single','multi','subscribe','backup','hot','mixed') {
    $out = Join-Path $env:MIXED_OUTPUT $profile
    $seconds = if ($profile -eq 'mixed') { 3600 } else { 30 }
    $cooldown = if ($profile -eq 'mixed') { 30 } else { 10 }
    python -B -X utf8 "$s/mixed_capacity.py" --profile $profile --output $out `
      --seconds $seconds --cooldown $cooldown --kafka $env:KAFKA_LIBS `
      --clickhouse-port $env:RAW_TEST_PORT --exclude m2-c55
    if ($LASTEXITCODE) { throw $profile }
    python -B -X utf8 "$s/mixed_report.py" $out
    if ($LASTEXITCODE) { throw 'reconciliation' }
}
```

同机错峰。启动前检查工作区名 m2-c56，可用多次 `--exclude` 追加其他目录名。运行期间记录匹配进程数，不采集命令原文。工作区名称变化须调整匹配范围。发现重叠或曲线不全须复查，不能签为独占结果。

前五档依次增加高压规则、订阅、原始备份和热点。短轮只用于同输入节拍下定位增量。组合轮按 1200 秒等分正常、B 慢、恢复，B 慢段每次请求在目标记账后延迟 200 ms，首笔丢响应，之后只查原尝试。停发后停止领取新计算批，另给 30 秒清偿已接管责任。无业务预热，首段包含冷启动。未估计跨轮置信区间。

## 复算口径

`environment.json` 记录提交、依赖和包摘要。`curve.csv` 是每秒累计进度，采样点不构成跨系统事务。`host.csv` 记录宿主资源和并发。`batches.csv` 逐批记录开始、主规则确认、第二规则确认和订阅结束。A、B 原始明细按请求结束时间归段，延迟注入按请求开始时间判定。serviceP99Us 从轮询到宿主取回结果，含日志与调度。inputP99Us 从原报发送到确认，只覆盖已确认样本。按最近秩计算。各阶段单独统计，不用全时平均掩盖慢端。

`mixed_report.py` 也读取同名 CSV 的 gzip 归档。程序正常退出仅表示账目通过检查。hourInput 要求 3600 秒、1800 万条、末秒完成发出、截止采样全收且未检出并跑。sustainedDelivery 还要求截止采样 A、B 全部确认。冷却期确认不计入截止。即使对账平衡也不能据此签署生产准入。
