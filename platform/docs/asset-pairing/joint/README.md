# 首页与业务资产联合验收

2026-12-23 · [#55](https://github.com/dengmawei/multimodal-rule-engine/issues/55) · F1 · 首页入口来自 [#45](https://github.com/dengmawei/multimodal-rule-engine/issues/45)。主线基线 `d2c4ade`，页面和验收脚本 `fe4e3c27ac14676f73f92f7e4890e7a863aacdf9`。

## 环境与判定

Windows、Java 17、Node 24.14.1、Chrome 159.0.8154.113。通过 [联调脚本](../../../workbench-ui/tests/acceptance/pump_binding.py) 启动回环 Nginx、临时 Nacos、Kafka 4.1.2、MySQL 8.0.46 和平台服务。新建临时空间，资产库迁移至 V006，使用生产构建的 Vue 页面。账号与测试数据仅用于本轮，浏览器直接访问同源代理。未连接现场设备。

[浏览器绑定](../../../workbench-ui/tests/acceptance/pump-binding.mjs) 与 [首页和资产树](../../../workbench-ui/tests/acceptance/model-review.mjs) 在同一环境执行。用另一个只读凭据经 HTTP 读回目录、关系图和直接部件，按建档数据逐字段比对。见 [回读记录](proxy-result.json)。接口沿用 [资产模型约定](../../asset-model/README.md)，本次未改服务、表或配置。

## 页面联看

| 首页与业务资产入口 | 资产树与成员范围 |
| --- | --- |
| [![首页](home.png)](home.png) | [![机组成员](scope.png)](scope.png) |

| 窄屏首页 | 实例明细 | 窄屏资产树 |
| --- | --- | --- |
| [![窄屏首页](home-mobile.png)](home-mobile.png) | [![设备绑定](asset-mobile.png)](asset-mobile.png) | [![机组范围](scope-mobile.png)](scope-mobile.png) |

## 真实代理实测

| 操作与独立预期 | 结果 |
| --- | --- |
| 登记三台设备的进出口压力，建循环泵模板和三台未绑定实例。按 D061 进入绑定，首次绑定应为 R1，返回应保留筛选 | 从采集目录返回后仍为 D061。按设备检索业务点得到进出口两行，[定位出口](located-proxy.png) 显示 D061.outlet → P061.outlet，绑定 R1 |
| 先误选外部 catalog，再选择 bindings 工作簿。首行是 P061 出口，其余是 P063、P064 进出口 | 页面拦截外部目录。`POST bindings/preflight` 返回第 2 至 6 行均为 ADD。[只选前 3 项](preview-proxy.png)，逐行写入后重传，同顺序返回 3 项 UNCHANGED 和 2 项 ADD。P061、P063 各两项绑定，实例均 R3。P064 仍为 R1 且两点未绑定 |
| 从 [首页](home.png) 进入业务资产，核对 [窄屏首页](home-mobile.png) 与 [实例](asset-mobile.png)。规则、运行、资产授权分开 | 资产编辑账号可以发布和升级。运行读取返回权限不足，首页明确显示无运行观测权限。规则只读提示已改为按业务分别授权。返回首页再进入 [P061](revisit.png) 仍显示 R5 与原两项绑定 |
| 发布 pump R2，追加转速、额定功率并禁用扩展。只升级 P061，旧实例及绑定应保持原状 | [升级预检](upgrade.png) 列出新增 P061.speed、保留两条绑定、待确认 ratedPower 和 GA、U01。升级 R4，确认 [75 kW](rating.png) 后 R5。读回新点未绑定，原点含完整流、设备、字段及绑定修订逐项相等。P063 和 P064 完整对象与升级前相等 |
| 用 P063 模拟 P061 的备用部件，组级仪表由 P064 临时代持。两类投影都不能改变所有者 | [直接部件](instance.png) 返回 P063 R3 及自身两点。增加组级点后读到 P064 R1 的测点，预检并移除后投影消失，三种成员数保持不变 |
| 预检 U01 → GA 后，另一个请求先写入 P061 → P064 生产关联。旧预检不可覆盖新关系 | 旧确认收到 [409](conflict.png)，页面清除目录。刷新后重做预检并确认。最终目录 R18 包含 PART、PRODUCTION、TREE 各一条。另用 P061 旧修订写绑定得到 409 ASSET_REVISION_CONFLICT，只读账号写入得到 403 FORBIDDEN。只读页面无提交入口，属性只读 |
| U01 直属 P061，GA 包含 P061、P063，P061 指向 P064。重复的 P061 只计一次 | [桌面资产树](scope.png) 与 [窄屏资产树](scope-mobile.png) 分别列出直属 1 台、含下级 2 台、含一跳生产关联 3 台。两个机组仍以显式成员为准，均为 R3 |

## 样本与交接

[U01 负载率样例](weights-sample.png) 是独立设计数据。三台泵实际轴功率 60、50、24 kW，额定值 75、100、30 kW。按泵等权为 70%，两机组等权为 72.5%，总功率比 134 / 205 约为 65.37%。这些百分数与真实目录的成员数分开显示。未接入生产遥测或运行快照。

页面检查使用安装的 Chrome，桌面视口 1440 × 900、窄屏视口 390 × 844。检查了首页入口与返回、明细换行、树和范围排列、弹窗横向溢出。窄屏改为上下排列，树与长清单可滚动。此次未覆盖物理手机、生产网络、真实断网后结果未知、运行观测正向授权或冻结后运行。后续规则编排和运行使用实际继承版与精确绑定引用，不能从最新模板推断。2026-12-23，项目负责人已确认首页与业务资产页联合视觉验收通过。

## 验证记录

生产构建含类型检查通过。Vite 提示主包约 540 kB。新资产树单独按需加载。单测 170 项通过。首次并行跑固定样本时，两个用例在创建页面和等待登录框时超时。首轮扩展代理测试在选择关系类型时超时，补充下拉控件的可访问名称后从空库重新执行通过。最终单进程串行复跑固定样本，资产、首页、规则画布和来源目录共 50 项全部通过，沿用原断言和超时。

## 复跑

先按 [联调说明](../../local-integration/README.md) 备好工具与四个服务的 JAR。在 `platform` 执行，`$lab` 指向本机工具目录。报告路径使用新名称。

~~~powershell
Set-Location workbench-ui
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- home.spec.mjs assets.spec.mjs graph-temperature.spec.mjs source-catalog.spec.mjs --workers=1
Set-Location ..
$run = 'joint-' + [guid]::NewGuid().ToString('N')
$env:ASSET_EVIDENCE = Join-Path (Get-Location) "target/$run"
& ./asset-service/target/venv/Scripts/python.exe -B -X utf8 workbench-ui/tests/acceptance/pump_binding.py `
  --assets --mysql "$lab/mysql/bin/mysqld.exe" --kafka "$lab/kafka-libs" `
  --nacos "$lab/nacos/target/nacos-server.jar" --nginx "$lab/nginx/nginx.exe" `
  --report "target/$run.json"
~~~
