# 均温隔离试算与节点调试

[议题 #23](https://github.com/dengmawei/multimodal-rule-engine/issues/23) · C21 · [四节点契约](../group-temperature-plan.md)

## 操作与报告

在规则编排中打开已保存的有效均温计划，在「执行计划与诊断」选择「隔离试算」。默认加载[固定样例](../../build-verification/src/test/resources/group-temperature/v1/readings.jsonl)前四行。可编辑为 1 至 32 条按事件时间排列的 JSON 报文，每行最多 4096 个 UTF-8 字节。空行不占位置。展开首列查看原文，蓝色温度表示本行替换的贡献。输入、执行范围或修订改变时丢弃旧报告。

| 试算位置 | 原始采样 | P101 贡献 | P102 贡献 | 关联结果 | 整图拟输出至 A R7 |
| --- | --- | --- | --- | --- | --- |
| 0 | D1.de 10 ℃ | 10 ℃，位置 0 | 尚未采样 | 等待 P102 | 无 |
| 1 | D2.de 40 ℃ | 10 ℃，位置 0 | 40 ℃，位置 1 | 全员有效 | 25 ℃ |
| 2 | D1.de 20 ℃ | 20 ℃，位置 2 | 40 ℃，位置 1 | 全员有效 | 30 ℃ |
| 3 | D1.de 30 ℃ | 30 ℃，位置 3 | 40 ℃，位置 1 | 全员有效 | 35 ℃ |

[整图画面](whole.png) · [整图响应](whole.json) · [关联节点画面](associate.png) · [关联节点响应](associate.json) · [三次读取对照](comparison.json)

两个报告的图、修订、计划指纹和快照摘要须一致。首两条时间均为 1767225600000 ms。后两次更新 P101 时，P102 继续使用原采样时间。达到 15000 ms 后保留 P102 旧读数并标为过期，等待重新采样。缺员时不能缩小分母。

## 2026-12-21 本机验收

C21 通过。Chrome 159 经 Nginx 在同一个已保存的 R1 上先执行整图，再执行到成员关联。两份响应的采样、成员状态与集合逐条相等，关联报告的四行均没有均值或输出。整图的 35 ℃ 仅存在于试算报告。三次读取的分区帧摘要、Redis 完整内容摘要、交付身份与接收端文件摘要均相同。交付载荷摘要与接收端对应文件逐一匹配。

| 隔离区正式基线 | 试算前 | 整图后 | 关联后 |
| --- | --- | --- | --- |
| 分区 0 最近来源位置 | 702 | 702 | 702 |
| 提交序号 / 下次处理位置 | 3 / 23 | 3 / 23 | 3 / 23 |
| P101 / P102 最近值（℃） | 20 / 40 | 20 / 40 | 20 / 40 |
| 已确认交付 | 2 | 2 | 2 |
| 目标 A 的 PUT / 落地次数 | 2 / 2 | 2 / 2 | 2 / 2 |
| 目标 A 实收均温（℃） | 25、30 | 25、30 | 25、30 |

同轮使用 MySQL 8.0.46、MinIO、Nacos 和实际安装的四份算子包。Java 17 全量 Maven verify、前端生产构建、107 项前端单测和 100 项 Chrome 回归通过。另以独占实例运行 trial 用例，使用本机回环限制启动 Nacos。

## 计算与隔离边界

- [接口](../../workbench-service/src/main/java/io/gewu/platform/workbench/graph/api/GraphWorkbenchController.java)接收 `POST /api/workbench/spaces/{space}/graphs/{graph}/point-trial`。正文仅含 `graphRevision`、`planFingerprint`、`selectedNodeId` 和原始字符串数组 `messages`。整图传 null，指定节点传本修订的节点 ID。需要图读取、DEBUG_RUN、SAMPLE_RESULT_READ 及本次规划所需的包、资产和目标许可。响应禁止缓存。
- [工作台](../../workbench-service/src/main/java/io/gewu/platform/workbench/graph/application/PointTrials.java)校验保存证明和包引用，按当前授权重新编译，核对完整计划与当前修订。使用这次规划已核验的冻结快照、有效期及输出绑定。试算支持均温四节点，按单个虚拟分区顺序执行。位置从 0 开始，每行代表一次新上报。同值也可触发新结果。未选设备跳过，解析错误或已选采样的事件时间倒退则整次失败。
- 工作台和 Worker 共同调用 DataStreamJsonCodec 与 [PointGroup](../../execution-plan/src/main/java/io/gewu/platform/plan/PointGroup.java)。执行到输入只解析选点，执行到关联只更新最近值并检查集合，执行到均值才计算，最后一步按目标生成拟输出。每次请求独占内存中的最近值和位置，完成或失败后释放。没有 Kafka 消费者、Redis 写入、正式分区提交、交付尝试或 HTTP 发送。
- 对照使用本机独占的真实 Kafka 分区日志、Redis 镜像和 HTTP 目标 A。正式基线由[分区探针](../../build-support/local-integration/PointRecoveryProbe.java)使用本轮同一 R1 快照和前三条采样建立。每次核查从新 JVM 重读日志与镜像，不修复状态。正式来源位置由探针固定，从 700 开始，检查分区提交位置和镜像中的来源位置。未启动生产集群或提交 Kafka 消费组位点。

## 复跑

按照[本机联验说明](../local-integration/README.md)准备依赖和独占的回环环境。仓库根目录执行以下命令，输出目录应为新路径。归档测试生成四个安装包，联验安装前核对各包摘要。浏览器通过 Nginx 连接工作台、包服务和控制服务，另有固定 Worker 供启动检查。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -ntp -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci
npm.cmd run build
npm.cmd test
npm.cmd run test:browser
Pop-Location
python -B -X utf8 platform/build-support/local-integration/point_workbench.py --case trial `
  --mysql "$mysqld" --kafka "$kafkaLibs" --redis "$redisServer" `
  --nacos "$nacosJar" --minio "$minioExe" --nginx "$nginxExe" --output "$evidence"
```

[浏览器断言](../../workbench-ui/tests/acceptance/point-admission.mjs)按输入位置核对每次贡献和拟输出。[联验脚本](../../build-support/local-integration/point_workbench.py)在试算前、整图后、关联后比较分区进度、状态、交付回执、请求顺序和目标目录内容摘要。任一差异都使验证失败。
