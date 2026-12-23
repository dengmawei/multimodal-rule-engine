# 数据输入、同对象关联与基础计算验证

[M2 C44 · #59](https://github.com/dengmawei/multimodal-rule-engine/issues/59) · F2 后端 · 2026-12-23

工作区 m2-c44-field-calculation，启动、重启核对时远端 main 和本地起点同为 `7664da56f1246830e239f63b919f144f192426d2`。代码和测试为 `494c43ca3f25f427aa2782d90dc6e6ed46d2998c`。取证时跟踪分支随后前移至 9650cd1，未合入本分支。

## 复测

Windows、Temurin 17.0.19、Maven 3.9.10。在 platform 下按[仓库构建说明](../../README.md)选用本机已缓存的 Maven 仓库。下列 PowerShell 命令不改全局配置。全新环境先完成依赖准备再以离线方式复测。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$common = @('-B','-ntp','-o','-gs','build-support/maven-central.settings.xml',
  '-s','build-support/maven-central.settings.xml','-Dmaven.repo.local=D:/repo',
  '-pl','operator-examples/field-calculation','-am')
mvn @common verify
mvn @common -Pfield-pipeline test '-Dtest=FieldPipelineIT' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-FileHash operator-examples/field-calculation/target/packages/*.zip
```

专项用 test 阶段取得服务原始类，依赖模块可没有同名测试，须核对 FieldPipelineIT 为 2 项。最初专项编译遇到父 BOM 将包服务 MyBatis 启动器改为未缓存的 3.0.5，测试 profile 已与包服务显式使用的 4.0.0 对齐。未改生产依赖或全局配置。

## 材料与结果

[归档测试](src/test/java/io/gewu/examples/fields/ArchiveTest.java)生成 target/packages 下的 ZIP 和摘要。专项独立重建材料，只在本轮测试空间信任对应摘要。包服务静态检查、受控构造、隔离发现和解析后，Worker 复核 SDK、从 ZIP 加载工厂。在 target/field-plans 下可核对六份节点解析回执和 sdk.txt。本轮展开类目录的 SDK 指纹为 `sha256:b57ac5cfbb4564b917d1b9d22bc644b86a5855217e357a488c84ca68148cf9f7`。不同编译环境须核对同轮材料。

| 2.0.0 ZIP | 实测 SHA-256 |
| --- | --- |
| asset-input | `7f8b1722768a934320deec8818c4d89c3a7be100023feec19a3c7121e1924a57` |
| same-asset | `b7270554443ab7298d40ff5412d3b691c41bf15cab3b6f9901e49094ef7a8198` |
| periodic-asset | `369f271c604584cfd0a9d7c8c090ec802253d880cdb35bf47e0fc9746b3c4478` |
| field-arithmetic | `530dd52783fbdc46f8da0f1d8bee3775612ee62438a9cb67429d05897b825b9e` |

| 验证层次 | 实测 |
| --- | --- |
| 模块及依赖 verify | 5 模块通过。contracts 18、operator-sdk 15、contract-json 52、本模块 7，共 92 项，失败、错误和跳过均为 0 |
| [SDK 样本](src/test/java/io/gewu/examples/fields/FieldSemanticsTest.java) | 单键测试替身。初始入口 0.50、出口 1.20。同报 0.85，同刻两份独立报文 1.00、0.85。仅出口触发得到 1.00，随后入口单报不输出，下次出口更新得到 0.95。5、10 秒计划值 0.75、0.85，25 秒两路过期停发。仅结果、全部、指定模式的业务字段和保留元数据逐一核对。换序、同级引用、固定零、非正额定、单位漂移、溢出隔离和错误授权有正反例 |
| [隔离包与 Worker 专项](src/test/java/io/gewu/platform/worker/host/FieldPipelineIT.java) | 11 模块构建通过，2 项测试无失败、错误、跳过。P101 压差 0.70、平均压力 0.85 MPa，后续压差 0.65、0.80、0.75、0.75、0.85。恢复第 6 秒候选改为拆报，末两笔 0.90、0.85。P102 独立 0.90、0.95。P103 在 14.999 秒有效、15 秒缺项、16 秒恢复。入口为零时 ratio 为空并附 DIVIDE_BY_ZERO，dp 和 mid 仍为 1.50、0.75，补值后 ratio 恢复为 3 |
| 冻结属性 | 同一算术 ZIP，60/75、50/100、24/30 分别得到 80%、50%、80%。零额定在隔离规划时拒绝并返回 FIXED_DIVISOR/P101/load。SDK 样本另验目录变更无触发，旧运行仍得 80%，重新冻结后下一报得 75% |

## 联调边界

- 输入材料由[测试夹具](src/test/java/io/gewu/examples/fields/Samples.java)构造，使用真实 v2 冻结编码、Resolver、SamplingEvent 重投判定。测试直接调用精确输入包，按端口转交实时关联和计算的 SamplingGroupRunner，使用实际 Worker MAP 与候选恢复。外层的连接器、图路由、提交和重读查证由后续宿主负责。未启动服务，无监听端口或外部写入，空间 field-test、运行 field-run，材料仅在当前模块 target 和测试临时目录。
- 周期包在声明定时能力的规划上下文中验证并加载。当前 Worker 组执行器实际拒绝 SAMPLING_CAPABILITY_MISSING。周期正例使用 SDK 测试时钟、TimerAware 和行求值函数。后续须接入受管定时、定时行路由与恢复，不能将样本推断为正式运行。
- 可单独合并模块与 platform/pom.xml 的一行注册，串行合入时保留分组与输出模块。编译和画布按[配置、字段、错误语义](README.md)复核，输出按字段可用性决定交付。未执行全平台 verify、MySQL/MinIO 安装、Kafka/Redis 持久化、浏览器和代理端到端验收。
