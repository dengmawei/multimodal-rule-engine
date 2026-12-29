# C108 原报归档在 ClickHouse 25.3.6.56 的独占实测

2026-12-29 北京时间，分支 `dengmawei/m3-c108-recovery-drill`。基线 `383b49cc41590644f1439464593acd169f7c9916`，测试代码 `061683ff32f7c8cd092705c32fabd3cdf20b6ade`。承接[整行截断离线回归](c108-complete-read.md)。本轮实际使用该基线的 ClickHouseArchive 和原 Mapper，未改生产代码、存储结构、配置或授权协议。

## 操作边界

仅从本机离线制品读取 QEMU、内核、初始内存盘、运行库和 ClickHouse 包。复核安装包 SHA-512 与配套校验文件一致。启动前可用物理内存约 5 GiB，未见其他 QEMU。使用本工位新建的私有临时目录和单台 TCG 虚机，2 GiB 内存、2 个虚拟 CPU、无磁盘、无宿主挂载。受限用户网络只向宿主 127.0.0.1 的随机端口转发来宾 HTTP。新建随机测试身份，虚机镜像只放口令摘要。未执行旧轮脚本或使用旧身份和数据卷。

在虚机内经 HTTP 核实服务版本为 25.3.6.56。创建随机独占临时库，应用[原 DDL](../../../main/resources/db/clickhouse/raw_kafka_message.sql)。使用 JDK 17.0.19 的 javac 在私有目录重新编译生产适配器与[显式测试](../../java/io/gewu/platform/worker/ingress/backup/ClickHouseArchiveIT.java)，沿用本工位预热的 Worker 测试依赖。由同包临时入口直接调用 realArchiveReadbackAndInterruptedReceipt，执行 JUnit 断言。启动器只输出类型、结果或失败位置。本轮未运行 Maven 或 Surefire。

| 本轮文件 | 校验值 |
| --- | --- |
| ClickHouse 25.3.6.56 amd64 tgz，SHA-512 | `ddd260a87e51191b6b8a9dad435cf59ef937d4351535f681fd1f8a99b7ffae7be82a4f70db82956d4ac66c4eeb0ae2f9e398bfdcb00fdb39aba64a49bb5dc59e` |
| qemu-system-x86_64.exe，SHA-256 | `c685be563d0e139596a8aa9ddb6be7236e205ab104b89a69a7798d1b319d11bc` |
| 原表 DDL，SHA-256 | `9242efb7a7afedf2685c524f7db295e820931196aacd800e4d272eca085fd886` |
| [生产 Mapper](../../../main/resources/mapper/RawKafkaMessageMapper.xml)，SHA-256 | `fd544b5f0deaba9ffdb038e19f7d5e95937472f115164dc7313b7d41d7985004` |
| 生产 ClickHouseArchive.class，SHA-256 | `88c240f0841edabf033ca1b6d3c96d9781509a685892d28aaa20aab6b598aa57` |

## 实收与回读

生产 SELECT 的 JSONCompact 空集返回三列元数据、空 data 和 rows=0。列类型依次为 Int32、Int64、Nullable(String)。补写后同查 rows=4，四个 Int64 位置在本机均为 JSON 字符串。生产适配器成功验证每个位置。下表由[独立查询](../../resources/mapper/RawArchiveVerificationMapper.xml)核对，按原表全量记录逐行比较空间、来源、分区、位点、空值标记与解码后的十六进制原文。该查询不使用 DISTINCT、位置过滤或生产返回格式。

| 分区 | 位点 | SQL NULL | 原始字节十六进制 | 首写与重开同文保存后的行数 |
| --- | --- | --- | --- | --- |
| 0 | 2 | 否 | 00FF0A | 各 1 |
| 0 | 9 | 否 | 空字节 | 各 1 |
| 0 | 9007199254740993 | 是 | 墓碑 | 各 1 |
| 1 | 9223372036854775807 | 否 | 616263 | 各 1 |

1. 首次保存 4 行，换新归档客户端再次保存，独立全表回读仍为 4 行。把位置 0/9 的空字节改成墓碑，并在同批加入新位置 1/11，得到 RawArchive.Conflict，仍为原 4 行。
2. 用生产 XML 的 INSERT、相同 TabSeparated 编码和同步写入参数，直接向 ClickHouse 写入位置 1/11 的字节 62。测试套接字读到 HTTP 状态行首字节 H 后关闭，没有读取状态码或响应体。独立查询确认 5 行。新建生产归档客户端按原位置和原文恢复，仍为 5 行，每个位置各一条。
3. 在同一临时库的 1/11 再按上述方法插入异文 61。独立回读确认两种原文共存。分别用 61 和 62 调用生产保存均拒绝，最终全表 6 行，两种原文完整保留。

本轮单次执行输出 `offsetTypes=[STRING]`、`ARCHIVE_PASS`，宿主退出码 0。未出现业务断言失败。来宾控制台摘要出现 Code 107、1000、139、210、236 和 NETWORK_ERROR。只留类别，未逐条归因，不能据此确认或否定写入。结论来自生产调用、独立回读和冲突断言。

## 复跑和回收

仅显式运行 ClickHouseArchiveIT。新建同版独占回环实例、空库和原表。测试进程专用环境变量 RAW_TEST_PORT 为宿主 HTTP 端口，RAW_TEST_DATABASE 为 raw_lab_ 加 32 位随机小写十六进制，RAW_TEST_USER 为 probe_ 加 16 位随机小写十六进制，RAW_TEST_PASSWORD 为 64 位随机小写十六进制。由临时宿主注入，不写仓库。测试会写入故意冲突的行，须在独立空库执行，结束后随实例回收。

已核本轮 QEMU 进程退出，回环端口无监听，临时库随内存盘销毁。已删除启动镜像、日志、临时脚本和类路径清单。自动审批拒绝 PowerShell 清理构建目录，私有 target 下只保留 5 个不含凭据的编译 class，未入库。

本轮只验证真实归档端。中断由测试套接字注入，未在生产 HttpClient 内部注入，也未模拟掉电或数据库重启。Long.MAX_VALUE 只作为归档位点，未将其加一或作为 Kafka 下一位置。未启动 Kafka、其他数据库、旧演练、服务栈、C104 联调或代理。真实消费者组提交、跨服务接管、后台合并后的保留、负载和性能均未验证，未冻结候选或签收。
