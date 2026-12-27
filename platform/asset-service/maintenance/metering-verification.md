# 计量关系与日历维护验证 · #143

## 版本和影响面

- 工作区 `m3-c80-calendar-resources`，仓库 `dengmawei/multimodal-rule-engine`，分支 `dengmawei/m3-c80-calendar-resources`。启动时目录干净，HEAD 与远端 main 均为 `04bd3a4ceb4551ecc1b81d8780301d3c348f6c0f`。远端无同名分支。
- 前置 #137 已经 #185 合入，代码 `4a6adcca8c7dbaf5356e57a1126564070a8e109a`，样本说明 `1a705ee2d3f1ff368ccd0692a9dba85aef9233e7`。#138 已经 #188 合入，修订校验 `1b5681616e89810670a10efcad9141d67772e52d`，复核 `9d3b5a952336cca78490efb6f9321346a46580c5`。两议题均已关闭。
- 资产实现和探针 `040230c05b50427a5ad79c863a1482dd42437a9a`，临时实例握手设置 `40ed6f19d042d99670c26981b4ca59886275bbc2`。本证据单独提交，仓库根目录执行 `git log -1 --format=%H -- platform/asset-service/maintenance/metering-verification.md` 取证据版本。最终远端读回见交付报告。集成提交和主线回归待协调端补录。
- 只修改 asset-service。新增 V010 四张 InnoDB 表和单表 Mapper，现有目录关系和点表增加索引键批读。目录工具需 V010。服务 Java 接口、宿主责任和停写步骤见[维护说明](metering.md)。无新 Nacos 项。应用、代理、Worker 及公共协议未改动。
- 本机 Windows 11 amd64、Temurin 17.0.19、Maven 3.9.10、Python 3.11.9、MySQL 8.0.46、Connector/J 9.7.0、MyBatis 3.5.19，平台 0.1.0-SNAPSHOT。UTF-8，回环临时实例，随机端口和临时账号，应用侧仅 SELECT/INSERT/UPDATE。没有使用线上凭据、租户数据和远端数据库。V010 脚本 SHA-256 为 `567faf5ab83277d925a2eec1faf9dba9f23f37ff3d3890808936d3f91084be30`。

## 复跑

在 `platform/` 执行。Python 环境按 [requirements.txt](../../build-support/local-integration/requirements.txt) 准备 psutil、PyMySQL[rsa]、minio、redis。将 MYSQLD 指向本机 MySQL 8.0 的 mysqld.exe。演练新建回环实例，不接受已有库地址。须保留上述启动基线及旧目录基线的 Git 对象。检查每条命令退出码，不能用某一条 PASS 代替整轮。

~~~powershell
$env:MAVEN_OPTS = '-XX:ActiveProcessorCount=3 -Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp -pl control-service,workbench-service -am verify
mvn.cmd -o -B -ntp verify
$jar = (Resolve-Path control-service/target/control-service-0.1.0-SNAPSHOT.jar).Path
$extract = New-Item -ItemType Directory -Path ("asset-service/target/libs-" + [guid]::NewGuid())
Push-Location $extract
jar xf $jar BOOT-INF/lib
Pop-Location
$libs = Join-Path $extract 'BOOT-INF/lib'
python -u asset-service/maintenance/rehearse_metering.py --mysql $env:MYSQLD --libraries $libs
python -u asset-service/maintenance/rehearse.py --mysql $env:MYSQLD --libraries $libs
~~~

## 输入与预期

- [资产向量 v1](../../contract-json/src/test/resources/metering-calendar/v1/) 包括 calendar-v3、calendar-v4、inherited、specified、scope。以 [工作台 calendar.json](../../contract-json/src/test/resources/workbench/v2/calendar.json) 为信封，在内存将 demo/shift/U01 与 shifts/5 映射为 plant/energy/A 与 line/3、line/4，以 WorkbenchJsonCodec 解码。原样本不改动。映射只验证日历字段，原温度测点不作为电量输入。
- [MeteringProbe.java](MeteringProbe.java) 用基线资产代码创建三实例、三组及业务点，新版通过 `AssetCatalog.management().resources()` 调用。每阶段独立 JVM。[rehearse_metering.py](rehearse_metering.py) 负责迁移和独立故障注入，表内容在临时实例内逐行比对。旧目录回归另用 [rehearse.py](rehearse.py) 的历史基线。
- [单元测试](../src/test/java/io/gewu/platform/asset/MeteringResourcesTest.java) 和真实库探针都使用 plant/annual/7，上海时间 2026 年每日 08:00 起三班。以 `1767225600000 + i × 28800000` 校验第 i 班起点，i 为 0 到 1094，结束取 i+1。段摘要使用 #137 已固定的独立预期。

## 实测对照

| 检查 | 预期 | 实际 |
| --- | --- | --- |
| 升级与事务 | V009 原数据不变，第二段写入失败撤销整次发布 | 原表逐行一致，共 26 张 InnoDB 表。触发 INJECTED_TAIL_FAILURE 后四表为空，编辑计数及目录不变 |
| 继承与指定 | 来源只能保留或由资产侧解析，发布新版不推进旧引用 | lineA 提供 line/3，energy 指定 line/4，分别与两个 Binding 向量相等。同级双默认拒绝，本级 A 默认优先，清除后可经组树继承 plant。目录已变仍能用图修订 8 的原绑定保存到 9 |
| 拒绝错误来源 | 无依据、原键不存在、当前默认不符或缺版时禁止写入 | CALENDAR_SOURCE_MISSING、ORIGINAL_BINDING_MISSING、CALENDAR_SOURCE_MISMATCH 和 CALENDAR_VERSION_MISSING 均命中。未用 line/4 替代缺失的 line/5 |
| 授权和隐私 | 跨空间、过期、撤销图/位置/点/版本权限及只读写入均拒绝 | 各自仅返回 SCOPE_DENIED。不可见来源的影响清单为空，已保存的来源也不能继续读取。未获授权的缺版与存在版本均被拒绝 |
| 计量范围 | 总分表分列允许、相加拒绝，未证实可加的点拒绝 | M01+M11 分列成功，加总报 INCLUDED_METER。M11+M13 报 UNPROVEN_ADDITIVITY。M11+M14 对 A/B/C 成功，同键换选取报 RESOURCE_HOLD_CONFLICT |
| 换版检查 | V3 保持原件，V4 例外 13/11 小时连续，按共同边界交接 | 2026-01-18 08:00 至 21:00、21:00 至次日 08:00 首尾相等。08:00 班次与生产日无冲突，20:00 班次冲突 1 项，08:00 自然日冲突 2 项。影响提示含 18 日调班和 19 日未排班，检修未变 |
| 跨段与到期 | 版本 7 的 900+195 班连续，重试、到期不漂移 | 跨 JVM 二段末端分别为 1793145600000、1798761600000，逐班 1,095 对边界全等。到期前 EXPIRING，到期后 EXPIRED，历史仍能重读，越界 CALENDAR_EXHAUSTED。更换段号触发 SEGMENT_CONFLICT |
| 持有与回退 | 同键不复活，活跃时不得回退，归档后旧版可读 | 提前释放、重复释放和恢复后迟到持有均符合预期。活跃时归档不移动表，旧目录工具拒绝有新模型的数据。释放后归档，基线重新读到 3 实例与 3 组，恢复全部表逐行一致 |
| 旧功能 | 旧目录可升级回退，大目录超限不可部分回退 | 旧基线 7664da56f1246830e239f63b919f144f192426d2 的升级、重试、回退、旧版编辑、再升级恢复通过。两代快照各 2 份，3,202 点超限触发 ROLLBACK_DIRECTORY_LIMIT 后验证 3 个空间成功 |

真实跨段摘要与 #137 预期一致。

- part0 为 `0e2a9d1ad9df155eae92b414a6999165a11e9a4d3b9a7251c822ccf250333b91`。
- part1 为 `0f46cd3223b4ca088e1e21886018a5a8b43cab06cb00073b820d14baee6e4138`。

## 运行记录和限制

- 首轮相关模块 verify 构建成功，13 模块、574 项通过，0 失败、0 错误、0 跳过。其中 contract-json 82 项、asset-service 27 项、workbench-service 177 项、control-service 182 项。旧目录兼容演练使用这一轮的打包依赖。此后新增日历变更日期提示和授权反例。
- 最终生产代码全量 Maven verify 在 2026-12-27 08:37:13 +08:00 成功，23 模块，按 Surefire 和 Failsafe 模块汇总共 1,016 项通过，0 失败、0 错误、0 跳过，含 8 项 EngineeringGuardsTest 和 7 项制品集成测试。
- 初版独立探针因两个 Location 类型同名编译失败，改用显式导入后通过。首轮临时库演练通过。加入活跃回退保护和权限反例后，一轮独立编译的复测在 damaged 阶段 TLS 握手断连，记录为 CommunicationsException，未将其记为损坏段拒绝通过。后续按旧目录演练将新建临时实例的 connect_timeout 设为 60 秒并读回，未改 TLS 或业务断言。从空库完整复跑返回 0，损坏段触发 SEGMENT_CONFLICT。归档恢复后逐行比对 4 条版本、4 条分段、4 条默认记录及 7 条持有记录。见[最终演练输出](metering-mysql.txt)。复测使用全量构建的 asset-service 包替换首轮解压依赖中的同名包，其 SHA-256 与全量控制服务内嵌包相同，均为 `984e7ea2bbc80b35031e4a886af7aaf88e4a3b7b7de68aa94fed98d25497f0fb`。
- GitHub 插件需重新认证，议题改由 gh 核实。网络发生过连接重置及推送后读取超时，重试 ls-remote 回读代码 040230c 与远端 main 04bd3a4。无强推、主线写入或关闭操作。
- 验证限于本机真实 MySQL、Java 接口与受控授权样本。覆盖已合入契约组合，未使用生产身份、真实控制服务的命令接纳、代理、浏览器、外部排班导入、正式 Worker 或真实表计。全年核对只证明时间覆盖，未宣称已完成运行侧电量分配或生产性能验收。
- FE18 及宿主需从可信图基准取得原 Use、当前权限和被选资源，接入默认变更、影响、缺版及拒绝访问脱敏。保存与发布分别分配持有者，查证跨服务未知结果。C87 复核能力和版本，C95 验证分段载入不重置表计基准、只暂停受影响分支、无共同边界阻止切换，C101 复跑五场景。需在同一候选验证完整接线，再由协调端补集成 SHA、主线回归和签收。
