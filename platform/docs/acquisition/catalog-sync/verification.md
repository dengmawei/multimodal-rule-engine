# F1 多来源目录验收记录

[工作项 #67](https://github.com/dengmawei/multimodal-rule-engine/issues/67) · [服务接口及上线顺序](service.md) · [隔离驱动](../../../build-support/local-integration/catalog_sync.py) · [跨进程探针](../../../build-support/local-integration/CatalogSyncProbe.java)

2026-12-23 北京时间。基线 `4223f1316d449638d634023a4885535facd2d487`，实现和受测脚本 `6cfbde84abc940ccaf36fbb191104a103929eeed`。Windows 11 x64，Temurin 17.0.19、Maven 3.9.10、Python 3.11.9、MySQL Community 8.0.46 InnoDB、Connector/J 9.7.0、Kafka 4.1.2。使用临时目录、随机回环端口、临时账号及合成数据，未连接存量数据库。

## 复跑步骤

从 `platform` 执行。需要仓库外授权的 MySQL 便携程序，将 `MYSQLD` 指向其 mysqld.exe。依赖已在本地时 Maven 可加 `-o`。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -ntp verify
python -m venv asset-service/target/venv
$python = 'asset-service/target/venv/Scripts/python.exe'
& $python -m pip install -r build-support/local-integration/requirements.txt
$libs = Join-Path (Resolve-Path asset-service/target) 'broker-libs'
mvn.cmd -B -ntp -f build-support/local-integration/broker.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DoutputDirectory=$libs"
& $python -B -X utf8 -u build-support/local-integration/catalog_sync.py --mysql $env:MYSQLD --kafka $libs
```

去掉 `--kafka $libs` 仅核对文件、只读对端和临时库，预期 10 个点。完整模式额外核对采样 4 点。脚本退出时回收子进程和临时卷，SQL 对账只在临时资产库执行。

## 本地构建

首次离线 `verify` 在第 20 个模块 meter-shift 的 13 项测试通过后因工作区重启中断。确认进程已退出，使用同一工作区的构建产物，从该模块连同依赖和余下模块续跑成功。

```powershell
mvn.cmd -o -B -ntp -pl operator-examples/meter-shift,operator-examples/mode-duration,operator-examples/device-area-lookup,build-verification -am verify
```

两段合计覆盖 23 个模块。按最终 XML 测试报告去重，Surefire 860 项、Failsafe 7 项，失败、错误和跳过均为 0。含工程约束检查 8 项。另跑的专项 18 项与上述结果重叠，不累加。控制包内资产 JAR 与本次产物字节摘要一致。

## 输入与独立核对

| 预期 | 实测 |
| --- | --- |
| [CSV](../../../contract-json/src/test/resources/source-catalog/v1/local/catalog.csv) 与 [XLSX](../../../contract-json/src/test/resources/source-catalog/v1/local/catalog.xlsx) 第 3 版，D001、D002 各进出口两点 | 4 条规范化内容和顺序一致。首次预览无流登记，缺台、只读确认均拒绝。两线程提交相同清单得到相同回执。改号拒绝，已有 4 点未变 |
| 本地第 4 版只提交 D001，并修改入口名称 | 差异为 RENAME、MATCH、RETAIN、RETAIN。空映射确认成功。迟到的第 3 版确认、同版换序和第 5 版复用原点码改路径均拒绝，重查仍为第 4 版 |
| [外部固定页](../../../contract-json/src/test/resources/source-catalog/v1/hybrid/) 第 7 版，D001～D003 各两点 | Java 客户端实际请求 [Python 回环 HTTP 对端](../../../build-support/local-integration/source_catalog_peer.py)。三页 6 点，字段为 properties.p_in、properties.p_out。本地同码点为 properties.inlet、properties.outlet，两组独立登记 |
| 缺页、重投、503、点号冲突、空目录 | 断页和 503 保留第 7 版。相同重投只收一次。批内重复点号整批回滚，未留下流声明。正确确认及重发均为 6 点。对端变为第 8 版后拒绝旧确认，第 8 版空目录显示 6 个 RETAIN，确认后仍有 6 点 |
| 外部零回写及重试上限 | 对端逐请求计数，complete 9、duplicate 4、gap 2、unavailable 3、empty 1，合计 19 次 GET，其他方法 0 次。包括独立 JVM 重启后的再次取数 |
| Kafka 本地发现，3 条有效消息包含 1 条重复，第四条无效 | 回环新建双分区主题 gewu-catalog-1e32ac185e72，分区 0 位点 0～3。前三条得到 2 台 4 点。加入第四条后拒绝整批，版本仍为 9。显式确认后可查 4 点，测试宿主提供采集委托 |

首次仅跑文件和 HTTP 的两进程核对通过。加入 Kafka 后重跑，在新 JVM 回读本地第 4 版时发现 JSON 对象键顺序变化导致误报 SNAPSHOT_CONFLICT。改为 v1 契约逐项比较，增加确定性成员换序回归，仍拒绝清单换序。修复后在新实例完整复跑通过。资产库执行了 5 个迁移，计 16 张 InnoDB 表。两个 JVM 分别运行后均由 Python 独立连接核对第 4、8、9 版全部已确认，14 条点身份及 14 个精确采集点 ID 均符合预期。重启后迟到的文件和 HTTP 旧版均被拒绝。

## 接口、影响范围与后续交接

- [服务与控制器测试](../../../control-service/src/test/java/io/gewu/platform/control/CatalogSynchronizationTest.java)用 MockMvc、模拟授权和回环 HTTP 覆盖文件入口、换流、逐页撤权、确认时撤权、对端拒绝、旧登记入口绕过和定时任务只预览。[配置测试](../../../control-service/src/test/java/io/gewu/platform/control/config/AcquisitionConfigurationTest.java)核对本地与两个外部来源并存、重复实例拒绝。未用真实工作台身份或生产外部凭据。
- V005 新表仅由资产服务持有，需在启用配置前执行。新确认路径共用原采集登记事务。预览不会进入业务绑定。本轮未演练线上升级、生产规模、长时间多副本轮询、真实网络中断和生产 HTTPS。
- FE03 需把页面从会话版本和原登记入口切到[新接口](service.md)，用[双来源配置](sources.json)及[确认体](confirm.json)核对切换、撤权清屏、刷新、结果未知查证与代理上传限制。本次未改 Vue、未跑浏览器和 Nginx 联验。后续绑定方按完整来源和精确流修订读取已确认点，空目录不触发解绑。
