# 关系分组与集合统计验证

[M2 C63 · #63](https://github.com/dengmawei/multimodal-rule-engine/issues/63) · F2 后端 · 2026-12-23

工作区 m2-c63-member-aggregation，初始干净。fetch 后 HEAD 与 origin/main 同为 `fbfce02fe4980cc4cb7279a12703d18bc690b1d8`，代码和测试提交 `0eaaa5da2e38b149388a8a391c251419e510da1d`，历史样本专项更新为 `defcf47b833511ae1eeb644708a1fcfa01c2539f`。沿用公共快照、采样组身份、SDK 和字段规划。只在平台父 POM 增加一个模块，串行合入时请保留同批其他算子注册。

## 重现

Windows 11、Eclipse Adoptium 17.0.19、Maven 3.9.10。按[仓库说明](../../README.md)在 platform 下使用本机已缓存的构建依赖，不更改全局配置。首次构建环境需先准备依赖。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$common = @('-B','-ntp','-o','-gs','build-support/maven-central.settings.xml',
  '-s','build-support/maven-central.settings.xml','-Dmaven.repo.local=D:/repo',
  '-pl','operator-examples/member-aggregation','-am')
mvn @common verify
mvn @common -Pmember-pipeline test '-Dtest=MemberPipelineIT' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn @common -Pmember-pipeline test '-Dtest=MemberPipelineIT#twoPumpTemperatureReplay' '-Dsurefire.failIfNoSpecifiedTests=false'
Get-FileHash operator-examples/member-aggregation/target/packages/*.zip
```

专项在 test 阶段使用服务原始类，依赖模块无同名测试，整类执行 3 项。最后一条专项单独执行 1 项，会覆盖同名测试报告。[归档测试](src/test/java/io/gewu/examples/members/ArchiveTest.java) 在 target/packages 下生成精确材料。只对本轮空间和对应摘要建立临时信任。target/member-plans 下按组、包、配置指纹保留解析结果。本次展开类的 SDK 指纹为 `sha256:b57ac5cfbb4564b917d1b9d22bc644b86a5855217e357a488c84ca68148cf9f7`。不同环境请核对当轮材料。

| ZIP | 实测 SHA-256 |
| --- | --- |
| relation-group-2.0.0 | `c624956941ff33e3e75ccea1af0ab8a925acad10da9f75c094c967c232811764` |
| set-statistics-2.0.0 | `2ad6a16954d77e1fd264ea1cd642dbe596714830c29d1752caf54374be04e91b` |

## 样本和实际结果

- 输入由[夹具](src/test/java/io/gewu/examples/members/Samples.java)构建，采用真实 v2 冻结编码、SamplingEvent 原位置查重和输入、四则包解析的字段契约。独立贡献身份、关系边、除历史重放外的数值、判定时刻及原时间均为测试数据。上游行直接注入，未运行采集和生产压差规则。展示和验收可复用[输入预期](package/member-cases.json)。
- 模块及依赖 verify 共 6 模块，contracts 18、operator-sdk 15、contract-json 52、field-calculation 7、本模块 11，共 103 项，失败、错误及跳过均为 0。[SDK 语义测试](src/test/java/io/gewu/examples/members/MemberSemanticsTest.java)使用单键测试替身记录状态与诊断。四条边去重成三名成员，同刻替代不增加人数。2/3 在全员及 67% 下均等待，66.666666% 通过、66.666667% 等待，人数 2 时得均值 35、最小 30、最大 40 ℃。GB20 缺 P061 仍按 40 名计算，97.5% 恰好达标，GA20 独立 60/60。独立轴功率合计 134 kW。
- 空参与、失效、旧值复活、未来时间、重复成员、缩小分母、未知成员、漏边、跨组边、跨空间、贡献重复、权限映射变化、状态超预算、非法阈值、上游节点变更、单位错配、误选元数据、温度及派生压差 SUM 均有反例。
- [真实包服务与 Worker 专项](src/test/java/io/gewu/platform/worker/host/MemberPipelineIT.java)通过 12 模块构建。静态检查、受控构造、隔离端口发现和规划、ZIP 工厂加载、Worker 的 SamplingGroupRunner 与受管 MAP 候选恢复均使用实际实现。相同两份 ZIP 在 G1 分别处理 ℃、MPa、kW，初次齐员均值 35 ℃、0.75 MPa，功率求和 105 kW，重复上报仍是三票，汇总行实体为组。温度 SUM 在隔离规划返回 NODE_REJECTED 和 SUM_FORBIDDEN/temp。
- 首次整类 3 项使用自建两泵序列，均通过。对照历史记录发现输入不同，更新后单独重跑 twoPumpTemperatureReplay。直接读取[历史四条报文](../../docs/point-commission/normal/results.json)的 de 和 timestamp，D1、D2 映射至 P101、P102，组键使用测试 G2。首报 10 等待，随后 40、20、30 得组级 25、30、35 ℃。只重放业务字段和原时间，原偏移与交付未重放。
- GB20 先报 P061 为 0.70，其余 39 台在 12 秒各报 0.80。14.999 秒为 40/40、0.7975 MPa，15 秒为 39/40 且全员策略零行，16 秒 P061 更新为 0.40 后 40/40、0.79 MPa。14.999 和 15 秒分别注入额外的 P062 行回调，保留 12 秒原时间。该项验证回调判定，不证明无输入定时失效。

## 联验边界

- 未启动监听服务，无外部读写或端口占用。使用 member-test、member-run、模块 target 和本轮测试临时目录。没有执行全平台 verify、数据库、对象存储、Kafka、Redis、浏览器及代理联验，未测吞吐。
- 计算与包可独立合入。后续编译器按[契约说明](README.md)固定经授权的分组边、字段及可加定义，处理跨组展开和状态兼容。当前组执行器只接收原设备 ID 或组键作为实体，测试中设备和成员同码。异码换键、无输入到期、诊断留存、虚拟点撤销、正式事务提交与恢复、输出和 F2 页面仍需对应宿主联调。
