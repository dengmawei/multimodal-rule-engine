# 资产目录升级与回退

[DDL](../src/main/resources/db/migration/V004__normalize_asset_directory.sql) · [停写维护工具](CatalogMigration.java) · [隔离演练](rehearse.py) · [服务端入口](../src/main/java/io/gewu/platform/asset/AssetManagement.java)

## 数据归属与逐项核对

资产服务独占资产库。空间标识参与所有业务键，标识区分大小写。控制服务的 `AssetController`、`PointAdmissionService` 和 `PointProtection` 等通过资产服务读写。工作台只能经授权访问。发布和运行身份由宿主分配。旧控制服务和新控制服务不能同时写入同一个资产库。

| 原表、字段与持有方 | 升级及回退核对 |
| --- | --- |
| `asset_stream_revision` 的空间、流 ID、流修订、解析修订、声明 | `AssetCatalog.registerBatch` 和采集读取调用方共用原表。保留声明内的来源实例。每个绑定按完整修订读取声明，核验来源、路径、点码、单位和类型 |
| `acquisition_device` 和 `acquisition_point` 的上述四元键、设备 ID、字段路径、采集点 ID | 两表原位保留，仍由采集登记方维护。沿用设备游标分页、批量登记及唯一键。按流批取已绑定设备的点核对，跨来源同设备码不能互换 |
| `asset_directory.space_id / directory_body` | 对应行保留旧正文、锁和切换标识。开启前核对原始正文，切换后日常操作只锁空间行、推进编辑计数。旧正文摘要用于在维护时发现旧客户端误写 |
| `templates` 与 `points` | `asset_template`、`asset_template_point` 保留模板 ID、名称、修订、模板点 ID、次序、点码、名称、类型、单位。旧接口只有初次建模，实例来源修订取其所属模板修订 |
| `assets` 与 `points` | `asset_instance`、`asset_business_point` 保留实例 ID、名称、模板关系、实例修订、业务点 ID 与完整定义。继承点需与模板一致，扩展点保留空模板点 ID。对账每个点的归属、定义和次序 |
| `points[].binding` | `asset_point_binding` 按空间、业务点存当前绑定，保留实例、来源实例、流、解析及绑定修订、设备、字段路径、采集点 ID。未绑点无绑定行。换绑校验实例和旧绑定修订，按成员索引推进相关机组 |
| `groups` 与 `members` | `asset_group`、`asset_group_member` 保存组 ID、修订、成员和次序。移出后次序为空，不再计数或推进该组。回退只输出当前有序成员，释放的槽位无需恢复 |
| `groups[].snapshots` | `asset_group_snapshot` 只存旧选择器的 v1 精确引用、次序。校验组、修订和摘要。v2 仍由受信调用方持有精确引用，不加入 v1 列表 |
| `asset_binding_snapshot` 的空间、机组、修订、正文 | 所有 v1、v2 正文原位保留，含已脱离编辑组的快照。维护时分页读出并用原编解码器校验每份摘要和归属。历史读取不回查当前目录 |
| `asset_snapshot_reference` 的空间、机组、owner、修订、摘要、释放标记 | 全部保留。活跃发布或运行必须存在精确快照。已释放记录包括先于持有到达的终态，拒绝迟到占用。演练逐字段比较包括终态在内的原表 |

## 切换清单

1. 限定为授权的独立资产库，先在隔离副本复跑。停掉新旧写入方、登记和持有变更，保存可恢复备份、各表有序导出和计数。留足全库单事务的 undo 空间及维护窗口。停写贯穿全部核对与版本切换。
2. 新库按序执行 V001 至 V010。已有 V003 及以上版本的副本按顺序补齐至 V010。V006 库追加 [V007 来源预留](../src/main/resources/db/migration/V007__point_production.sql)、[V008 测点观测](../src/main/resources/db/migration/V008__point_activity.sql) 和 [V009 依赖换版](../src/main/resources/db/migration/V009__point_dependency_change.sql)。V008 库从 V009 开始补齐。V009 库追加 [V010 计量与日历资源](../src/main/resources/db/migration/V010__metering_resources.sql)。本版维护工具依赖 V010，已发布资源的空间拒绝旧格式迁移，单独按[计量与日历回退说明](metering.md)核对。V009 原表新增两个可空列，历史请求保留原文及阶段，不回填伪造的计划摘要。停写核对请求数、原文和阶段，见[换版协议](../../docs/point-dependencies/README.md)。MySQL DDL 有独立提交边界，部分失败从备份恢复副本再试。服务启动不执行迁移。V004 保留旧正文，已有行默认未激活，访问返回 `DIRECTORY_MIGRATION_REQUIRED`。空库首笔编辑事务自动建立已激活空间。
3. 用本次构建的模块和 Connector/J 运行下方工具。参数文件为仓库外 UTF-8 普通 Properties，按字面提供 `jdbc.url`、`jdbc.username`、`jdbc.password`，均无默认值，不解析 Spring 占位符。见[连接示例](../../config-examples/acquisition-database.properties.example)。服务沿用 SELECT、INSERT、UPDATE。独立回退账号另需对八张新表的 DELETE。严禁将凭据或备份提交到仓库。
4. 先执行 `upgrade` 再执行 `verify`。每个操作在单个事务中按空间顺序加锁，逐项核验后统一提交。旧空间的目标行必须为空，普通建档和迁移严格插入。完成后重试只校验已迁移空间，保留期间的受支持编辑。比对旧表有序导出，核对每空间八项计数、两代快照数及活跃和释放数。只有退出码为零且显示 committed 才可切换。断连或结果未知时保持停写，重查状态、使用同一操作复核，禁止强制覆盖。
5. 回退前再次备份、停写并执行 `verify`。用同一版本工具执行 `rollback`，无编辑时保持旧正文字节，已有编辑则反向组装并回读比对，事务内清除拆表行并关闭切换标识。复核快照、持有和采集表无变化，旧版进程试读并核对修订后再恢复旧版。保留兼容的 V004 结构，再升级只运行工具。未完成时禁止切换。
6. [V006 资产模型](../../docs/asset-model/README.md) 启用后，只要任一空间已发布新版本、写过关系或持有[已预留或已绑定的虚拟点来源](../../docs/point-impact/README.md)，旧格式就不能完整表达新目录。本工具检测到这些数据时会以 `MODEL_MIGRATION_REQUIRED` 拒绝旧格式迁移、验证与回退，不要用旧二进制绕过检查。
7. 若有旧客户端误写、同修订异文、引用缺失、目标残留、来源错配或反向正文超过旧版 1 MiB，先保全当前库，核查冲突。超限时保持新版并制定数据处置方案，不截断，不用旧备份覆盖新增数据。工具只处理本版支持的可逆对象，后续新增属性、版本升级、删除语义需另行扩充迁移。

在 `platform` 目录准备依赖。解压目录应为空且仅包含本次构建版本。下面的维护命令仅供停写后的授权副本，演练程序自行生成连接文件，无需提供真实库地址。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp -pl asset-service -am verify
mvn.cmd -o -B -ntp verify
$jar = (Resolve-Path control-service/target/control-service-0.1.0-SNAPSHOT.jar).Path
$extract = New-Item -ItemType Directory -Path ("asset-service/target/libs-" + [guid]::NewGuid())
Push-Location $extract
jar xf $jar BOOT-INF/lib
Pop-Location
$libs = Join-Path $extract 'BOOT-INF/lib'
$tool = 'asset-service/maintenance/CatalogMigration.java'
java '-Dfile.encoding=UTF-8' -cp "$libs/*" $tool upgrade $env:ASSET_COPY_PROPERTIES
java '-Dfile.encoding=UTF-8' -cp "$libs/*" $tool verify $env:ASSET_COPY_PROPERTIES
# 仅在决定回退并完成前置核对时执行
java '-Dfile.encoding=UTF-8' -cp "$libs/*" $tool rollback $env:ASSET_COPY_PROPERTIES
```

## 服务接口和后续接入

- `AssetManagement.page(access, Kind.ASSET, after, 100)` 返回 `Page(items, nextAfter)`，首屏游标为空，非空下一页游标转为 Identity。三类对象分别使用 TEMPLATE、ASSET、GROUP，页长 1 到 100。按稳定 ID 排序，单页在同一 InnoDB 一致视图装配，跨页不冻结整个空间。旧 `directory` 入口为兼容仍返回全量，按键分页加载。
- `AssetManagement.assets(access, creations)` 同一空间一次创建 1 到 100 台实例。每项给 ID、预期修订 0、名称、模板 ID、模板修订及继承点映射。返回原顺序的回执。跨批占用业务点返回 `DUPLICATE_POINT`，过时修订返回 `ASSET_REVISION_CONFLICT`，越权返回 `SCOPE_DENIED`。任一失败整批回滚。编辑共用空间锁，先复核授权和版本，快照与目录引用同事务提交，提交前再次检查授权。
- 本次只提供 Java 服务入口。HTTP 分页及批量接入、外部目录同步、模板升级、多层关系和页面验收由后续任务处理。编辑对象的列表次序按稳定 ID，成员、点、版本的内部次序按原下标。旧目录未保存过去每次编辑的正文，只迁移现存修订与冻结历史。
