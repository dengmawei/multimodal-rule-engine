# 组合负载与故障核账

[任务 #124](https://github.com/dengmawei/multimodal-rule-engine/issues/124) · [总验收 #125](https://github.com/dengmawei/multimodal-rule-engine/issues/125) · [驱动](../../build-support/local-integration/mixed_capacity.py) · [Worker 探针](../../build-support/local-integration/MixedCapacity.java) · [复算](../../build-support/local-integration/mixed_report.py)

## 运行边界

独占本机单节点 Kafka 4.1.2、单分区来源、三个独占事务日志、两个独立回环 HTTP 端。每轮从空主题、空账本开始。备份使用临时 ClickHouse、新建随机测试库及[原表结构](../../worker-service/src/main/resources/db/clickhouse/raw_kafka_message.sql)。不接入已有 broker，不共享授权库。测试进程结束后回收独占 Kafka 卷，完成核账后销毁测试虚机。只有受控压测进程持有临时凭据。禁止上传原始工作目录。

- **受控输入及规则**。每 10 ms 发送 50 条，单独的生产线程按单调时钟推进，Kafka 开启幂等、acks=all、LZ4。位置 i 的入口压力为 180 + i mod 17，出口压力再加 50 + i mod 71。两泵常规交替，热点档每十条首条给 2 号，其余给 1 号。主规则逐报相减，每个位置对 A、B 各有一个预期效果。第二条规则独立记录出口压力 ≥ 280 的状态。规则算术、授权、许可签发、点发布编码及调度由测试宿主提供。未执行 Planner 冻结发布或整套算子包。
- **真实调用**。Worker 的 PartitionJournal、KafkaBatchLog、PointStream、PointSubscription、HttpDelivery、HttpTarget 和 KafkaRawBackup 真实运行。订阅每批对两个点分别读回位置、值和交接内容。每端 100 条、1024 字节上限，一次一个在途请求。每次提交 20 条，两端都能容纳整批才继续。A、B 可独立完成请求，但共同承受批准入限制。目标在内存中按效果身份去重，PUT、GET、原尝试、内容摘要及回执逐笔核对。未验证目标进程崩溃后持久性。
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
