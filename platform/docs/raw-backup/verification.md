# F1 原始备份复核

[需求 #51](https://github.com/dengmawei/multimodal-rule-engine/issues/51) · [部署与恢复](README.md) · [独立核账脚本](../../build-support/local-integration/raw_backup.py) · [Java 测试](../../worker-service/src/test/java/io/gewu/platform/worker/ingress/backup/KafkaRawBackupTest.java)

## 隔离环境与执行

受测提交 [b657978](https://github.com/dengmawei/multimodal-rule-engine/commit/b657978514ae888deeabfbac8cc9a0e0cc0eaa16)，基线 `395c7d2`。Windows 11 26300、Java 17.0.19、Maven 3.9.10、Python 3.11.9、confluent-kafka 2.16.2、psutil 7.2.2。使用真实 Kafka 4.1.2 单节点 KRaft，副本 1，每主题两分区。ClickHouse 25.3.6.56 在临时 QEMU Linux 实例中运行，只转发 IPv4 回环 HTTP 端口。使用临时文件系统，实测覆盖 Worker 重启，未验证数据库主机掉电持久性。

从仓库根目录运行。离线 Maven 需要依赖缓存。准备[验证依赖](../../build-support/local-integration/requirements.txt)、Kafka 的 libs 目录和一次性隔离 ClickHouse 服务。仅允许测试专用回环端口，使用环境变量 `RAW_TEST_USER`、`RAW_TEST_PASSWORD` 注入临时测试身份。该身份需要新建随机测试库及表、查询和写入，禁止复用生产身份。输出目录必须在仓库外、尚不存在，所在目录仅测试操作者可访问。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US -XX:ActiveProcessorCount=4'
Push-Location platform
mvn.cmd -o -B -ntp verify
Pop-Location
$out = Join-Path 'D:\lab' ('raw-' + [guid]::NewGuid().ToString('N'))
python -B -X utf8 platform/build-support/local-integration/raw_backup.py `
  --kafka D:\lab\kafka-libs --clickhouse-port 38651 --output $out
```

脚本新建 `gewu_raw_test_<随机串>` 数据库，应用[同一 DDL](../../worker-service/src/main/resources/db/clickhouse/raw_kafka_message.sql)并核对 TTL。开启独占 broker 和 Worker JAR，通过回环代理注入故障，仅对本轮来源生效。正常或异常退出时回收本轮子进程。测试目录含临时凭据，勿上传。证据归档后销毁一次性实例及私有目录。未能连接、查询超时、源身份或回执不符、位点异常、重复行和字节差异均判失败。

## 独立预期

1. 取 [local](../../contract-json/src/test/resources/source-catalog/v1/local/records.jsonl) 与 [hybrid](../../contract-json/src/test/resources/source-catalog/v1/hybrid/records.jsonl) 的第 1、3、4 行 payload，直接按 UTF-8 发送。固定样本的 100、101、102 映射为新主题分区 0 的 0、1、2，逐条核对 broker 回执。前两条同内容不同位置，第 3 条 JSON 破损。第 2 行的原位重读用断连重试模拟，不重新生产一条消息。
2. Python 从 broker 分区元数据读取主题 ID。以发送前原字节和独立回执建立预期字典。直接从 ClickHouse 读全表并逐条解码，检查空间、实例、分区、位置、字节及重复行。Kafka 进度由另一客户端独立读取，表内行数和 Worker 日志均不作为提交凭证。
3. 不配置规则或正式运行。预置隔离对照组分区 0 的下一位置为 1，留空一条输出主题。核对备份前后该组位置及输出末端。这个对照只能验证组与主题隔离，未模拟完整生产交付系统。

## 实测与差异

2026-12-22 北京时间。[运行记录](recovery.jsonl)含 JAR 与 DDL 摘要、真实实例、组进度和 9 个原始位置的读回摘要。数组按分区 0、1 排列，数字表示下一位置，null 表示没有提交。source 0、1、2 分别为本地、混合和停用来源。

| 故障或输入 | 独立预期 | 观测 |
| --- | --- | --- |
| 只断开本地来源的归档连接 | 本地无提交，混合来源照常写入 | 本地 [null, null]，混合 [3, null]，表中只有混合来源 3 行 |
| 恢复连接 | 本地补齐 3 个位置，两个来源的破损 JSON 可还原 | 本地 [3, null]，共 6 行，破损 value 分别为 86、84 字节。逐字节一致 |
| 本地分区 0 追加非 UTF-8 数据，写入后丢掉响应 | 第 7 行已存，组仍停在 3 | 表中 7 行，本地 [3, null]。重启同组后推进到 4，代理累计写入仍为 7 条 |
| 分区 1 追加空字节、墓碑 | 两个不同位置，空串和 NULL 可区分 | 本地 [4, 2]，混合 [3, null]。9 个位置只写入 9 条。停用组 [null, null]，对照组 [1, null]，输出末端 [0, 0] |
| 人工在分区 0 位置 4 预置 original，随后生产 different | 拒绝冲突，已有记录不变，混合来源可继续 | 20:04:14 报 RAW_POSITION_CONFLICT，原内容保留。本地 [4, 2]，混合追加一条后 [4, null] |

故障注入结束后另从 ClickHouse 导出[最终位置与 UTC 入库时刻](positions.tsv)。用库内 `SHA256(base64Decode(payload_base64))` 与 Python 侧摘要核对，原 9 条、预置冲突行和混合追加行共 11 个位置一致。墓碑摘要为 NULL。冲突输入未覆盖原文。

初次试跑发现 Kafka 的批次游标还包含空分区 0 位点，混合组意外提交了 [3, 0]。现仅依据本批实际核验的记录生成提交映射，保留原断言，另补空分区及预取游标回归测试。上表是修复后重新建库、建组的结果。

[全量 Maven 摘录](verify.txt)共 20 个模块，Surefire 792 项、Failsafe 7 项，失败、错误、跳过均为 0，包含 6 项备份单测和 8 项工程检查。构建从基线加工作区改动启动，在编译 Worker 之前完成线程池隔离、测试与配置收尾并提交。真实联验使用本轮构建的 Worker 包。

## 未覆盖项

未等待 30 天实测清理，未模拟 Kafka 长时掉线导致位点越界、真实主题重建、多副本并发接管、ClickHouse 集群切换或吞吐上限。未接入生产授权、Nacos、浏览器、Nginx 或真实交付目标。回环代理仅用于注入断连。后续使用范围和权限边界见[交接说明](README.md#交接)。
