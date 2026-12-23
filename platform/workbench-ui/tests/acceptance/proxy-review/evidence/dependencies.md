# FE14、FE15、C56 前置复核

2026-12-23 北京时间。复测基线 [da1e181](https://github.com/dengmawei/multimodal-rule-engine/commit/da1e181400fcbde38a43867f8f4430781d85d2db)，已包含 [#46 首批材料](https://github.com/dengmawei/multimodal-rule-engine/commit/098969b7f9254ef786418cef7d0a102fb3019b5d)。本次未改产品。**完整联验仍为 0/12**，当前增量为单项回归和历史证据对账。原有[两轮 F1 实测](README.md)保留原提交及制品，未移作当前候选证据。

## 依赖现状与签收缺口

截至 10:36，核对 M2 工程议题草案、GitHub 全状态议题及 PR 共 65 条、远端分支和受测提交。三份草案均标注未建单、未启动。未找到相符的远端议题、PR、独立分支或正式验收记录，不能据此推断未公开工作状态。GitHub 编号与工程编号分别核对，例如 [#56](https://github.com/dengmawei/multimodal-rule-engine/issues/56) 属于 FE05。

| 任务 | 当前可以核实 | 尚需补齐 |
| --- | --- | --- |
| FE14，F3～F5 | [TransferReport](../../../../src/run/TransferReport.vue) 仍为 M1 版本，来自 c90a68c。复跑既有交接交互和单分区归档 | 缺 C54 双分区决定及真实界面。p0 仅状态提交 53 后从 54 接续，p1 从 38 接续，旧责任、未知查证与逆向不兼容须分别实测 |
| FE15，F1～F6 | [三泵代理回读](../../../../../docs/asset-pairing/selection/README.md)、[百泵离线预期](../../../../../docs/pump-samples/README.md)、[分组统计](../../../../../operator-examples/member-aggregation/verification.md)和[分目标策略](../../../../../operator-examples/result-output/verify/README.md)可逐项核验 | 缺 C50/C52/C53/C68 同一批对象、同一运行链上的 U、V、H 记录。须引用 FE15 的补绑、直报、订阅游标、实效与查证，未重写其用例 |
| C56，两模式各 F1～F6 | [C40 独立备份](../../../../../docs/raw-backup/README.md)有专项，F1 有文件和受控 API，其他路径有历史索引 | 缺 C41/C52/C54/C68 与 FE14/15 的联合实机证据，以及同候选两线录像、页面授权、故障恢复、控制记录、Worker 与接收端明细。无可交签的 C56 归档，不判定容量或生产准入 |

## 本次可复核的证据

- **版本交接。** [M1 丢响应](../../../../../docs/m1-review/transfer/transfer-switch.json)只有一次 ACTIVATE 写入，查证结果一致。对齐[运行记录](../../../../../docs/m1-review/transfer/results.json)、[回退](../../../../../docs/m1-review/transfer/transfer-reverse.json)与[接收端](../../../../../docs/m1-review/transfer/receivers.json)，原 A 责任从 UNKNOWN 转 ACKNOWLEDGED，同一效果与尝试仅写一次。V4 第 5 代仅状态提交后，V3 第 6 代保留成员、下一位置 5。另一次 V3→V5 不兼容得到 POINT_STATE_INCOMPATIBLE。这里的单分区位置 5 和正向拒绝均不能替代 FE14 的双分区回退。
- **资产与样本。** [选择器联验记录](../../../../../docs/asset-pairing/selection/proxy-result.json)和[首次记录](../../../../../docs/asset-pairing/proxy-result.json)的物理来源不同。复核四个绑定的业务点、采集点、修订及 409/403。仅三泵子集。离线表复算均温 13 行、交付订阅 22 行、计算 216 行全相符。v1 的 P061 缺出口，设计稿为缺入口，二者按各自输入复核。
- **旧环境对账。** 原 M1 复核脚本对照已归档的命令、迁移、分区、目标和环境清理数据。正常均温为 25、30、35 ℃，重读分支末两笔均为 35 ℃，临界前更新和过期补齐分支末值分别为 36 和 37 ℃。本次没有重建历史环境。归档反例 5 项和样本测试 12 项通过。

## 当前构建与复测

Windows x64，Temurin 17.0.19，Maven 3.9.10，Python 3.11，Node 24.14.1，Playwright 1.65.1，Chrome。见[测试摘录及三个算子包摘要](retest.txt)。首次 Maven 运行遇到工作区分支切换，未计入。以下结果来自快进后重新构建和复测。未执行全仓 verify、完整浏览器套件或本轮双部署实测。

| 范围 | 结果 | 限制 |
| --- | --- | --- |
| 当前 UI | 类型检查与生产构建通过，主脚本 SHA-256 为 `ab69c6c9ea6ba11cfac57fe214802ada5d78c84f3351d688e6d4e7716fc89c72`。146 项单测、62 项定向浏览器回归及新增 4 项回放均通过 | Playwright 访问 Vite，接口为固定响应。覆盖百泵初始清单、资产回读不符、原命令查证、失权和过期，不代表服务端已联调 |
| [只读回放](../../../browser/transfer-archive.spec.mjs) | 分别打开[原责任待确认](transfer-both.png)、[仅状态提交](transfer-silent.png)、[回退后进度](transfer-inherited.png)、[不兼容](transfer-unchanged.png)，展开原尝试，四次均无写请求 | 读取归档快照，不连续发起交接命令。回放页面的权限和当前时间由测试宿主提供 |
| Worker 与包服务 | 6 个测试类共 39 项通过。分组和集合统计实际加载 ZIP，历史均温得 25、30、35 ℃。GB20 在 14.999 秒为 40/40，15 秒为 39/40 且无输出，16 秒为 40/40、0.79 MPa | 统计输入为直接注入的行，临界时间由 P062 行回调推进，未验无输入定时失效或上游 U 规则 |
| [输出候选对账](../../../../../operator-examples/result-output/verify/clock.csv) | 结果包静态检查及五个规划通过。按位置、目标、原时间、计划时刻、值、结果 ID 和正文摘要比对全部 19 条候选。前 10 秒每次、变化、周期为 5/4/2，另有 5 条点更新、2 条仅新值周期候选和第 15 秒周期 1 条 | 使用模拟时钟及已计算压差，未联通 HTTP，不能证明订阅 5/1/5 或 H 实际交付 |

## 复跑

从 platform 运行。沿用仓库外隔离 Python 环境、既有前端锁文件和 Maven 缓存。依赖模块允许无同名专项，须逐个核对摘要中的 6 个类及数量，避免空选误判。首次执行 M1 复核漏传目录，补入 `docs/m1-review` 后通过。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
python -B -X utf8 build-support/local-integration/verify_review.py docs/m1-review
python -B -X utf8 -m unittest discover -s build-support/local-integration -p test_review.py
python -B -X utf8 build-support/local-integration/pump_reference.py
python -B -X utf8 -m unittest discover -s build-support/local-integration -p test_pump_reference.py
mvn.cmd -o -B -ntp -pl operator-examples/result-output -am package
python -B -X utf8 operator-examples/result-output/package-operator.py
mvn.cmd -B -ntp -o -pl operator-examples/member-aggregation,operator-examples/result-output -am -Pmember-pipeline test `
  '-Dtest=MemberPipelineIT,MemberSemanticsTest,OutputBranchesIT,OutputMappingTest,PartitionSchedulerTest,ControlledEntryValidationTest' `
  '-Dsurefire.failIfNoSpecifiedTests=false'
python -B -X utf8 operator-examples/result-output/verify/check-archive.py
Set-Location workbench-ui
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- graph-temperature.spec.mjs run-monitor.spec.mjs assets.spec.mjs workspace.spec.mjs
$env:TRANSFER_ARCHIVE_OUTPUT=Join-Path $env:TEMP ('gewu-transfer-' + [guid]::NewGuid())
npm.cmd run test:browser -- transfer-archive.spec.mjs
node tests/acceptance/proxy-review/replay-index.mjs --clock
```

不带 `--clock` 时只读已提交材料。带参数时需先由上述 Worker 专项生成本轮 `worker-service/target/output-plans/clock.json`。本次对账与历史归档相符，仍应在 C56 重新核对真实运行及收据。
