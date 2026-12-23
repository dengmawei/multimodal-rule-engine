# 从 D061 到 P061 的业务绑定

后续复核见[业务测点定位、按实例升级与 U01 口径对照](selection/README.md)。下文保留首轮实现及联验记录。

[#55](https://github.com/dengmawei/multimodal-rule-engine/issues/55) · F1 · 2026-12-22 · 基线 `056fe72` · [实现与测试 408a247](https://github.com/dengmawei/multimodal-rule-engine/commit/408a2471bf0cac497180604ca345974db4423108)

## 实机复核

在业务资产中按设备、采集点或实例查找。打开「定位业务点」可按来源缩小范围，选择已绑定点后回到原实例。单点维护也可从数据接入进入，选 D061 的入口，核对 P061、用途与单位，确认后返回目录。工作台记住上次入口，再次进入单点页时用「打开资产目录」回到完整目录。

| 操作 | 独立预期 | 固定 HTTP 样本实测 |
| --- | --- | --- |
| 打开业务绑定 Excel，先选[外部目录文件](../../contract-json/src/test/resources/source-catalog/v1/local/catalog.xlsx)，再换[五项样本](../../workbench-ui/tests/browser/fixtures/pump-bindings.xlsx) | catalog 不能用于二级绑定。五项初始全不选，勾选第 2～4 行后只写三项 | [桌面](preview-1440.png) · [手机](preview-390.png)。三笔按 P061 出口、P063 入口与出口的顺序提交，实例基准分别为 2、1、2。再次预检三行无变化 |
| 按 D061 查找，选择出口 | D061 的进出口各有一个业务点，同名字段不可代替实际绑定 | [桌面](located-1440.png) · [手机](located-390.png)。回到 P061，显示 D061.outlet → P061.outlet，绑定修订 1 |
| 在 P061 打开资产树预演，下级 G2 包含 P061、P063，关联 P064，设置 100 kW 和进出口角色，模板增加功率点 | U01 直属 1，含下级去重 2，再计树内成员的一跳关联去重 3。每台泵多一个未绑定点，既有四项绑定不变 | [桌面](tree-1440.png) · [手机](tree-390.png)。R1 → R2 保留四项，关闭后原实例仍为两点，写请求数不变。扩展点冲突拒绝整次预演 |

这里的 G2 为三台泵验证子集中的示例机组。完整[百泵样本](../pump-samples/README.md)另测 P061 缺出口和 P062 直报。三项统计仅适用于 U01 预演，不改变压差生产范围或消费端分母。

## 返回与写入契约

- [PointPicker](../../workbench-ui/src/graph/PointPicker.vue) 的 `singleDirectory` 接收本空间已校验目录，缺绑禁选。取消发出 `cancel`，选择发出 `select`，携带空间、实例及修订、模板及修订、业务点、模板点、点码、类型、单位和绑定副本。绑定包含采集点、设备、字段路径、绑定修订及完整流引用。[单测](../../workbench-ui/tests/unit/asset-pairing.test.mjs)固定字段。未传单点目录时保留均温机组快照选择逻辑。单点返回只用于定位，不能作为运行快照或授权证明。
- [业务绑定模板](../../workbench-ui/public/business-bindings.xlsx) 使用单张 `bindings` 表。按表头顺序填文本，连续 1～500 行，文件不超过 1 MB。来源、流、流修订和解析修订定位一级目录。设备、点码和采集点 ID 必须匹配。实例、业务点和实例修订定位写入目标。只在浏览器解析文件，按流分页请求 `GET acquisition/catalog`，从登记字段取得真实路径、类型和单位。重复键、已占用点、错用途、错单位或旧实例修订不能选择。跨来源同码互相独立。
- [提交逻辑](../../workbench-ui/src/assets/binding-list.js) 使用当前空间的 `POST assets/bindings`，同一实例用上笔回执推进修订，最后一次 `GET assets` 对照目标、来源及两种修订。每笔独立提交，跨实例占用预检只反映读取时的目录，服务端未提供整批锁定。失败停止后续行，不自动重试。刷新、重新预检并按最新实例修订修正剩余行，已相同的项不可再选。
- 异常样本覆盖错误工作表、公式、隐藏行、数字修订、分页游标循环、同源占用、实例修订过时、回读修订不符。第二笔 503 时保留第一笔，第三笔未发出，刷新后第一笔禁选。初测 403 后页头仍有旧实例，改为同时清除当前路由定位，复测通过。

## 真实代理与持久化

Windows、Temurin 17.0.19、Maven 3.9.10、Node 24.14.1、Chrome 159.0.8154.113、Python 3.11、MySQL 8.0.46、Nacos、Kafka 和 Nginx。使用隔离脚本创建新空间、临时主题和空库。writer 通过采集接口登记六个压力字段，assets 建模板和三个实例。浏览器从采集目录单点绑定 D061.inlet，返回原筛选，再从完整资产目录[预检五项](preview-proxy.png)并提交三项。[业务点返回](located-proxy.png)可对照 [viewer 的独立回读](proxy-result.json)。

| 检查 | 独立预期和实测 |
| --- | --- |
| 来源和修订 | pump-pressure 流 1 / 解析 1，来源取该轮 Kafka 实例。P061 和 P063 各两次绑定后均为实例修订 3，四个绑定修订均为 1。D061 两个路径对应 P061 进出口，D063 同理。P064 保留修订 1，两点为空，逐项相符 |
| 冲突与授权 | 按旧实例修订 2 重提 P061 出口，409 ASSET_REVISION_CONFLICT。viewer 写入返回 403 FORBIDDEN，读取 writable 为 false。拒绝后四项绑定与未选两项均符合预期 |
| 初测差异 | 首轮浏览器返回业务资产时恢复了单点入口，等待完整目录按钮超时。修改联验步骤，显式点击「打开资产目录」，新建隔离环境从头复跑通过。首轮不计通过 |

## 复跑与交接

合入包含 #54 和 #57 的 `934ae6d` 后，在 [7182401](https://github.com/dengmawei/multimodal-rule-engine/commit/71824015e2b4e318a060d41a1dbe6d778e879ee2) 按[目录同步入口](../acquisition/catalog-sync/README.md)补充外部 Excel 转 JSONL 提示。重跑生产构建、133 项单测和 `npm.cmd run test:browser -- assets.spec.mjs source-catalog.spec.mjs scenarios.spec.mjs graph-temperature.spec.mjs` 的 40 项 Chrome 用例，全部通过。两轮测试有重叠，不累加。真实代理截图和回读取自文首实现版本。

在 platform 运行全量构建后进入前端。下例按[隔离联调](../local-integration/README.md)准备依赖和 Python 环境。报告文件须为新路径。浏览器截图与联验分别输出。构建、全量 Maven verify、123 项单测、采集与资产及均温编排 43 项 Chrome 测试通过。

~~~powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp verify
Set-Location workbench-ui
npm.cmd ci
npm.cmd run build
npm.cmd test
$env:ASSET_EVIDENCE = '../target/bindings-browser'
npm.cmd run test:browser -- assets.spec.mjs graph-temperature.spec.mjs acquisition.spec.mjs
$lab = 'D:/lab'
$env:ASSET_EVIDENCE = '../target/bindings-proxy'
python -B -X utf8 tests/acceptance/pump_binding.py --assets --mysql "$lab/mysql/bin/mysqld.exe" --kafka "$lab/kafka-libs" --nacos "$lab/nacos/target/nacos-server.jar" --nginx "$lab/nginx/nginx.exe" --report ../target/pump-result.json
~~~

- [浏览器用例](../../workbench-ui/tests/browser/assets.spec.mjs)和[真实代理入口](../../workbench-ui/tests/acceptance/pump_binding.py)共用[五项操作](../../workbench-ui/tests/acceptance/binding-review.mjs)。真实代理核验本地登记、绑定与回读，未测试外部平台同步或压力消息计算。外部目录同步及一级匹配交给 [#54](https://github.com/dengmawei/multimodal-rule-engine/issues/54)。
- C64 编辑接口尚未提供。业务单元、额定功率、部件角色、关联和新增继承点升级只在授权目录副本上预演，关闭即丢弃。未持久化这些变更，未验证删除或破坏性升级。后续接入需核对授权、冲突与原绑定修订，不能把预演数据用于运行。
- FE07、FE08 可按单点返回契约定位。FE10a、FE10 使用已确认成员和冻结快照，补绑不会自动改变生产范围。两种视口的 Vue 页面已留证，待与 FE12 首页一起进行负责人实机视觉确认，尚未推广。
