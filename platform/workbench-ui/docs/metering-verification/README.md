# [#146](https://github.com/dengmawei/multimodal-rule-engine/issues/146) 计量关系与日历编辑实机记录

本页记录独立交付时的固定响应验证。后续 C80 合并候选的实接口、隔离 MySQL、生产构建 Chrome 与 Nginx 证据见[真实代理联验记录](proxy/README.md)。

2026-12-27，Windows x64 10.0.26300，Node 24.14.1，npm 11.11.0，本机 Chrome 159.0.8154.113。浏览器使用 Playwright 1.65.1 的 chrome 通道、无头、单 worker、零重试。页面走 Vite 本机回环地址，测试在浏览器网络层提供固定 JSON 响应。无数据库、Nacos、真实授权或代理配置参与。实服务签收仍待联调。

## 版本及责任范围

- 分支 `dengmawei/m3-fe18-calendar-editor`。开工时工作区干净，远端没有同名分支。HEAD 与 origin/main 同为 `23372c691475908e012140a6644aca483d7f4f7e`。
- FE17 #139 通过 #189 合入，分支末提交 `6d5f2ee686eede3f083c108f3309a9770185142d`。复用当前空间的工作台会话、同源客户端、原资产定位与补绑入口，回归原窗口证据和权限清理。
- C75 #137 通过 #185 合入，合入提交 `c75218560a7a68ae3469765221b0d6e754a5455c`。使用 [v1 原件](../../../contract-json/src/test/resources/metering-calendar/v1/README.md) 的 calendar-v3、calendar-v4、inherited、specified、scope、calendar-errors、scope-errors、time-zones。以 Java ProductionCalendar 和 MeteringScope 核对校验位置。资源 v1 与工作台 v2 仅作字段映射，不跨样本空间拼装。
- C80 #143 的 Java 交付为 `88ef23ab1486cd41017b3721cff2ef10e7b77a11`，#193 合入 `888911ac3c5c64b27b13b48f67d3eb2b4fb34644`。两提交的 asset-service 无差异，后者与开工基线的 workbench-ui 树均为 `f7e30a555b6f63bc9cf2d62b30612cbd110c81f8`，v1 样本树均为 `275480aa0327ce2181c4e73ef5ecb760fad6eed3`。对照维护说明和 MeteringResources，Java 服务没有工作台 HTTP 路由。
- [最小 HTTP 清单](../metering-http.md) 和预检提交 `be1cfd7e447013acc717cafa1437c7e92581f5c3`。Vue 页面与测试交付 `bea5b768c228c850d90ae73c40db546bb5783b13`。证据提交可从仓库根执行 `git log -1 --format=%H -- platform/workbench-ui/docs/metering-verification` 回读。当前任务尚无与正式 HTTP 同批的集成提交或主线验收结果。
- Vue 3.5.46、Vite 8.3.8、TypeScript 5.9.3。编辑器按需加载 @js-temporal/polyfill 0.5.1，用于时区转换及回拨偏移选择。package-lock.json 的 Git 对象为 `a5da520d00e3ee8d5e021271904f5ea4c9d24ed8`，playwright.config.mjs 为 `b65f75981509b8f86bc8cf6e55d59e4124814299`，vite.config.mjs 为 `acf1708574e9c7cdefc897737d26da61957790a3`。没有新增部署配置。

## 日历与计量关系

在业务资产中选择实例或机组，打开“日历与计量关系”。选择已发布版本查看继承来源、时间线和可见影响。编辑新版时按生产日期调整交班，空档需明确标记未排班。新建日历默认显示上海当天 08:00 日切的未排班区间，发布前请按现场时区和班表调整。对照版本时可分别预演班次、生产日和自然日的交接边界。

计量范围按业务点维护覆盖对象和直接分表，另选目标和测点检查能否相加。缺绑可返回实例补齐。发布后按原版本回读，修改默认日历须另行确认，原有规则保持原版。若结果待核实，请在当前弹窗查证原版本，避免重复提交。关闭弹窗会清除未发布内容和当前查证上下文。

## 实际运行范围

| 层次 | 执行结果 |
| --- | --- |
| 工作区构建与 Node | vue-tsc 和 Vite 通过。全量单测 246 通过，失败、跳过和取消均为 0 |
| 既有 Chrome 回归 | 开发期间分组运行，190 通过，耗时 11.6 分钟，含原补绑、目录、权限、窗口与旧修订返回。该轮在最终样式和离开资产时清理弹窗的修改前启动 |
| 交付提交回归 | bea5b76 在工作区重新执行标准构建及 246 项单测，全部通过。另复跑上述 190 项中的 assets.spec.mjs 全部 24 项，24 通过，耗时 56 秒 |
| 新增 Chrome 专项 | 交付代码固定响应 9 通过，耗时 49.9 秒，覆盖桌面 1366 × 1190 和窄屏 390 × 844 |
| 隔离副本 | 在本工作区临时目录分别用 git archive 提取 bea5b76 的 platform/workbench-ui 和 888911a 的 platform/contract-json/src/test/resources/metering-calendar/v1。使用 npm.cmd ci --offline，再执行构建、专项 Node 和专项 Chrome。构建通过，21 项单测与 9 项浏览器测试全部通过，浏览器耗时 23.6 秒。下方三图取自该轮。未启动 Java 进程 |
| 正式代理及真实库 | 未执行。888911a 缺索引、精确版本、发布和默认日历的工作台 HTTP 接口，不能据样本判定通过 |

## 复跑

在本分支的 `platform/workbench-ui` 依次执行。专项浏览器截图在 playwright-report/metering 的各用例目录。仅归档合成数据弹窗。

```powershell
npm.cmd ci --no-audit --no-fund
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- --grep-invert '计量资源固定响应'
npm.cmd run test:browser -- assets.spec.mjs --output=playwright-report/assets
npm.cmd run test:browser -- metering.spec.mjs --output=playwright-report/metering
```

进入“业务资产”，选实例或机组，打开“日历与计量关系”。真实宿主缺路由时页面提示无法核实资源，测试不依赖生产界面的样本开关。专项用例见 [Node](../../tests/unit/metering.test.mjs) 和 [Chrome](../../tests/browser/metering.spec.mjs)。

| 预期 | 实测及适用范围 |
| --- | --- |
| 生产日、跨午夜、交接和检修 | [日历实机图](calendar.png)。固定响应下 lineA 继承 V3，17 日检修 11:00 至 12:00 不拆白班。V4 的 18 日白班 08:00 至 21:00 共 13 小时，夜班到次日 08:00 共 11 小时。19 日夜间未排班单列。到期上界 20 日 08:00 不含 |
| 版本及影响预演 | V3 与 V4 有两日差异，展示授权投影 energy R8 / shift。18 日 08:00 是班次及生产日共同边界，自然日冲突。19:00 三视图两侧共 6 个冲突。20:00 仅检查班次时新版白班仍开放。没有执行在线切换 |
| 定位缺班与重叠 | V4 次班开始改 22:00 提示缺班，20:00 提示重叠，定位 /days/1/shifts/1/startMillis。同步调整首班结束后可发布 V5，再读 V4 仍为 11 小时夜班。Node 逐条匹配 8 个日历反例的错误码与指针 |
| 时区与历史版本 | 纽约跳时空洞被拒绝。回拨选择两个偏移分别命中 05:30Z 和 06:30Z。旧版按原引用回读，错版与缺版均不回退。[窄屏实机图](mobile.png) 为 390 × 844 只读首屏 |
| 加总、分列与补绑 | [计量关系实机图](scope.png)。M11、M12 对 A、B 可加，追加 M01 后只可分列。7 个加总反例逐项核对，并检查间接包含、环路和无效倍率。缺绑 M12 返回实例 B。仅校验计量覆盖，读数完整性另由消费方核验 |
| 保存、发布及回读 | 固定响应下保存 V4 为本级默认、撤销后继承 V3。仅传目录修订和工作台四字段，发布 v1 不含 sourceId。空目录能新建日历和计量范围。写后错版时禁写，原版本查证一致才确认 |
| 结果未知与并发 | 计量倍率 9007199254740993.125 保持字符串。发布 V2 后模拟 503，查证仅 GET，写请求共一次。目录冲突 409 重新读取，不自动重发。同层多来源提示冲突 |
| 授权及返回 | 只读资产无编辑入口。读写两种 403 均清除旧来源和定位。返回原实例时保留原对象。以上均为固定响应，未验证正式鉴权链 |

首次构建在表单事件 EventTarget 和资产数组类型处失败，改用显式表单处理和 Vue 属性类型后通过。初次截图中午夜标记换行，调整定位并在桌面和窄屏复核。保留 Vite 主包超过 500 kB 的告警，未修改构建阈值。

## 正式联调缺项

沿用原议题和同一候选。协调端补齐 [四条资源路由](../metering-http.md) 后，在受控空间准备实例、机组、业务点、上级默认、可见及不可见持有者，分别用有权、只读和撤权身份经正式代理复测上表。保存后刷新、再次登录读取原引用，核对 V3、V4 及原规则修订未漂移。验证相同版本幂等、同号异文、过期目录、缺版、跨空间、写后断开和仅按原键查证。记录真实请求状态、代理与服务版本、授权范围、持久化结果及集成 SHA。不得上传凭据。

本页预览不能确认已切换规则。实际继承解析、持有、所有开放分支的共同边界复核与运行交接在宿主完成。尚未验证真实代理、数据库、双模式数据源、全年续段、服务端到期巡检及 FE23、C104 的消费链。未合并主线、关闭议题或工作区。
