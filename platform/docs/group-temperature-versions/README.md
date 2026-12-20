# 实时均温算子包与版本验证报告

对应 [议题 #15](https://github.com/dengmawei/multimodal-rule-engine/issues/15) 的 C10 验收。2026-12-20 在 Windows 本机使用 Java 17、MySQL 8.0.46/InnoDB 和 MinIO 独立测试空间复核。原始 ZIP 先经包服务接纳，独立验证 JVM 构造 Planner 与 Factory，随后从受保护的对象重新取材规划。未向生产目录上架。

[完整引用与验证清单](references.json)记录每份 ZIP 的 SHA-256、资源清单摘要、验证尝试、宿主 SDK 指纹、版本决定和持有记录。[离线 v1 计划](../group-temperature-plan.md)继续用于对照，它的占位摘要不参与准入。

| 包及精确版本 | 算子类型 | 输入 → 输出 | 配置和边界 |
| --- | --- | --- | --- |
| point-input 1.0.0 | gewu.point.input | 接入读数 → reading | 固定流、解析修订、模板点、字段与快照。宿主按授权提供快照，跳过未选点码 |
| member-association 1.0.0 | gewu.member.association | sample → members | 以组为分区、泵为 MAP 键。两泵均满足 0 ≤ 年龄 < 15000 ms 时发出完整集合 |
| set-mean 1.0.0 | gewu.set.mean | collection → average | 两个不同成员逐泵等权。温度单位 ℃，不按上报次数加权 |
| result-output 1.0.0 | gewu.result.output | result → 目标意图 | 保留触发事件、规则版本、目标和绑定修订。宿主拥有提交与回执责任 |
| set-mean 1.0.1 | gewu.set.mean | collection → average | 用于独立升级演练，显示名明确逐泵等权，计算语义与 1.0.0 一致 |

## 上架和引用

1. 按[配置说明](../../config-examples/README.md)完成迁移。包服务继续使用按空间和摘要授权的信任清单。先核对本批 ZIP 摘要，再经上传、接纳、安装和实际宿主验证。Java 17、后端 SDK 主版本 1、前端桥接主版本 1、契约 wp01-candidate-1。关联包声明 KEYED_STATE_V1，状态 latestByAsset 使用 public-value-json 修订 1，每组最多两项、16384 字节。
2. 受管包必须同时匹配包名和类型。安装 AVAILABLE 后，目录的 selection 仍为 PENDING_REVIEW。空间管理员核对验证报告后，向 `POST /api/t08/spaces/{space}/catalog/{digest}/versions/{action}` 提交字符串字段 requestId、expectedGeneration、reason。LIST 表示审核通过并上架，RECOMMEND 设置本空间该类型的推荐版，RESTRICT 阻止本次验证继续获得新引用。主体由认证取得。超时保留原请求全部字段重试，不能更换请求号推断原结果。
3. 同一摘要的状态序列是待审核、已上架、限制新引用。推荐只影响显示，后一次推荐不会给旧节点改绑。受管包仅 LISTED 或 RECOMMENDED 可供新节点选择，已有非受管包沿用原目录准入。目录分页只提供提示，获取 GRAPH、PLAN、RUN 与首次规划取材时由包服务在材料和目录锁内核对。重验产生新代次，旧决定不自动继承。
4. 工作台服务携带用户与委托身份，使用 `POST /api/packages/spaces/{space}/plan-references`。字符串字段为 referenceId、requestId、planId、packageDigest、operatorType、expectedGeneration、validationAttemptId。计划使用独立引用 ID，与图共用请求去重和关闭门。回执中的 graphId 在此用途为计划 ID。通过 graph-reference-requests/{requestId}、graph-references/{referenceId} 和 graph-references/{referenceId}/close 查证与释放。运行持有者另经 RUN 接口获取精确引用。关闭 RUN 不释放 PLAN，限制新引用也不会撤销已有 RUN 材料。
5. 宿主按本次授权投影 RELATION 资源，输入要求 group.read 和 stream.read，关联要求 group.read。输出校验每个 EXTERNAL_RESOURCE 的目标 ID、bindingRevision 和 result.publish。配置示例不提供权限。宿主必须在运行时复核快照及目标，不能用推荐版、同名资源或最新版补齐缺失证明。

## 验证结果和范围

- **构建**。在独立源码目录执行 Maven verify，20 个模块成功，690 项测试通过，无跳过。逐一计算重建的 5 个 ZIP 的 SHA-256，与实测文件、对应的 .digest 文件及本次清单一致。当前目录说明按本批 ZIP 重新生成，已用工作台的引用核对脚本比对 5 个版本、8 次决定和 4 组持有记录。旧版目录验收报告保留原构建的历史摘要。
- **包服务**。五份材料都通过公共静态检查与实际受控入口验证。清单保留静态阶段原有的 NOT_VERIFIED 项，页面权限、业务回调等由各自阶段负责。版本服务拒绝未经上架的引用及提前推荐，原请求重放返回相同决定。先推荐均值 1.0.0，发布引用后改推 1.0.1，再限制 1.0.0。旧版新建图引用、计划引用、运行引用和规划取材均返回 VERSION_NOT_LISTED。用旧尝试绑定新版返回 CATALOG_VALIDATION_ATTEMPT_CONFLICT。
- **引用**。四个 PLAN 和四个 RUN 引用分别持有原材料。切换推荐版后逐个核对摘要、代次、验证尝试并读取原 ZIP。以导出时 ACTIVE、结算后释放为准。测试结束后移除本轮安装，未留下活动租约。清单中的 ID 仅供追溯，不能复用为部署授权。
- **Worker**。使用同一批 SDK 和契约字节，从 RUN 导出物加载四个独立 JAR，执行真实回调。位置 100、101、102、103、103、100、104、105、106、107 依次触发 25、30、35、35、36、37 ℃ 六次输出意图，目标 A 修订 7，规则 V3。两次重放不增加意图，同值新位置 104 仍触发，14999 ms 有效，15000 ms 等待补齐。缺失资源、错误流和绑定修订、未授权目标、重复或替换成员均有拒绝验证。
- **工作台**。Vue 类型检查、生产构建与 76 项单测通过。Chrome 分批通过 40 个协议夹具用例，其中 workbench.spec.mjs 的 13 个用例已在补齐编辑者授权后整组复跑，包含待审核与受限版本不出现在画布选项、切换推荐后原节点不被替换。浏览器用例独立于实库测试。
- **边界**。计划持有者和控制服务由测试驱动扮演，运行指纹由本次四份真实规划回执构造。Worker 消费保存的受保护材料副本。未在此项验收常驻调度、状态故障恢复、远程 Worker 会话或 HTTP 实际送达。授权和代理测试使用独立的 HTTP 夹具。与后续完整规则发布联调时需重新取得本次部署的宿主证明和引用。

## 复跑

从 platform 目录运行。首条命令在 [group-temperature](../../operator-examples/group-temperature) 的 target/packages 下生成五份独立 ZIP 和对应 .digest。构建前确认 Java 17、UTF-8 和 Maven 3.9.x。第二条只在已授权的专用 gewu_it 数据库和 gewu-it-packages 桶 wp01-t02/ 前缀执行。设置 GEWU_IT_MYSQL_HOST 和仓库外连接文件绝对路径变量 $connections。先按包服务迁移说明准备基础表，测试显式执行引用、版本及读取表升级。连接失败不能视为通过。

```powershell
mvn -B -ntp -pl operator-examples/group-temperature -am test
mvn -B -ntp -pl package-service,worker-service -am test `
  '-Dtest=TemperatureVersionsIT,TemperaturePackagesIT' `
  '-Dsurefire.failIfNoSpecifiedTests=false' "-Dt02.connections=$connections"
mvn -B -ntp verify
```

在 platform/workbench-ui 目录执行以下命令核对本次归档清单并复跑工作台测试。需具备项目声明的 Node.js 版本与本机 Chrome。

```powershell
npm.cmd ci
node tests/acceptance/package-references.mjs ../docs/group-temperature-versions/references.json
npm.cmd run build
npm.cmd test
npm.cmd run test:browser
```

实测入口为[原包验证与引用](../../package-service/src/test/java/io/gewu/platform/packages/admission/TemperatureVersionsIT.java)和[Worker 复验](../../worker-service/src/test/java/io/gewu/platform/worker/host/TemperaturePackagesIT.java)。两者按 reactor 顺序执行，package-service/target/temperature-versions 存放同次验证的原材料、快照、解析节点和报告。每次运行会生成独立的空间、验证尝试和引用 ID。
