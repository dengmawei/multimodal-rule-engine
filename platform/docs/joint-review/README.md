# 双模式业务实机联验

后续[前端复核与交接](frontend.md)已核对独立和混合各六条路径。[补充索引](frontend.json)固定原件摘要与代理行号，分列首页两次返回的事件和观测时刻，并补核静态绑定模板。以下保留首轮记录。

[任务 #123](https://github.com/dengmawei/multimodal-rule-engine/issues/123) · [复跑命令](../../workbench-ui/tests/acceptance/proxy-review/joint.md) · [12 条路径索引](index.json) · [浏览器播放记录](playback.json) · [制品清单](manifest.json)

独立与混合各 6 条实机路径的归一化结果均与预期一致。8 个部署共 1914 条代理请求，按部署去重。两轮版本交接各有 22 条命令决定。70 段不同的 WebM 已由 Chrome 解码并在 25% 和 80% 位置抽查可定位性。受控专项和未覆盖项另列。

## 验证边界

2026-12-26 在授权 Windows 11 主机回环环境执行。候选产品基线 [af0e2e9](https://github.com/dengmawei/multimodal-rule-engine/commit/af0e2e9ca185725f8d5ba2c193539caea2b74172)。联验期间快进到 `2ed2487`，增量为单规则容量测试、报告与测试工具的可选参数。服务生产代码、UI 源码和冻结输入未变。测试驱动、工作台重启修复和测试依赖见 [5c6f63c](https://github.com/dengmawei/multimodal-rule-engine/commit/5c6f63cff89ad35c5b880177815ebcf56f5618af)。取证工具随复核完善，八个部署首尾逐文件核对同一组四个服务 JAR 和 dist 的 22 个文件。按本轮身份追踪动态值，不沿用历史运行的命令或收据。

- 独立部署通过 Chrome 导入本地 JSONL。混合部署通过第二个 Nginx 入口读回受控 HTTP 目录，外部对端只允许分页读取。两边使用相同的设备、资产、时钟和业务预期。百泵的入口、出口分别是 `properties.inlet/outlet` 解析 R1 和 `properties.p_in/p_out` 解析 R2。均温沿用同一 R3 契约。设备码、逻辑空间可以相同，物理来源不可复用。
- 每种模式分别启动百泵、交接、接管、诊断四个隔离环境。每条链从重新登记目录开始，按本轮的空间、来源、命令、事件和目标尝试核对。各链之间只复用输入。经过 Chrome 159.0.8154.113、Nginx 1.31.10、工作台和控制服务，使用 Java 17.0.19、MySQL 8.0.46、Nacos、单节点 Kafka 4.1.2 和按场景启用的包服务、MinIO、Worker 与 HTTP 接收端。目录拒绝后另用只读身份确认未写入。不手工改库。锁竞争只针对测试环境中本轮发布的快照引用。
- Node 24.14.1、Python 3.11.9、confluent-kafka 2.16.2、psutil 7.2.2。与 [#124](https://github.com/dengmawei/multimodal-rule-engine/issues/124) 组合压测错峰。部分功能轮并行，耗时只用于定位，不作为容量数据。
- 时间字段为 UTC，代理为 Unix 秒。归档名 `review-123-7cb8/archive`，每格 `<mode>/F<n>/record.json` 定位原件、权限、录像、失败与复测，按路径关联 [FE16 矩阵](../../workbench-ui/tests/acceptance/proxy-review/README.md)。受控目录保留原始轮次、录像及构建日志。仓库仅含脱敏业务记录、必要截图和摘要。目录 API 的两次 503 为预定故障，真实应用连接失败不计通过。

## 两种部署逐项核对

| 路径 | 独立 | 混合 | 操作、异常和复核结果 |
| --- | --- | --- | --- |
| F1 接入与资产 | [登记](local/batch/directory.json) · [缺绑](local/batch/initial.png) | [登记](hybrid/batch/directory.json) · [缺绑](hybrid/batch/initial.png) | 断页后从第 1 页重取，同版重读。只读写入 403，授权登记 200。100 台中初始 98 台可用，P061 缺出口，P062 直报。补绑后逐点核对 99 对入口和出口。 |
| F2 模板与画布 | [拆分](local/batch/split.png) · [回执](local/batch/batch.json) · [错接](local/batch/rejections.json) | [拆分](hybrid/batch/split.png) · [回执](hybrid/batch/batch.json) · [错接](hybrid/batch/rejections.json) | 消费分母 60/40，排除 P062 后有 60/39 个计算成员、198 项绑定。按草稿修订与原请求复查两份子图，旧修订、重复写和失权均有记录。另用均温图核对包、三条连线和错接源端口，读回有效计划。 |
| F3 结果与发布 | [控制决定](local/transfer/results.json) · [实效](local/transfer/receivers.json) · [未知](local/transfer/activation-unknown.png) | [控制决定](hybrid/transfer/results.json) · [实效](hybrid/transfer/receivers.json) · [未知](hybrid/transfer/activation-unknown.png) | 均温发布与启动分开。撤销候选包、激活超时均未授予写权。丢激活响应后按原请求确认 V4，未结清的旧目标阻断提前回退。A 收到 25、30、35 ℃，B 收到 35 ℃。暂停恢复不重写，仅状态提交后回退到 V3 第 6 代，下一位置为 5。改绑、停止竞争另查命令决定。 |
| F4 测点与订阅 | [接管](local/subscriptions/round.json) · [读回](local/subscriptions/assets.png) · [受限](local/subscriptions/viewer.png) | [接管](hybrid/subscriptions/round.json) · [读回](hybrid/subscriptions/assets.png) · [受限](hybrid/subscriptions/viewer.png) | 两个 Worker 容量顺序互换，接管方向分别 2→1 和 1→2。旧写入隔离，提交 0.70、0.65 MPa。末事件、采样时间、代次 2 和位置 2 一致，受限身份看不到活动。受控投影中常驻、首次、恢复计数 2/1/2。 |
| F5 运行与诊断 | [未知](local/diagnosis/UNKNOWN.png) · [提交](local/diagnosis/journal.json) | [未知](hybrid/diagnosis/UNKNOWN.png) · [提交](hybrid/diagnosis/journal.json) | 缺员位置 2，补齐后位置 3。接收后断连，待交付、未知和原尝试查证分开。接收端只写一次。时间回退报 `EVENT_TIME_REGRESSION`，位置仍为 3。 |
| F6 首页与跨页 | [导航](local/diagnosis/browser.json) · [返回](local/diagnosis/home-return.png) | [导航](hybrid/diagnosis/browser.json) · [返回](hybrid/diagnosis/home-return.png) | 从缺员和回执关注分别进入诊断，逐项核对原空间、图、运行、版本、范围和事件。最新为 V4，返回仍指向 V3、G1、目标 A 的 R7 绑定，保留原筛选和焦点。与 F5 共享一次连续会话。 |

## 四个场景与关联任务

1. **均温**。F3 通过正式代理做发布、启动和单机交接。F5/F6 使用独立的诊断运行，控制进程嵌入诊断探针，真实持久化和接收端核对见两侧 journal。另按 [#105](https://github.com/dengmawei/multimodal-rule-engine/issues/105) 和 [#120](https://github.com/dengmawei/multimodal-rule-engine/issues/120) 核对[双分区专项](dual/activate-query.json)。控制器桥与双分区日志有独立身份，12 个分区切点、两次决定、9 笔实效、1 次查证，订阅计数 1/2/3。旧写权全部失效。
2. **单泵压差**。F1/F2 的百泵真实代理操作复用 [#103](https://github.com/dengmawei/multimodal-rule-engine/issues/103) 的范围预检。[独立](local/batch/operators.json)和[混合](hybrid/batch/operators.json)各自把登记所得的流及两份草稿还原的范围传给 [#89](https://github.com/dengmawei/multimodal-rule-engine/issues/89) 的测试宿主。实际算子、Kafka 与 HTTP 回读，触发时钟、报文和订阅受控。P061 的 0.70 变为 0.40 MPa。F4 使用另一个双 Worker 场景，活动投影由测试宿主登记，不与这两笔压差拼接。
3. **组压差均值与双目标**。受控时序中，GA20 有 60 个有效成员，均值 0.80 MPa。GB20 在 14999、15000、16000 毫秒的有效数依次 40、39、40，P061 到期时输出失效，补齐后 0.79 MPa。A 一次写入，B 接收后丢响应，同一尝试两次 GET，先不可用后确认，每端仅一次实效。另从五笔 Kafka 回读验证[缺口、超保留、恢复](windows.json)，计数 5/1/5，恢复补读 3。与 F4 两笔接管分开。
4. **负载率**。三泵冻结属性样本以 60、50、24 kW 输入实际字段算子，分别 80%、50%、80%，测试宿主按泵等权复核 70%。此输入独立于百泵流。没有把三条规则的自动编排、订阅或功率场景计为生产全链发布。

[#51 原始备份](backup.json)在独立回环 Kafka 与临时 QEMU Linux ClickHouse 25.3.6.56 上核对，与其余部署的 Worker JAR 摘要一致。断连期间混合来源推进 3、正式消费推进 1，恢复和丢应答分别有 6、7 个位置，重启共 9 条、9 个位置。冲突保留原文，混合继续到 4，禁用来源无进度。[#67 多来源目录](https://github.com/dengmawei/multimodal-rule-engine/issues/67) 的恢复与确认在八个部署内各执行一次。[#114 运行监控](https://github.com/dengmawei/multimodal-rule-engine/issues/114) 的原事件与原尝试见 F5/F6，限时取样的细分交互见定向浏览器清单。

## 失败与复测

成功轮次对应受控目录的 a/local/diagnosis、b/hybrid/diagnosis、b 下两种模式的 batch 和 subscriptions、c 下两种模式的 transfer。选取这些完整目录组成 verified，再生成 archive。只采纳同时具备 round.json、代理核对、终局和接收端材料的对应轮次。重复调度遇到已有目录或正在写的日志时没有产出新轮次，不计为通过。

| 影响 | 发现与处理 | 复查依据 |
| --- | --- | --- |
| 字段流水线 | 全量构建后开启两个专项 profile，JointOutputIT 缺 Awaitility。只在 field-pipeline 的测试范围补依赖。 | 同组九个测试类 51 项通过。 |
| 两种模式的工作台重启 | 原独立轮 b 在改绑后重启报 `workbench-service exited`。目录登记后已重启过一次，驱动仍持有旧进程，未能释放当前端口。混合轮 b 沿用相同驱动，主动中止。失败轮未签收，已有输出目录禁止覆盖。 | 改为保留当前进程，整链在新目录 c 重新登记、发布、恢复、改绑和并发停止。原轮、报错和命令材料只留在受控目录。 |
| 原命令查证 | 首轮一次提前回退等待超过客户端 15 秒，沿原请求查到 `PREVIOUS_TARGET_UNSETTLED`。复用同一查证流程到不兼容激活。 | 只对原请求查询，浏览器另显式重放同一身份验证幂等。已确认的写入、预期拒绝和无终局分开判定。 |

[构建及定向用例](checks.json)包含 Maven 离线 verify 23 个模块、961 项测试，专项 51 项，前端单测 216 项。npm ci 和构建成功，保留构建分块体积提示。46 条定向 Chrome 用例采用开发服务器及受控响应，另 4 条采用固定 API 和 Kafka、HTTP，见[独立样本](fixture-local.json)、[混合样本](fixture-hybrid.json)。测试集存在重叠，未相加计算覆盖率。双 Worker 的两轮也经原有 [check.py](../point-dependencies/automatic/check.py) 交叉比较，分别用 round.facts 作为 workers.json，原始 browser.json 不变。

## 复核与交接

从 platform 运行 `node docs/joint-review/check.mjs`，需要 Node 和 Python 3，可设置 `PYTHON` 指向解释器。脚本调用双分区检查，核对三份冻结输入、目录页序和实际回读，复算每格预期、浏览器与控制侧结果，核对八组代理记录、备份及播放索引。仓库文本统一 LF。索引中的 evidence 按 LF 核对，proxyEol 用于复原原始代理摘要。录像重新解码与完整原件核验按[复跑命令](../../workbench-ui/tests/acceptance/proxy-review/joint.md)的最后两步执行。

| 使用方 | 核对重点 | 本轮未覆盖 |
| --- | --- | --- |
| [FE16 #46](https://github.com/dengmawei/multimodal-rule-engine/issues/46) | 按 index 的模式、轮次和对象核对各格 record。查看失败与复测对应的同一运行，尤其是原请求及返回焦点。 | 未将全部模板升级、画布隔离试算、并发防环、限时取样和跨空间撤权排列逐格放到真实代理重演。部分交互只有定向用例。完整前端签收留给 FE16。 |
| [C58 #125](https://github.com/dengmawei/multimodal-rule-engine/issues/125) | 对照产品基线、制品和三份冻结输入。候选变化时重建并复测受影响链，核对部署配置、迁移回退、M1 和容量证据。 | 未接客户外部目录、跨机集群或生产接收端。未做全链自动订阅、多分区交接与两种代理一体运行、长期容量、生产恢复或准入签署。 |

每个 `<mode>/<chain>` 目录内，`directory.json` 记录浏览器身份、分页及独立回读，`round.json` 记录部署、时间及服务数据，`proxy.log` 仅含时间、方法、路径和上下游状态。百泵、版本交接、双 Worker、运行诊断依次为 batch、transfer、subscriptions、diagnosis。受控样本与正式命令按上表分别引用。逐格核验结果只适用于所列操作。录像解码和定位检查仅验证可播放性，不代替人工审片。
