# 告警样本配置及跨小时回读 · [#157](https://github.com/dengmawei/multimodal-rule-engine/issues/157)

后续接线与复测见[场景草稿、代理与四包交接记录](scenario/README.md)。下文保留独立样本阶段的结论。

2026-12-27 北京时间。第 3 批可复跑部分。第 5 批真实联调、主线回归与签收待办，沿用本议题。

## 来源和范围

- 仓库 dengmawei/multimodal-rule-engine，工作区 m3-fe22-alarm-editor，分支 `dengmawei/m3-fe22-alarm-editor`。启动时工作区干净，HEAD、origin/main 与远端 main 均为 `fea59ddb1da4c3a4efe5d4c1932c99a5e7363b80`，远端无同名分支。代码及测试提交 `a8a4735042f2151114e572e123a08f50b825e5f0`。本目录单独提交，集成提交尚无。
- FE17 #139 的 `6d5f2ee686eede3f083c108f3309a9770185142d` 已由 #189 合入。复用 [工作台](../../src/WorkspacePages.vue) 的空间授权、图定位与返回，以及 [画布](../../src/components/GraphWorkspace.vue) 的查看权限、撤销、保存和预览，未添加导航入口。
- C77 #140 的 `fdbc947f7a45fd061f1464828842822595e33de0` 已由 #190 合入。两项均核对为启动基线祖先。对照 [ManagedTime](../../../operator-sdk/src/main/java/io/gewu/platform/sdk/ManagedTime.java)、ManagedFrame 和 TimerEventV2，编辑秒数校验安全毫秒范围，按业务时间判定，不调用浏览器墙钟推进状态。前端未执行 Java SDK，正式定时器代次、键域、状态提交仍归宿主。
- FE19 #147 候选 `c618aa983cfda02bbf0d09577f14311e8defe6cb` 和 C89 #155 `5381b35f90160d7946b6e2dfb24bd0ae76ec03df` 仅作接口核对。开发期间远端 main 推进到 `6935e43a1fd218d17ebaa4383daaf91deff8dfca`，已含 C89，期间 workbench-ui 无差异。未将候选合入本分支。C92、C93、C101 在本基线缺失。
- Windows，Node 24.14.1，npm 11.11.0，Vue 3.5.46，Vite 8.3.8，Playwright 1.65.1，Chrome 159.0.8154.113。package-lock.json SHA-256 为 `20E90D8D74AEF3DF363E4EB7BC7F76F4BC45AE93021801BE13504A387309AA6A`。固定响应使用回环 Vite、空间 plant、图 thermal，配置 alarmStudy v1，无服务或部署配置变更。

在规则编排中打开草稿，展开“告警与事件统计 · 样本配置”。切换两份独立样本，写入样本配置后使用原“保存草稿”。[面板](../../src/graph/alarm/AlarmPanel.vue) 仅写 editorStateJson.alarmStudy，保留其他编辑字段，未设置时展示默认样本，未知版本拒绝覆盖。样本不更改节点 configJson，不产生正式试算证明或目标写入。面板内的改接操作会单独修改真实画布草稿连线，原旁路保留，须重新预览。

## 实测对照

[输入投影](../../src/graph/alarm/samples.js) 与[冻结输入](../../../build-support/local-integration/pump-samples/v2/)和[手算表](../../../docs/pump-samples/v2/README.md)逐条核对。D1、D2 为样本本地设备标识。浏览器固定响应由[用例](../../tests/browser/alarm.spec.mjs)提供，未访问正式算子或数据库。

| 操作与预期 | 实际结果 |
| --- | --- |
| 高于 85 ℃ 满 60 秒触发，≤ 80 ℃ 满 30 秒恢复，未知不拼接 | [时间线](timeline.png) 第 40 秒取消触发，50 秒重计，110 秒 A1/E1。150 秒只取消恢复，170 秒重计，200 秒 A1/E2。开启 90 秒，累计超温 110 秒 |
| 零秒立即切换，85 不触发，80 可独立恢复，明确为假与未知分开 | 两段 0 秒时第 0 秒开启，40 秒保持，明确为假模式 120 秒恢复。持续 30 秒时 150 秒先到期再处理缺测。负数禁止写入，冲突清候选，成员替换重计 |
| 按生效时刻统计，整点归后窗，跨窗重新对对象去重 | [小时明细](hours.png) 首小时 6 份、5 个唯一事件、3 触发、2 恢复、2 台、期末 2 笔。次小时 4 份、4 个唯一事件、1 触发、3 恢复、1 台、期末 0 笔。两小时 4 触发、5 恢复、2 台，期初 A0 独立输入 |
| 同号同文不重复计数，异文阻断 | [回读记录](study.json) 整批重放，输入 10 → 20，唯一事件仍 9。异文单测抛 EVENT_ID_CONFLICT。按设备限定身份时跨设备同号允许 |
| 修改对象、范围及去重，保存再重新打开 | R7 → R8，重新登录读到 0 / 0 秒、明确为假、D2、设备内唯一、按机组去重，两小时 1 触发、1 恢复、1 机组。graphJson 结构保持，旧修订链接不安装草稿，查看者不能改接和保存 |
| 判断旁路错接能定位，改接可撤销，不凭名称判定兼容 | 固定诊断 INPUT_EVENT_INCOMPATIBLE 定位 receiver，从 route.matched 改接 judge.out。预览请求仅换一条边，撤销恢复原边，离页返回定位 receiver。无分析、包不可用、代次不符、超连接数或端口不匹配时不提供自动改接 |

## 复跑与失败记录

在 platform/workbench-ui 执行，证据目录可换为本机临时目录。

```powershell
npm.cmd ci --prefer-offline --no-audit --no-fund
npm.cmd run build
npm.cmd test
$env:ALARM_EVIDENCE='docs/alarm-verification'
npm.cmd run test:browser -- alarm.spec.mjs graph-temperature.spec.mjs workspace.spec.mjs
```

- Vue 类型检查及生产构建通过。Vite 主块 542.30 kB，保留超过 500 kB 提示。单测 254/254 通过，含[告警 8 项](../../tests/unit/alarm.test.mjs)。Chrome 固定响应 30/30 通过，含告警 3、原均温画布 14、工作台 11、匹配到的调试工作台 2。未执行全部浏览器套件。
- 初次类型检查报模板事件、数组及可选字段类型错误，第二次模板内 HTMLDetailsElement 仍未解析。补齐声明并移到脚本处理后重建通过。首次专项 Chrome 1/3，非法输入后明细已重建收起，旧修订在装载前被拒绝。重新展开并断言事件行，旧链接核对失效提示且画布与面板均未安装，复跑 3/3。原画布使用 CRLF，按原行尾以 `git -c core.whitespace=cr-at-eol diff --check` 检查。
- 首次 git ls-remote 连接重置，后续重试成功。GitHub 插件需重新认证，改用 gh 核对 #157。提交代码时 Git 报共享 packed-refs.lock 已存在，未清锁，已核对分支提交及父提交。

## 正式联调待办

1. 真实接口、代理、持久化均未验证。未取得同候选的 C92、C93、C101 制品和授权联调连接配置，当前未运行 Nginx。测试中的 sample.receiver、兼容提示和保存回读均为固定响应，不证明服务放行或正式恢复。
2. 在同一候选经 FE19 的 alarm 插槽和 apply 接口绑定精确包、当前节点、修订与配置。由 C101 回读条件字段、对象粒度、有效截止、完整变化、绑定和权限。核对 C89 condition.evaluate.out 保留三态、重复更新和失效，验证只接分流、周期快照或错误单位时实际诊断与修复。继续检查修复后的其余端口责任及整图计划。
3. 用 C92、C93 正式配置保存、重开、预览，按 v2 输入核对事件时间、跨期状态、重放及冲突。核验机组事件不能推算泵数，期末读取权威状态，确认回执未知、重送及多目标等待不修改事件数。重跑授权撤销、旧包/旧修订、冲突、返回、真实代理及持久化。留存同候选配置、包摘要和集成 SHA，供 C104 及协调端核验。
