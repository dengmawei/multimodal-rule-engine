# 工作台离线验收记录 · #138

- 仓库 `dengmawei/multimodal-rule-engine`，分支 `dengmawei/m3-c76-workbench-contracts`。启动时 HEAD 和 `git ls-remote origin refs/heads/main` 都是 `b47cce482b49eadcbe24c424d58d5258161fde8d`，工作区干净，远端无同名分支。
- 代码与样本提交 `629ffe6d1fdd7edde46e7815598d6f9fb8058d42`。本记录独立提交，最后一次推送回读号见交付报告。
- Windows 11 amd64，Temurin 17.0.19，Maven 3.9.10，Node 24.14.1，文件 UTF-8。无真实账户、写权、网络来源、存储地址或外部目标。脱敏输入、消息版本和脚本见 [index.json](index.json)，读取说明和错误表见 [README.md](README.md)。
- 固定消息集 2.0.0，线格式 v2，旧草稿和保存样本为基线 v1。案例 `unit-temperature-late-reading` v2，U01，图 temperature 修订 8，前值保持 15 s，窗口 [0,10) s，两泵全覆盖、全员等权。D1 第 0/5/9 秒为 10/20/30 ℃，其中第 5 秒延迟到 12 秒接管，D2 第 0 秒 40 ℃。可信进度在第 13 秒到达窗尾。

## 复跑

从 `platform/` 执行。第一条只筛选新增契约测试，允许上游模块没有同名测试。第二条按默认工程规则执行验证。第三条要求本地 Git 中已有 C72 提交，仅用 git show 读它的 JSON/CSV，不依赖当前工作树中有其文件，也不自动拉取。

~~~powershell
mvn -pl contract-json -am test '-Dtest=Workbench*Test' '-Dsurefire.failIfNoSpecifiedTests=false' -B -ntp
mvn -pl contract-json,workbench-service -am verify -B -ntp
node contract-json/src/test/scripts/check-workbench-window.mjs
~~~

## 实测与预期

- 新增 WorkbenchJsonCodecTest 10 项通过，0 失败、0 错误、0 跳过。README 的 Node 读取示例实际读到了三页、U01、事件 t5、窗口节点以及以下时间线。
- 对齐 C72 后重新执行 Maven verify，2026-12-27 07:30:03 +08:00 构建成功，11 个模块，10 个有测试汇总的模块共 335 项，0 失败、0 错误、0 跳过。其中 contract-json 62 项，workbench-service 177 项。
- Node 交叉检查通过。只读比较 C72 提交 `72953a43767030b94e0ab96084cbfbb4c0735378` 的 `platform/build-support/local-integration/pump-samples/v2/unit-temperature-late-reading.json` 与 `platform/docs/pump-samples/v2/unit-temperature-late-reading.csv`，未合入该分支。对照范围为前值保持均温、迟到时当前值和回执，未用样本算术均值或其他实时指标替代。

| 项目 | 预期 | 实得 |
| --- | --- | --- |
| 版本和页面 | 索引可定位三页、命令和所有错误 | 41 份 v2 消息往返，四份旧格式样本可读。首页与诊断事件均为 t5，修订 8，节点 window |
| 10 s | U01 及时 26 ℃，完整等待 | D1/P101 为 12，D2/P102 为 40。及时分支到点定稿，完整分支没有结果值 |
| 12 s | t5 输入只修正未封闭窗口 | 及时仍是 26 ℃ 且定稿时刻仍是 10 s。完整分支等待，当前 t9 仍为 30 ℃ |
| 13 s | W 到 10 s 才定稿 28 ℃ | P101 对应 s1、t5、t9 贡献 5、4、1 s，均值 16。P102 对应 s2 持续 10 s，均值 40。U01 等权 28 ℃ |
| 目标查证 | 计算提交不表示全部确认 | 13 s 已提交，A-1 已确认，B-1 未知。14 s 只读原 B-1 查得确认，发送计数前后均为 1 |
| 最小向量 | 区分零、部分、缺值与失效 | 零为数值 0，部分为 1/2 泵，缺值与失效均无结果，未观测不填失败 |
| 保存、复核和授权 | 保留精确原文，冲突不覆盖，无权不回传明细 | 旧版改标题保留配置与画布高精度原串，扩展结构只读。同号同文只查，异文拒绝，过期基准冲突。36 个变异反例全部拒绝，含无权泄露及相斥回执 |
| 试算与命令 | 按候选变化重新判定，未知先查证 | 11 个复核场景符合预期，首发和五类计算变更重算，纯布局或说明保留，目标复用须明确决定且四项通过。试算隔离，发布和启动分开查原号 |

## 过程中发现的问题

- 编译时 Jackson 版本没有 DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS。改为 LogicalType.Enum 禁止数字转换，加入数值枚举反例。
- 首轮聚焦测试 7 项中 1 项报错，反例读取器对数字零调用 stringValue。改为只对字符串识别删键标记，保留数字零反例。
- 第二轮聚焦测试发现及时分支 12 s 快照把观察时刻填入定稿时刻。修正为 10 s，保留原时间断言。修复后及对齐 C72 后两次聚焦均通过。
- 对齐 C72 前独立草案使用本地事件名、14 s 观察和 14.5 s 确认。对齐后使用 s1、s2、t9、t5，A-1、B-1 和 13/14 s，补齐 D1/P101、D2/P102，窗口时间与均温不变。页面 WAITING 的值和定稿修订为 null，映射 CSV WAIT 空值和占位 0。
- 交叉检查初版仅按时刻、对象、指标、目标筛选，10 s 取到两行 held。补入分支结果键后，每个预期精确命中一行。

## 未验证边界

本记录只证明当前独立分支的离线协议和本地构建。已跨提交对照 C72 固定预期。C74 运行向量、C75 资源字段与 FE17 三页尚未在同一候选提交交叉验证。案例标签为本地契约引用，未将其他任务未交付的提交或样本当作实测。推送前远端 main 已推进至 `a74acab52312b9817a48ae482e170b8ff985bf34`。本分支保留启动基线，后续需要复核映射并在候选与主线重跑受影响范围。

没有接入真实浏览器、代理、Nacos、正式授权、隔离 Worker、数据库持久化、发布启动或外部目标。查证不增加发送次数是固定回执对照，未观测真实网络写请求。未改动路由、Vue、运行与资产协议，未操作主线或关闭议题。

## 日历版本兼容复测 · 2026-12-27

基于原交付 `f252eafc7d307dc321c5be473e70531df4f7003e`，修复提交 `1b5681616e89810670a10efcad9141d67772e52d`。环境和复跑命令沿用上文。启动时远端分支与本地一致，远端 main 为 `a74acab52312b9817a48ae482e170b8ff985bf34`，未合入其他分支。

- 修复前加测试复跑，12 项中 2 项失败。三条路径和两种来源都误收了 `"v5"`、`"05"`、`"00"`、`"5.0"` 和 `"5e0"`，共 30 个漏拒组合。原因是共用资源标识仅检查 Identity。
- 修复后在 Draft 对非空日历复用 Revision，12 项全部通过。对草稿、保存和预览逐一验证，继承与指定两种来源的 54 个非规范组合全部拒绝。含 `"0"`、`"3"`、`"4"`、`"5"` 和 128 位数的 30 个合法组合均原样往返。非日历资产的 `"v5"`、`"05"`、显式 null 日历和 v1 无损改名测试通过。三条路径均拒绝注入日历 sourceId。
- 通过 git show 只读核对 C75 提交 `1a705ee2d3f1ff368ccd0692a9dba85aef9233e7` 的 AssetResourceRef 与 `platform/contract-json/src/test/resources/metering-calendar/v1/{inherited,specified}.json`。临时离线探针将其 ref 的空间、资源、版本和 source 映射为日历字段，以同一空间 plant 校验三条路径，line 的继承版本 3 与指定版本 4 共六次往返一致。没有将 lineA、energy 当作客户端可提交的来源身份。资产侧授权、原修订来源保留或重解析及缺依据阻止保存的真实服务路径仍待联调。
- 07:46:33 +08:00 完成 Maven verify，11 个模块构建成功，337 项测试通过（contract-json 64 项，workbench-service 177 项），零失败、错误或跳过。C72 固定提交的 Node 对照通过，10 s 及时 26 ℃，12 s 等待且当前 30 ℃，13 s 完整 28 ℃ 且 A 确认、B 未知，14 s 原 B-1 确认，发送仍为 1。
- FE17 继续使用 2.0.0 原索引和全部正例，无字段或页面路径变化。仅 `v2/invalid.json` 增加三个拒绝向量至 39 个。页面不得修剪版本或将数字转字符串后重试。本次未运行 Vue 或浏览器，也未在协调端组合副本上复测。
