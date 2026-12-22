# F1 Kafka 取样、登记与正式解析对照

[任务 #53](https://github.com/dengmawei/multimodal-rule-engine/issues/53) · [报文与接口](kafka-json.md) · [真实 Kafka 回执和测试摘录](kafka-json-results.txt)

2026-12-22 北京时间。受测提交 [e684e44](https://github.com/dengmawei/multimodal-rule-engine/commit/e684e44dca46811452b9a77a3a359e5bf8665d6c)，已合入 `347d683`。Windows 11 x64、Temurin 17.0.19、Maven 3.9.10、Python 3.11.9、confluent-kafka 2.16.2、Kafka 4.1.2 单节点 KRaft、MySQL 8.0.46 InnoDB。只用临时回环实例和合成数据。

## 复跑

在 `platform` 目录运行。使用独立 Python 环境，准备 MySQL 8.0 的 mysqld.exe 路径到环境变量 `MYSQLD`。已有 Kafka 4.1.2 依赖目录可以复用，离线构建需先缓存 Maven 依赖。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 -Xmx512m'
python -m pip install -r build-support/local-integration/requirements.txt
$libs = Join-Path $PWD 'target/kafka-libs'
mvn.cmd -B -ntp -f build-support/local-integration/broker.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DoutputDirectory=$libs"
python -X utf8 -u build-support/local-integration/kafka_json.py --kafka $libs --mysql $env:MYSQLD
mvn.cmd -o -B -ntp verify
```

[脚本](../../build-support/local-integration/kafka_json.py)独占临时目录、端口、主题和数据库，核对进程监听、集群身份、生产回执、消费组和两轮新生成的测试报告。按 Maven 默认串行顺序先运行 [JsonPreviewIT](../../control-service/src/test/java/io/gewu/platform/control/JsonPreviewIT.java)，再运行 [JsonReaderIT](../../worker-service/src/test/java/io/gewu/platform/worker/ingress/JsonReaderIT.java)。后者消费前者从资产库读出的冻结快照。测试结束后关闭实例、清理临时卷。不要提供已有服务地址或生产账号。

## 独立预期与实测

Python 直接读取固定文件，用独立客户端写入并核对 16 个位置。每分区依次写 D001、仅替换设备为 D002 的同值报文、坏记录和 D001 原文。v1 坏记录取自两份 `records.jsonl` 第四行。v2 取 `missing.json`。预期数值由固定文件手工列出，Java 端同时核对原文、数值、顺序、设备与位置。另用 [JsonLayoutTest](../../contract-json/src/test/java/io/gewu/platform/json/JsonLayoutTest.java) 对照旧目录点键、时间和采样身份。

| 分区 / 修订 | 首报手算 MPa | 预览实测 | Worker 匹配数 | 位置 2 的预览诊断 |
| --- | --- | --- | --- | --- |
| 0 / 1，本地 v1 | 0.40、1.10 | 0.4、1.1 | 2 | `/` |
| 1 / 2，外部 v1 | 0.50、1.38 | 0.5、1.38 | 2 | `/` |
| 2 / 3，单点 | 0.40 | 0.4 | 1 | `/value` |
| 3 / 4，多点 | 0.50、1.38 | 0.5、1.38 | 2 | `/data/p_out` |

- 四组实测与预期数值一致，浮点展示省略末尾零，原始字节未按解析结果重写。预览两轮一致，坏记录零读数，位置 3 仍能单独预览。正式读取在位置 2 报错关闭，不能让位置 3 越过。原会话重开从 0 重放，前两条均识别为重复，再次停在 2。
- 独立客户端预置组位点，传给接入方的配置故意带消费组和自动提交。取样与正式读取前后四个分区均为 `[1,1,1,1]`。取样后目录仍报 `STREAM_NOT_FOUND`。只读登记被拒，D001 重复确认后只保留一组点。D002 冻结报 `UNREGISTERED_BINDING`，实时分组输出为零。两种 v2 替换时间路径后沿用修订，预览和登记均报 `STREAM_REVISION_CONFLICT`。
- 删除回执后本机 broker 退出码为 1。首次直接重建遇到连接中断，重启保留残留分区也未成功，均未计为通过。复跑在确认停机后将本轮已删除主题的残留分区移到同一临时目录下隔离，原卷重启后查证同一集群且主题已不存在，再创建同名主题。此为 Windows 独占试验的恢复步骤，不适用于在用集群。
- 两次真实来源的集群 ID 均为 `NCUu_TjhT860xQSNWzvY6Q`，主题 `gewu-json-90a4b79ce630` 的 ID 从 `RuXJZAVYRGqo8bHo-BphcQ` 变为 `kmnKexcGRTi_2jKjgAZZvA`。重写同一组 16 条数据。四个旧修订从位置 1 预览、旧快照从 0 开启 Worker 均报 `SOURCE_INSTANCE_CHANGED`。新来源使用流修订 2 显式从位置 0 取到新身份，目录仍未登记。两轮各两套测试均执行成功，无跳过。

## 合并前回归

同步 #52 后在 [56bddea](https://github.com/dengmawei/multimodal-rule-engine/commit/56bddea2c1d9bfa49dc97d8228db2197c4d88572) 运行全量验证，基线为 `395c7d2`。与真实联调相比，本任务的解析、接入和登记代码未变。此前两次构建在进程监督测试出现超时或临时目录清理错误，另一次在工作环境重启时中断，均未计入通过结果。未调整测试时限或断言。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US -Xmx768m'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=4 -XX:TieredStopAtLevel=1'
mvn.cmd -o -B -ntp -fae verify
```

2026-12-22 20:05:09 北京时间，耗时 10 分 48 秒，20 个模块全部成功。Surefire 789 项、Failsafe 7 项，合计 796 项，失败、错误、跳过均为 0。含进程监督 7 项、工程检查 8 项，以及 JSON 布局、来源目录、预览授权和 Worker 路由回归。独占 Kafka 与 MySQL 的两轮验证单独记录，不计入该合计。

## 交接范围

C41、C47、C67 可复用四份声明与原文，按完整来源、流修订、解析修订、分区、位置和逻辑字段路径识别采样。FE02 使用原文指针定位失败，候选确认与实时接收、备份状态分别展示。未验证外部生产集群、跨集群迁移、TLS/SASL、浏览器、代理、真实用户鉴权、备份及在线无停机重建。联调覆盖服务方法、资产库、Worker 和 broker，授权由测试宿主提供。
