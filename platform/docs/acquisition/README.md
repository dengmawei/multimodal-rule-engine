# Kafka 设备与单值采集点

[数据流契约](../data-stream-contract.md) · [接口](../../control-service/src/main/java/io/gewu/platform/control/api/AcquisitionController.java) · [目录事务](../../asset-service/src/main/java/io/gewu/platform/asset/AssetCatalog.java) · [隔离联验](../../build-support/local-integration/acquisition.py)

工作台支持[双来源压力试解析、真实 Kafka 采样与观测核对](pressure/README.md)。

多来源目录的服务端预览、文件导入、定时拉取和确认见[同步接口与交接](catalog-sync/service.md)。

## 2026-12-20 验收记录

[#13 · C08](https://github.com/dengmawei/multimodal-rule-engine/issues/13) · [目录导出与逐条解析结果](results.json) · [浏览器回读](catalog.png)

在独占 Windows 联调环境使用 Kafka 4.1.2、MySQL 8.0.46、Nacos 2.5.2、Nginx 和 Chrome。服务使用仓库隔离身份，代理转发到实际工作台、控制与包服务。取样来自同一个新建主题，集群标识和主题标识分别对照 Kafka 客户端和独占卷的分区元数据。流 `pump-temperature` 的流修订为 1，解析修订为 3。下表均来自分区 1，事件时间为 1767225600000 毫秒，无质量码。

| Kafka 位置 | 设备 | 驱动端 properties.de | 非驱动端 properties.nde | 结果 |
| --- | --- | --- | --- | --- |
| 0 | D1 | 10 ℃ | 41 ℃ | cp1de、cp1nde |
| 1 | D2 | 40 ℃ | 42 ℃ | cp2de、cp2nde |
| 2 | D1 | 10 ℃ | 41 ℃ | 新位置，两条读数 |
| 3 | D2 | 40 ℃ | 字符串 "42" | 定位 /properties/nde，整条零读数 |

- 首次登记和原批次重试各返回两台设备的完整映射。每次重新连接数据库，分别核验 1 个声明、2 台设备、4 个单值点。目录按每页 1 台设备遍历的结果与整页相同。
- 匿名请求返回 401。跨空间、运行账号越权、未授权主题和只读账号写入返回 403。首次合法登记前 3 张目录表均为空。
- D3、D4 同批提交，D4 非驱动端占用 cp1de，返回 409 和 ACQUISITION_POINT_CONFLICT。改为同版异单位也返回 409。新连接查验原有行数和目录全部未变。
- 用旧主题标识请求实际预览和登记均返回 SOURCE_INSTANCE_CHANGED。用例注入失效引用，未在运行中的 Windows broker 上原地删建主题。
- Chrome 通过 Nginx 在 1366×900 重新采样、重复登记，再在 390×844 复核异常字段、登记失效和目录。页面读回 4 行，独立数据库复查未新增记录。此处只验采集目录，不包括机组绑定或正式运行。

本轮 Java 17 全量 Maven verify 完成 19 个模块，677 项 Surefire 和 7 项 Failsafe 用例通过，无跳过。工作台构建、69 项单元测试、27 项浏览器回归及 3 项联调工具测试通过。上述真实服务联验单独执行，不计入构建用例数。

### 复验

按[单机隔离要求](../local-integration/README.md)准备 Windows 依赖、Chrome 与 Python 环境。仅在已授权、隔离入站访问的本机运行。脚本会新建临时目录和账号，初始化空库、启动独占进程并在退出时回收。包服务仅运行身份委托和空算子目录，未验证对象存储。以下命令从仓库根目录运行，报告路径须尚不存在。

~~~powershell
$lab = 'D:\lab'
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -ntp -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci
npm.cmd run build
npm.cmd test
npm.cmd run test:browser
Pop-Location
$env:ACQUISITION_SCREENSHOT = "$lab/catalog.png"
python -B platform/build-support/local-integration/acquisition.py --mysql "$lab/mysql/bin/mysqld.exe" --kafka "$lab/kafka-libs" --nacos "$lab/nacos/target/nacos-server.jar" --nginx "$lab/nginx/nginx.exe" --browser --report "$lab/results.json"
~~~

## 开启与授权

1. 在独立 MySQL 8.0 资产库依次执行[资产迁移](../../asset-service/src/main/resources/db/migration)。已使用本地归档 `9856bf2` 的目录可直接沿用原表和数据。资产模块随控制进程装配，自持连接池、Mapper 和事务。控制库及包库使用各自账号和原迁移。服务不会自动迁移。
2. 使用当前平台的隔离身份环境 `t02-isolated-test`。包服务启用已有的准入、安装及 `gewu.run-references.enabled`，控制服务启用 `gewu.run-start.enabled`。复用发往包服务的 OpenFeign 委托和 Nacos 服务发现。控制身份在目标组织具备 `DELEGATE,RUN_CONTROL`，用户需 `READ,ACQUISITION_READ` 才能查看原始样本及目录，登记另需 `ACQUISITION_WRITE`。只向允许读取对应主题完整报文的用户授予读权。旧账号不自动获权。按现有身份文件加载方式更新并重启。
3. 在控制服务的 [Nacos 配置](../../config-examples/nacos/control-service.yaml)中显式指定 `gewu.kafka-source.bootstrap-servers`、`space-id`、`topic`。一个连接绑定一个由租户和组织确定的空间，额外可选主题由 `gewu.acquisition.additional-topics` 逐项授权。开启 `gewu.acquisition.enabled`。预览不依赖 `gewu.kafka-source.enabled`，不占用运行的消费组。
4. 主机注入 `CONTROL_ACQUISITION_DATABASE_FILE` 指向[独立资产库配置](../../config-examples/acquisition-database.properties.example)，`CONTROL_KAFKA_SOURCE_CREDENTIALS_FILE` 指向[现有安全文件](../../config-examples/kafka-source-credentials.properties.example)。仅预览时只读 security、sasl、ssl 前缀的属性，正式消费另需原有 source.bearer。两个普通 Properties 文件均不展开 Spring 占位符。地址、口令、委托令牌不下发到页面。
5. 工作台沿用 [Nginx 同源代理](../../config-examples/README.md) 的 `/api/control/` 入口。连接已授权的空间，打开「数据接入」，选择主题与分区，填写起始位置和条数。按需修改流 ID、流修订、解析修订及字段。已有修订可点「读取已登记声明」。采样后切换报文核对设备时间和字段，填写各设备的采集点 ID，确认整批登记后打开目录。

## 采集点定位与返回

[工作台验收记录、真实目录与五档视口对照](workbench/README.md)

工作台按当前空间展示服务授权的一个 Kafka 连接。流 ID 和两种修订按精确值查询，初值沿用单值点样本。登记前可取消勾选某台设备。保留的每台设备须填写所有声明字段的点号。若 Kafka 不可用，可通过「查历史修订」直接读取目录。

目录按设备加载，筛选范围为已加载的采集点。选中一行后点「进入绑定」，可打开带原引用的业务资产入口。例如测试空间的 `?space=plant-a&view=assets&source=kafka.lab.tempA&stream=pump-temperature&streamRevision=1&parserRevision=3&point=cp1de`。刷新需重新登录。接收页按空间、来源和双修订复查目录，取回设备 ID、字段路径、类型及单位。仅凭名称或类型不能代选。引用失效时不显示绑定候选。

「取消并返回目录」恢复同次会话中的筛选、滚动位置和选中行。直达链接没有原列表时按同一引用重新定位。链接不含筛选词、原报文或凭据。此入口只预选采集点，业务点用途确认、泵实例维护与绑定写入由资产页面负责。

## 接口与恢复

公共前缀为 `/api/control/spaces/{space}/acquisition`。所有请求使用现有用户 Bearer。POST 请求使用 JSON。流声明支持 v1 和[可配置 JSON v2](kafka-json.md)，来源引用和读数沿用 v1，修订、位置和读数时间均为十进制字符串。

| 请求 | 请求内容及结果 |
| --- | --- |
| GET `/topics` | 返回当前连接的授权主题列表，不枚举集群 |
| GET `/source?topic=…` | 实查集群 ID、主题 ID 和分区。来源为 `kafka.<clusterId>.<topicId>`，同名重建须重新读取 |
| POST `/preview` | 输入 topic、stream、partition、position、limit（1～32）。只读已提交记录，按真实 offset 返回 rawJson、readings。失败记录返回 pointer 和空读数。最多 128 KiB 原文，超限减小采样条数 |
| POST `/registrations` | 输入 topic、stream、devices。每批 1～100 台，每台的 deviceId 和 points 必须完整，每项含 fieldPath 和 acquisitionPointId。可独立登记已知设备。无需提交样本或质量码 |
| GET `/catalog` | 按 streamId、streamRevision、parserRevision 查询冻结声明和 points。limit 按设备计，默认 20，最多 100。nextAfter 非空时用作下一次的 after。离线查历史无需连接原主题 |

登记范围由空间、逻辑流、流修订及解析修订共同确定，每个修订最多 32 个字段。同一修订内一条设备字段只对应一个点号，点号也只属于一个设备字段。先锁定流声明，再批量登记设备与点，核对所有行后提交。点号冲突返回 409，整批回滚。相同批次可安全重试。连接中断导致提交结果未知时，按原修订分页查证，保持批次不变再试。已冻结的同版异文会被拒绝。

样本读取和登记为两次独立操作。预览在拉取前后核实来源，登记时再次核实。来源变更返回 409，须重新预览并更换修订。采集目录只保管声明与点位，不保存 Kafka 原始报文或推进正式消费位点。业务泵、机组和绑定见[资产维护与快照联验](../asset-management/README.md)。
