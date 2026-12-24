# 运行诊断与短窗口对比联验

2026-12-24 北京时间，任务 [#76](https://github.com/dengmawei/multimodal-rule-engine/issues/76)。基线 `9842a69`，联调代码 [948d95c](https://github.com/dengmawei/multimodal-rule-engine/commit/948d95cdca5ae4b2e90015173cb38d04ce338af7)。前端复用[试算断言](../../rule-trial/joint/README.md)、只读图、首页和运行列表。沿用 #74 的失效与订阅记录、#69 的原目标查证。这里只验诊断页面和关联接口，不变更首页任务 #45 的状态。

## 从首页到原请求

[独立来源](local.json)和[混合来源](hybrid.json)各从 Chrome 修复 P061 并保存的 198 个角色开始。P062 有直报压差，只参与统计。Java 加载本机构建的算子包，三个运行段分别提交到独立 Kafka 日志，重新打开核对原文和位置。目标 A 和 B 是独立回环 HTTP 接收器。Chrome 由 Vite 提供页面，登录、目录、授权、轮询和时钟投影由测试适配器提供。运行值、失效点、隔离值、投递和两次查证均与 Java 返回逐项对照。页面只写过一次补绑和一次草稿保存。

| 路径与独立预期 | 实测与核对 |
| --- | --- |
| F5 短窗口。P061 为 0.70，另 39 台各 0.80，均值 0.7975 MPa | [取样截图](hybrid-comparison.png)中位置 99、100 分别对应 12 秒和 14.999 秒。输入摘要不同，同位置两版摘要一致。V3 与独立 V4 两条结果均为 0.7975。取样途中刷新成功，15 秒后自动停止。 |
| F4 满 15 秒剔除 P061，分母仍为 40 | [GB20 自然到期](local-expired.png)后 39/40，无均值。GA20 保持 60/60。V 明确提交 INVALIDATED，H [接到失效](local-invalidated.png)，周期决策为 NO_VALUE。 |
| F4 16 秒 P061 变为 0.40，预期 (39 × 0.80 + 0.40) / 40 | [恢复](local-recovered.png)后 40/40，实测 0.79 MPa。 |
| F5 到 18 秒尚未到下一周期 | [等待](local-period.png)保留 16 秒的原值和原时间，无目标请求可查。 |
| F5 到 20 秒各发送一次，B 生效后丢回执 | [查原尝试](hybrid-unknown.png)第一次不可用，第二次[确认原回执](hybrid-confirmed.png)。B 接收记录为一次 PUT 和两次 GET，输出、效果、尝试及载荷摘要一致。只有刷新到已结清记录后才撤掉查证入口。 |
| F6 从首页进入运行，按目标筛选后返回 | 两轮均从 3 个运行进入 4 行观测。筛选 B 后只剩看板转发，事件定位 H-GB20-20000。返回后仍筛选 B，焦点回到原行。 |

短窗口使用同一份已提交压差序列，在不同运行标识和包实例中独立执行相同计算配置。候选只有内存输出，未接入写入器或交付客户端，关闭资源后才交给页面。授权与窗口归属是联调配置，未给生产运行添加采样权限。采样上限、断档、撤权、换版、提前停止和迟到响应走浏览器固定样本。归档测试另外删除成员和释放证明，逐条结论均收紧为证据不足。

## 真实代理复验

另用本机独占 Nginx、MySQL 8.0.46、MinIO、Nacos 和 Kafka 复跑 G1 均温规则。浏览器加载生产构建，读取实际 Control 接口，未拦截业务响应。控制服务测试宿主装载 Worker 计算类，用真实图修订和两份冻结快照驱动分区。V4 发布元数据由探针指定。该路径独立核对运行诊断、权限与查证，没有把均温图当作百泵在线服务。

- [浏览器记录](browser.json)中的图为 `4afe63a7-c667-4e54-8497-14884200bb6b`，运行 V3、最新 V4、持有代次 1。8 次运行请求均为 GET。成员关联、结果输出和端口可定位，服务未授予取样时按钮禁用。[缺员](MISSING.png)后从[首页返回](home-return.png)，保留正式版、原事件、节点和筛选。
- [目标 A 丢回执](UNKNOWN.png)后先查未知，再以同一尝试查回。重开[事务日志对账](journal.json)，接收器只收到一次写入，生效一次，同一效果查证三次，含协调器查证。无凭据、跨租户、权限不足、替换尝试和重复参数均拒绝。
- [第四次输入时间倒退](FAILED.png)未提交，保留第三帧和已确认回执。首轮浏览器在 25 秒内未见缺员，第二轮发布检查返回 503，均记为失败。探针改为先确认第二帧提交再开始浏览器计时，分开启动负载后第三轮完整通过，未延长页面断言时限。

使用[隔离工具与服务制品](../../local-integration/README.md)，在 platform 执行下列命令。每轮用新的输出目录。本机 Nacos 另加回环监听限制。

~~~powershell
& $python -B build-support/local-integration/run_diagnosis.py --mysql $mysql --minio $minio --kafka $kafka --nacos $nacos --nginx $nginx --output $diagnosisOutput
~~~

同步 `6fb3a7e` 后复测 PointRunObservationsTest、PartitionCoordinatorTest、PartitionPlacementTest 和 PointExecutionOwnerTest，30 项通过，含与前一批重复的用例。代理使用同步前构建的制品。新增调度方法和可选启动参数未改变本次代理路径的调用方式。本轮未跑全量 Maven verify。

## 复跑

Windows 11、Java 17、Maven 3.9.10、Node 24、Chrome 159、Kafka 4.1.2。按[百泵联验](../../pump-journey/linked/README.md)准备独占回环资源，在 platform 执行。先运行其中 47 项 Java 定向测试，随后执行下列命令。切换 Maven 配置曾清理 FieldPipelineFixture，首次联验因此失败。compile.py 现在将该夹具编入探针目录。修复后两类来源及订阅缺口恢复共 3 项通过。

~~~powershell
python -X utf8 workbench-ui/tests/acceptance/pump-journey/compile.py
Set-Location workbench-ui
node --test --test-concurrency=1 tests/unit/*.test.mjs
node node_modules/@playwright/test/cli.js test rule-trial.spec.mjs run-monitor.spec.mjs --workers=1
$env:PUMP_JOURNEY_LINKED='1'
$env:PUMP_JOURNEY_EVIDENCE='../target/pump-joint'
node node_modules/@playwright/test/cli.js test pump-journey.spec.mjs --workers=1
~~~

前端单测 199 项和固定场景 Chrome 回归 26 项通过。两种来源均在本机执行。未覆盖跨机接管、生产集群和真实用户授权的百泵在线取样。后续服务接入需按运行、节点和事件授权可选样本字段，缺少授权继续禁用。
