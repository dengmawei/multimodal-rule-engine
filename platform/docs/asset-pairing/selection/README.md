# 业务测点定位、按实例升级与 U01 口径复核

2026-12-23 · [#55](https://github.com/dengmawei/multimodal-rule-engine/issues/55) · F1 · 基线 `fbfce02fe4980cc4cb7279a12703d18bc690b1d8` · [实现与测试 8bae836](https://github.com/dengmawei/multimodal-rule-engine/commit/8bae8364823c6aad6612c87c339d739eaebd5e34)

## 选择器与回读契约

沿用[已合入的绑定契约](../README.md)。[选择器](../../../workbench-ui/src/graph/PointPicker.vue)按空间接收已校验目录，支持按字段路径、流、模板和单位搜索。单点模式的 `select` 仍返回空间、实例和模板及各自修订、业务点 ID、模板点 ID、点码、类型、单位和独立绑定副本。缺绑禁选，取消只发 `cancel`。原均温机组模式继续按冻结快照核对。预演副本不传给规则画布。

本次未新增 HTTP 字段。按 [AssetDirectory.bind](../../../asset-service/src/main/java/io/gewu/platform/asset/AssetDirectory.java) 核对当前空间的 `POST assets/bindings` 与随后的 `GET assets`。单点回执应为原实例修订加一，回读实例修订应与回执一致。单点与清单共用绑定校验，核对同一业务点、设备、采集点、字段路径和完整流引用，首次绑定修订为 1，换绑在原修订上加一。修订按十进制字符串传输，计算使用 BigInt。单点回读不符在前端报告 `BINDING_READBACK_MISMATCH`，清除旧明细，提示刷新核对，禁止自动重发或以此回执返回成功。

## 固定响应与设计样本

以下截图来自 Vite 和 Chrome。测试在回环接口启动临时端口，HTTP 用例拦截本次页面的请求。三组数据互相独立。

| 入口与操作 | 断言与实测 |
| --- | --- |
| 资产目录按 D061 查找，打开定位业务点，输入 properties.inlet | [选择器](field-picker.png)显示 D061.inlet → P061.inlet，模板 R1、实例 R2、绑定 R1、流与解析各为 1。改查缺绑的 P061.outlet 禁选。取消后保留 D061 和原实例，无写入 |
| 两个同模板实例各有两个绑定。打开资产树预演，只勾 P061，增加振动速度 mm/s | [升级结果](partial-1440.png)显示 P061 模板 R1 → R2，实例 R3 → R4，原两点保留，新增点未绑。切到 P062 仍是模板 R1、实例 R3、两个点。撤销后 P061 也恢复两点，全程零写入。空选择禁用，选中实例的扩展点冲突及全空间 ID 冲突均阻断 |
| 资产树预演 → U01 统计样例 | [桌面](load-1440.png)与[手机](load-390.png)使用《多层资产样例》实际与额定轴功率 60/75、50/100、24/30 kW。三泵 80%、50%、80%，GA 65%、GB 80%。按泵等权 70%，机组等权 72.5%，总功率比 134/205 ≈ 65.37%。P101 额定改至 80 kW 时该泵 75%、GA 62.5%。单独将 P102 转到 GB 后 GA 80%、GB 65%，装置按泵仍为 70% |

保留目录范围原有的直属、含下级、含一跳关联三项去重计数。清单三泵子集运行后依次为 1、2、3。U01 负载率在单独标识的设计样例中计算，不以成员计数替代。两种样例变更均重用原始读数和原始归属，不叠加。

## 本地复跑

Windows、Java 17.0.19、Maven 3.9.10、Node 24.14.1、Chrome 159.0.8154.113。在 `platform` 执行，依赖已安装。

~~~powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp -pl control-service,workbench-service,package-service,asset-service -am package
Set-Location workbench-ui
npm.cmd run build
npm.cmd test
$env:ASSET_EVIDENCE = '../target/fe04-final'
npm.cmd run test:browser -- assets.spec.mjs graph-temperature.spec.mjs source-catalog.spec.mjs
~~~

Maven 选定模块及上游打包、Vue 类型检查、生产构建、143 项单测通过。首轮浏览器负例全页匹配“已保存”，误中调试页说明。复核文本后改为检查资产面板回读错误、无成功提示、无旧明细、恰好一笔请求。[浏览器用例](../../../workbench-ui/tests/browser/assets.spec.mjs)另覆盖清单第二笔 503 后停止、刷新禁选成功行、403 清空、输入节点取消与补绑返回、旧稿迟到响应隔离。[单测](../../../workbench-ui/tests/unit/asset-pairing.test.mjs)核对大修订、错解析修订、错字段、重复行、分页与升级冲突。

最终同一轮 Chrome 回归 38 项全部通过，其中资产 21 项、均温画布 14 项、来源目录 3 项。首轮失败与单项复测不累计。

## 真实代理与持久化

按[隔离联调说明](../../local-integration/README.md)准备专用二进制、Python 3.11 环境及 openpyxl。在上一步的 workbench-ui 目录，按本机路径替换以下变量。脚本分配回环端口、临时目录、独立 MySQL 库、Kafka 集群和主题、Nacos 配置组，启动单独的包、工作台、控制服务和 Nginx。库外临时卷本轮已回收。

~~~powershell
$env:ASSET_EVIDENCE = '../target/fe04-proxy'
python -B -X utf8 tests/acceptance/pump_binding.py --assets --mysql $mysqld --kafka $kafkaLibs --nacos $nacosJar --nginx $nginx --report ../target/fe04-proxy.json
~~~

[脚本](../../../workbench-ui/tests/acceptance/pump_binding.py)在 MySQL 8.0.46 空库执行资产库 4 项迁移，共 14 张表，四库间 24 次未授权读写均返回 1142。以下结果来自本轮本地登记的采集点及真实 API。

1. 通过采集目录选择 D061.inlet，确认绑定到 P061.inlet，返回时保留 D061 筛选。打开业务绑定 Excel，外部目录工作簿被拒并提示转换。改用 [bindings 清单](preview-proxy.png) 后五行初始均未选，仅选择第 2～4 行。提交后重新预检，三行无变化且禁选。
2. [选择出口后返回 P061](located-proxy.png)，可见 D061 的 properties.inlet 和 properties.outlet、对应采集点与业务点。流 pump-pressure 和解析均为 R1。该轮使用本地登记的 D061.inlet、D061.outlet，未连接设计样例的外部目录 cp-061-in。
3. 用 P061 旧修订 2 写入返回 409 ASSET_REVISION_CONFLICT，viewer 写入返回 403 FORBIDDEN。[viewer 回读](proxy-result.json)中 writable 为 false，P061、P063 实例修订各为 3，四个绑定修订均为 1。P064 实例修订仍为 1，两个点均未绑定。脚本退出码 0。

## 交接

选择器、单点校验与只读预演可独立合并。当前授权目录按模板 ID 提供单一修订，预演只保留一轮候选，可撤销后重选。额定功率、部件角色、关系和模板升级不会落库。待 C64 提供多版本模板、实例实际继承修订、直接子件唯一角色只读引用、关系和集合、影响清单与升级冲突接口后，需复核跨版本绑定、旧快照隔离和权限撤销。清单仍为逐行事务，未新增整批锁定。混合部署的真实外部来源与两种部署完整 F1、负责人视觉签收待联合验证。
