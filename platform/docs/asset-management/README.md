# 泵模板、机组成员与授权快照

[资产服务](../../asset-service/src/main/java/io/gewu/platform/asset/AssetManagement.java) · [控制接口](../../control-service/src/main/java/io/gewu/platform/control/api/AssetController.java) · [快照契约](../asset-binding-snapshot.md) · [采集目录](../acquisition/README.md)

## 2026-12-20 验收结果

[#14 · C09](https://github.com/dengmawei/multimodal-rule-engine/issues/14) 通过。[两份快照、未绑候选与差异](results.json)来自提交 `1d9c17f` 的本机独占环境。使用 Java 17、MySQL 8.0.46、Kafka、Nacos 和 Nginx，控制服务向包服务委托隔离用户身份。独立连接回读的两份数据库正文与授权接口返回一致。

| 阶段 | G1 成员 | 实测 |
| --- | --- | --- |
| R1 | P101、P102 | 泵模板定义驱动端温度 de，D1、D2 的 properties.de 分别通过 cp1de、cp2de 绑定 bp101de、bp102de |
| 加入 P103，未绑 | P101、P102、P103 | added、missing 和 bindingChanges 均为 P103。冻结拒绝，BINDING_MISSING 定位 /bindings/P103，无新增快照 |
| R2 | P101、P102、P103 | D3 的 cp3de 绑定 bp103de。相对 R1 只新增 P103，无移除、无缺绑。原 R1 持有者仍读回两泵 |

只读用户写入、跨空间引用和无权读取均被拒绝。过时机组修订和覆盖原快照返回 409。非驱动端误选返回 FIELD_MISMATCH，类型与单位冲突分别定位 /type、/unit。撤权后读取失败，原持有者重复释放安全，迟到的持有被拒绝。

任务分支全量 Maven verify 通过 20 个模块，700 项 Surefire 和 7 项 Failsafe 用例无失败或跳过。工作台构建和 3 项联调工具测试通过。上述真实持久化及代理检查独立执行。

## 部署和授权

沿用采集目录的独立资产库、Nacos 配置及 OpenFeign 委托。新库依次执行 [V001 至 V003](../../asset-service/src/main/resources/db/migration)，已部署目录与引用表的库仅追加 V003。它创建编辑目录，保留原采集点、快照和持有关系。历史快照仍按原引用读取，不从历史反推当前机组。先升级包服务与数据库，再启用新版控制服务。服务启动不执行迁移。

仅开启资产管理时，在 Nacos 的控制服务配置中设置 `gewu.assets.enabled=true` 和已授权的 `gewu.assets.space-id`。主机通过 `CONTROL_ACQUISITION_DATABASE_FILE` 或本机引导配置的 `gewu.acquisition.database-file` 指向[资产库连接文件](../../config-examples/acquisition-database.properties.example)。无需 Kafka 凭据。此模式能维护资产和已有采集点的绑定，不提供 Kafka 采样、登记和目录选择器接口。

升级前仅配置采集的部署无需改动。资产开关默认跟随 `gewu.acquisition.enabled`，空间默认继承 `gewu.kafka-source.space-id`。两者均未配置时关闭。启用采集必须同时启用资产，两个空间须一致。

每次请求核对当前用户和控制服务的委托、组织空间及有效期。受信控制身份需要 `RUN_CONTROL,DELEGATE`。在隔离身份文件按空间授予用户 `READ,ASSET_READ`，允许查看该空间全部业务资产及快照。维护另需 `ASSET_WRITE`。使用采集目录选择器时另授 `ACQUISITION_READ`，该权还允许查看 Kafka 原始样本。修改身份文件后按现有方式重启。旧账号不会自动得到新权限。

## 接口

同源前缀为 `/api/control/spaces/{space}/assets`。使用单个用户 Bearer。维护请求使用 JSON，含对象 `id`、字符串 `expectedRevision` 和下表字段。创建用 `"0"`，修改使用刚读到的对象修订。成功返回 `spaceId,id,revision`，按回执重读目录。绑定与扩展操作作用于实例，冻结作用于机组。机组修订和快照修订独立。

| 请求 | 输入与结果 |
| --- | --- |
| GET 根路径 | 返回 spaceId、writable、templates、assets、groups。机组含完整 members 和已冻结 snapshots 引用 |
| POST /templates | name、points。每点含 templatePointId、name、pointCode、type、unit。类型用单值原语名，例如 FLOAT64 |
| POST /assets | name、templateId、templateRevision、points。每项为 templatePointId 和 businessPointId，必须完整继承，业务点 ID 在空间内唯一 |
| POST /extensions | point 含 businessPointId、name、pointCode、type、unit。仅向该实例追加，不覆盖继承点 |
| POST /bindings | businessPointId、stream、acquisitionPointId、deviceId、fieldPath。stream 为完整流引用，含空间、来源、流 ID、流修订和解析修订。校验已登记设备字段、用途、类型和单位，服务端生成绑定修订 |
| POST /groups | members 为完整实例 ID 数组。重复、空集和未知成员拒绝，缺绑成员保留 |
| POST /snapshots | templatePointId、revision。按锁定的机组清单选择一个模板点，复核同一流修订和全部采集点后写入快照。缺绑、混流及重复设备阻断冻结 |
| GET /groups/{group}/snapshot | 查询参数 revision、contentDigest。按完整引用读取 v1 正文 |
| GET /groups/{group}/comparison | 上述参数另加 groupRevision。返回只读 before 和候选 members、added、removed、missing、bindingChanges |
| POST /differences | 只传 before、after 两个完整快照引用。返回目标成员、增减、缺绑和受影响的成员 ID。换绑、流或模板变化也计入影响 |

当前版本按空间保留一份最多 1 MiB 的编辑目录，含模板、实例、关系和快照引用。单次维护请求上限 512 KiB。写入按空间行锁串行化，核对对象修订后更新。换绑同时推进所属机组的修订。快照正文单独按空间、机组和精确修订保存，与目录引用同时提交。目录超限返回 413，旧对象修订或快照同版异文返回 409。字段冲突返回 400 和定位。收到 503 或连接中断时提交结果未知，应以原对象和修订重查，禁止自动换版重试。

运行宿主保存完整引用，使用受信的空间和持有身份通过 `AssetCatalog.retain/held/release` 管理。每次读取均校验当前范围。撤权后禁止读取，原持有者仍可结算。释放为终态，迟到的重复持有不会恢复占用。页面不能指定运行持有者。

## C09 复验

按[隔离联调前提](../local-integration/README.md)准备依赖，在仓库根目录运行。先完成 Java 17 全量 Maven verify 和工作台构建，报告路径须尚不存在。

~~~powershell
$lab = 'D:\lab'
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -ntp -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci
npm.cmd run build
Pop-Location
python -B platform/build-support/local-integration/acquisition.py --assets --mysql "$lab/mysql/bin/mysqld.exe" --kafka "$lab/kafka-libs" --nacos "$lab/nacos/target/nacos-server.jar" --nginx "$lab/nginx/nginx.exe" --report "$lab/asset-results.json"
~~~

[联验程序](../../build-support/local-integration/asset_bindings.py)使用临时主题、隔离库、独立账号和同源代理。每轮来源与摘要不同。验收时核对两份正文、候选缺绑及最终差异，并通过独立数据库连接回读。另用[两个 JVM](../../build-support/local-integration/SnapshotHolder.java)在修改机组前持有、冻结第二版后重读并释放原引用。此处验证服务与管理库，浏览器交互和正式 Worker 调度由各自流程验收。
