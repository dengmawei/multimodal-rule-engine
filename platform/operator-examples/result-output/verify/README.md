# 结果输出与多分支发布 · 离线验证

2026-12-23，北京时间。对应 [#60](https://github.com/dengmawei/multimodal-rule-engine/issues/60)，分支 `dengmawei/m2-c45-output-policy`。启动时工作树干净，基线与当时获取的 origin/main 均为 `9650cd16503311ea9f87fa8933f4860706904908`。实现 `2472f7f0435021aa9244186d41997b47a99c78b5`，逐字段时间兼容与最终测试代码 `94789d65cf4b27966264e121f6be3b7fe3f2eebf`。Windows 11 x64、Temurin 17.0.19、Maven 3.9.10、Python 3.11.9。未开监听端口，示例空间 demo-output、运行 run、版本 v1、阶段 publish、分区 p0、模拟源 demo-source、对象 P101。

## 证据与范围

- 实际构建包 gewu-result-output 1.0.0 的 ZIP 摘要为 `sha256:48c7c2b8003b5d5e830ffc03473f398c295476726eb8ec7729378e7e51f47d81`。包服务 MaterialPreparer 静态检查通过，独立 JVM 对[五个样例](../examples/targets.json)逐个发现端口、解析并与 Worker 冻结节点做全对象比对，均一致。只对本轮自建 ZIP 使用进程内的测试信任清单，不写入部署配置。构建环境变化应重新核对实际摘要。
- [冻结节点](plans.jsonl)按 point、each、change、period、fresh、allowed、derived-point、derived-period 顺序保存。前五项来自压差配置，第六项为集合成功分支，最后两项是按新计算包的 DERIVED、FLOAT64 与 fieldTimes 契约构造的测试行。Worker 经 PassiveOperatorLoader 加载实际 ZIP，执行包规划、工厂与 ReceiptOutput，并将结果交给 OutputBranches、PublicationPolicy，逐步构造真实 PartitionBatch、核对编解码与引用并从 change 恢复状态。
- [模拟时钟](clock.csv)共 32 行。来自本轮 worker-service/target/output-plans/clock.json 的逐步解码，记录每个节点的候选状态、原时间、计划毫秒、原结果与正文摘要。PUBLISHED 表示生成候选点更新或 HTTP 责任。HTTP 摘要逐笔与 ResultDelivery 对照。空栏表示没有候选报文。position 为阶段输入位置，定时步不推进它。
- 源数据来自《压差联验样本》P101 分支的预期计算结果，按 2、4、5、5、6、7 的源位置喂入，时刻为 1、3、4、4、6、8 秒。P102 与初始条件不计入。测试模拟资源授权、时钟和分区提交确认，未读取传感器，也没有运行完整上游计算图或提交实际 Kafka 事务。

| 条件 | 验证结果 |
| --- | --- |
| (0,10] 秒逐次 / 变化 / 5 秒周期 | 5 / 4 / 2。逐次为 0.65、0.80、0.75、0.75、0.85 MPa。仅比较 dp，变化分支忽略第 6 秒同值新采样及变化的 note |
| 周期边界 | 0 秒无首值无责任。5 秒取第 4 秒 0.75，10 秒取第 8 秒 0.85。15 秒默认重发原第 8 秒结果，效果身份独立。fresh 分支关闭重发后不新增 |
| 虚拟点和失效 | 五次独立更新。显式 null 只在有效转无效时产生一次失效更新，恢复同值再次发布。单分支到期不影响其他目标。派生行的字段原时间 2 秒、行时间 4 秒、计划 5 秒分别保留 |
| 集合 | 未授权数组与集合写点均拒绝。两行超一成员、完整正文超 150 字节、间隔不足 2000 毫秒均整份阻断。正常目标在间隔恰为 1000 毫秒时仍收到两行完整候选 |
| 负例和恢复 | 错单位、错修订、缺权限、错字段、空比较、跨空间、错意图、错状态、时钟回退、重复节点均拒绝。相邻重投无新增，同身份异内容拒绝。既有交付进度模型的模拟验证覆盖 UNKNOWN 禁重发、NOT_APPLIED 后重试沿用原效果和字节，拒绝改用其他目标的正文 |

## 复测

从 platform 目录执行。以下为本机离线缓存路径，仅在本次 PowerShell 进程设置编码和临时目录。测试选项只允许不含指定用例的依赖模块空选，逐项核对执行数。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$tmp = New-Item -ItemType Directory -Force -Path worker-service/target/outtmp
$env:TEMP = $tmp.FullName
$env:TMP = $tmp.FullName
$options = @('-o','-B','-ntp','-gs','build-support/maven-central.settings.xml','-s','build-support/maven-central.settings.xml','-Dmaven.repo.local=D:/repo')
mvn @options -pl worker-service,operator-examples/result-output,package-service -am verify
python -X utf8 operator-examples/result-output/package-operator.py
mvn @options -pl worker-service,package-service,operator-examples/result-output -am test '-Dtest=OutputMappingTest,OutputBranchesIT,ControlledEntryValidationTest,SamplingCommitTest,PartitionJournalTest' '-Dsurefire.failIfNoSpecifiedTests=false'
python -X utf8 operator-examples/result-output/verify/check-archive.py
```

首次扩大回归时 ControlledEntryValidationTest 遇到 Windows 临时目录占用。改用工作区私有临时目录后，上述 11 模块 verify 在首版代码通过，423 项，失败、错误、跳过均为 0。首次静态校验还发现修订号正则超出平台支持范围，改用有界数字串并使用 Revision 严格复核。最终补入派生字段时间适配后，重建包并重跑专项及静态和隔离规划验证。专项分别为 3、6、5、5、6 项，共 25 项，失败、错误、跳过均为 0。两轮有重叠，不合计。未在最终适配后重跑完整 11 模块或全仓 verify。

## 集成交接

- 合入时保留 platform/pom.xml 的 result-output 模块及其他并行算子。该模块只依赖公共 SDK，Worker 不直接链接包实现。与当时可见的 c5131a6 做 git merge-tree 预检无文本冲突，未修改 main。新计算包和调度器在基线之后合入，尚未联跑。
- C66 装配精确包和授权快照、冻结单目标绑定与字段类型，执行宿主按原位置去重、在计划边界调度并把候选随整步原子提交。恢复缺口、未知提交、授权撤销按既有分区协议处理。点更新需要后续目录写权、投影和订阅链路验证。
- C49 仅消费已确认的 PartitionUpdate.Output，按目标和顺序键验证队列隔离、限额、网络超时、重试和对端查证。未执行真实 HTTP、外部持久化、代理或 FE09 浏览器验证，未据样本推断正式交付与容量。
