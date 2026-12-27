# 五场景预检和保存联验

[接口与升级对照](../../../../scenario-planning.md)。本目录为本地受控样本，JSON 来自 2026-12-27 的 verify，只整理缩进。每份包括建图请求、同一草稿和计划预检快照。电量两种路径分别见 METER 和 POWER。包摘要来自本次生成的 ZIP，重新构建后应以实际制品为准。初次两轮复跑仅 PRESSURE 的模拟输入字段顺序不同，影响快照摘要及依赖它的指纹。

## 候选与使用证据

干净起点和启动时 origin/main 均为 22171dea9cc721550785b85891b8dd7c364a13fe。实现 2dc70003f2f10474eb61a408e76137b4b1d06fe2。按协调要求合入 C98 #169 固定 99672843d3920fe8ccb47d18b35fcb81b2dc9ea6，分支合并 a90c86e7102a31e6318fe4a5ca5454f30fb3b661。保留 plugin-verifier 与双方测试依赖并去重，GraphRunPreparation 和 V008 未改。联验代码 f64aa6554f92dd797b60bfbe2add0bc3841f2893。主线集成提交待协调端填写。

| 前置 | 主线合入 / 开发版本 | 使用与核对 |
| --- | --- | --- |
| C76 #138 | 04bd3a4 / 9d3b5a9 | WorkbenchMessages.Resource 和 contract-json 的 workbench/v1/draft.json，沿用五字段草稿 |
| C80 #143 | 888911a / 88ef23a | HttpPointSnapshots 读取计量资源，MeteringResourceJsonCodec、MeteringScope.requireAdditive、日历 |
| C87 #153 | 13ab954 / f59b15d | 两阶段原件经 OperatorPlanAdmission.Proof.capture，受管能力按 ManagedProfile 复核 |
| C90 #159 | 6683972 / af9593c | PRESSURE、REALTIME，资产输入、关联、字段运算、关系分组和集合统计 2.0.0 |
| C91 #160 | 9ab5eff / eb93556 | WINDOW，窗口统计到同窗，保持法有效截止 |
| C92 #161 | 423c100 / 07f9f0c | ALARM，具名条件到持续告警 |
| C93 #162 | ec0535e / dbf43e8 | ALARM，显式事件映射到机组计数 |
| C94 #163 | d5b4563 / d33b971 | POWER，功率积分 |
| C95 #164 | 95e7158 / ba8e12f | METER，表底差值分班次、自然日，受管算子 1.0.0 |

Windows 11、Temurin 17.0.19、Maven 3.9.10、Node 24.14.1、npm 11.11.0。配置以联验代码的 application.properties、config-examples/nacos/workbench-service.yaml 和 properties.example 为准。scenario-forms.json blob 9dff3fb66eeae27ebda16f2d563eb50a70f49d65。时间许可默认 []，测试按 plant 空间和绑定摘要显式注入。

## 复跑

从 platform 执行，先 verify 生成包。第一次完整构建之前应确保本机依赖缓存已备齐。

```powershell
mvn -o -B -ntp -pl workbench-service,asset-service -am verify "-Dscenario.archives=true"
mvn -o -B -ntp -pl workbench-service -am test "-Dscenario.archives=true" "-Dtest=ScenarioPlanningTest,HttpPackagePlanningClientTest,TrialReplayIT,ScenarioTrialMaterialIT,IsolatedTrialTest" "-Dsurefire.failIfNoSpecifiedTests=false"
Set-Location workbench-ui
npm.cmd ci --offline --no-audit --no-fund
npm.cmd test
npm.cmd run build
```

- 联合候选 verify 共 568 项，含 workbench 193 和 asset 27，失败、错误、跳过均为 0。定向联验 29 项全部通过，与 verify 有重叠。UI 246 项通过，vue-tsc 与 Vite 构建通过，有大于 500 kB 的分块警告。初次使用 npm.ps1 被本机执行策略阻止，改用 npm.cmd。
- ScenarioPlanningTest 在归档模式读取 14 份实际包、核对清单与摘要、用 PluginClassLoader 加载规划器。HTTP 使用本机受控目录回复，资产、时间、授权、保存协调提交与存储为测试替身。输出在 workbench-service/target/scenario-snapshots。初次编译的 DataInput 同名与跨包访问 authorize 已修复。窗口错配最初由模拟服务抛出异常，按业务拒绝协议返回后仍断言 INVALID 和定位，未放宽生产校验。

| 操作 | 预期 | 本次结果 |
| --- | --- | --- |
| 六条路径 | 仅准许通过编辑预检 | 六份 PRECHECKED、PARTIAL，无执行计划 |
| 压差错接、缺点、断线 | 定位并阻止执行 | SCENARIO_EDGE_MISMATCH 指向 join.inlet 和 inlet，POINT_MISSING 指向 /members/P1/points/outlet。断线可存 INVALID，重放、异文冲突已测 |
| 错窗、时间能力、计量 | 拒绝范围与能力不符 | equal 的 /window、保持截止、严格进度、能力缺失及 UNPROVEN_ADDITIVITY 均阻断 |
| U01 换 U02 | 重新解析成员、日历和许可 | P3 和新日历生效，旧许可失效，撤权 403。模板参数保留，旧布局和目标未复制，越权目标阻断 |
| 历史回读 | 未知扩展及精度保留 | 原始 v1 图串及编辑器串一致，未验证旧格式重存 |
| 新 WINDOW 草稿 | 同修订回读，缺材料拒绝执行 | MVC 保存后修订 2 图和编辑器一致，隔离接口 409 GRAPH_PLAN_NOT_VALID |
| C98 独立基准 | 既有获准原件可取得信封 | 窗口、告警各自修订 1 原图及隔离计划 200。该基准没有覆盖新表单的受信来源 |

未接入真实 MySQL、已安装包目录、在线资产及权限、Nacos、浏览器、代理和 Worker。未获本机隔离 MySQL 可执行文件及授权配置。后续与 FE19、FE21 至 FE25、C103 复测表单与画布、精确安装与持有者、同修订试算和撤权，主线回归及关闭由协调端处理。
