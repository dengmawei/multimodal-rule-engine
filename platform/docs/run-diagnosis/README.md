# 均温运行诊断与版本对照

[#26 · C28](https://github.com/dengmawei/multimodal-rule-engine/issues/26) 使用工作台「运行监控」。按规则、机组、节点或操作 ID 搜索，选择首因后进入详情。链接保留原图、运行范围、运行版和事件。实例已替换或事件已变化时按原身份提示。观察冻结不会暂停消费。

## 读模型与授权

- `GET /api/control/spaces/{space}/runs` 复用控制服务的 `gewu.run-start.enabled` 和包服务的 `RUN_VIEW` 委托授权。只返回当前租户、组织、空间和控制服务名下已登记的均温分区。调试任务和旧时间窗口样例沿用自身入口。响应上限为 128 行和 1 MiB，超限返回不可用，避免用截断结果推断全空间正常。
- [运行登记](../../control-service/src/main/java/io/gewu/platform/control/application/PointRunObservations.java) 由持有分区的宿主管理。`Run.from` 校验冻结计划及资产快照，提取实际节点、版本、有效期与目标。`track` 接收分区协调器、只读的最新发布版本提供者及原绑定适配器。每个运行操作和机组只允许一个登记，宿主释放前关闭登记。重启后先恢复日志与授权，再重新登记。没有发布证据时最新版本显示未知。
- [分区观测](../../control-service/src/main/java/io/gewu/platform/control/application/PointRunView.java) 从同一锁内取得日志头、持有许可和各目标队首，再按已提交增量更新每个成员的采样时间。未结责任优先于同目标的新结果。重放只读已提交的最近值，不重算或发送。没有报告的历史、恢复和队列保持空白。
- 运行端通过 `Registration.failed` 报告确定错误，校验 Worker、许可、前驱和已接管输入。换主或新提交后原失败失效。失败只在当前登记内保留，报告不改变消费或提交权限。首因依次考虑确定错误、缺员和交付，四列状态与逐目标记录分别展示。
- `GET /api/control/spaces/{space}/runs/{operationId}/deliveries` 只接受同一范围、运行版、机组、代次和原交付的完整身份。只读查询使用原绑定的固定地址，校验目标回执后再核实当前登记与尝试。查询不发 PUT，不更改日志。协调器独立确认后，刷新才能看到已落账状态。详见[交付协议](../result-delivery.md)。

## 代理验收

2026-12-21，基于 `165d18c` 和本次改动复测。Java 17、MySQL 8.0.46、Node 24 和 Chrome 159。全量 `mvn clean verify` 共 753 项，前端生产构建、107 项单元测试、100 项浏览器回归均通过。以下浏览器经代理的真实服务联验单独核对。

Chrome → 独占 Nginx → Spring 控制服务，经过实际包服务授权。工作台保存均温图，服务编译 V3 并校验准入。MySQL 持有 R1 的两泵及 R2 的三泵快照。Kafka 来源分区 1 按顺序提供四条采样。独立 HTTP 目标 A 保存每次写入和生效记录。

| 页面与定位 | 运行记录 |
| --- | --- |
| [缺少成员](MISSING.png) · 成员关联 | 偏移 1 的 P102 到达时，P101 的最后有效时间为 00:00:00 UTC，恰好满 15 秒。第 2 帧已提交，无输出。 |
| [等待发布](PENDING.png) · 结果输出 | 偏移 2 的 P101 补齐全员。第 3 帧和发往 A 的责任已提交，尚未分配发送尝试。 |
| [回执待确认](UNKNOWN.png) · 结果输出 | A 生效后丢回执。首次 GET 尚不可查，恢复查询后同一尝试返回证明。页面查证和协调器确认分开执行。 |
| [执行失败](FAILED.png) · 成员关联 | 偏移 3 的采样时间回退，Worker 报告 EVENT_TIME_REGRESSION。输入未提交，分区仍在第 3 帧，上一条交付已经确认。 |

核对[浏览器响应](browser.json)与[重开事务日志及独立目标记录](journal.json)。同一轮还检查无凭据、无运行观测权限、跨租户、替换尝试及重复查询参数。记录不含目标地址、令牌、原始消息或服务日志。

**联验边界**　[独占宿主](../../build-support/local-integration/RunDiagnosisProbe.java) 在控制进程内调用实际分区协调器和 Worker 计算类，不提供 HTTP 观测替身。V4 发布元数据由受控场景提供，引用 R2 并新增 B，运行中的 V3 仍使用 R1 和 A。正式发布存储、调度端自动登记、跨进程生命周期及版本切换属于 [#24](https://github.com/dengmawei/multimodal-rule-engine/issues/24) 和 [#25](https://github.com/dengmawei/multimodal-rule-engine/issues/25)。本次不据此认定已完成正式发布或交接。

## 复跑

在仓库根目录使用 Java 17 和 Maven 运行 `mvn -f platform/pom.xml verify`，保留测试生成的四个算子归档。在 `platform/workbench-ui` 运行 `npm.cmd ci` 和 `npm.cmd run build`。按[本机联验说明](../local-integration/README.md)准备独占环境、Python 依赖和 Chrome。以下变量指向本机工具及尚不存在的输出目录，Kafka 参数指向库目录。

```powershell
& $python -B -X utf8 platform/build-support/local-integration/run_diagnosis.py `
  --mysql "$mysqld" --kafka "$kafkaLibs" --nacos "$nacosJar" `
  --nginx "$nginxExe" --minio "$minioExe" --output "$evidence"
```

[浏览器断言](../../workbench-ui/tests/acceptance/run-diagnosis.mjs) 经同源代理按首因筛选、点击实际节点并检查定位身份。宿主退出前重新打开事务日志，对照帧摘要、事件 ID、目标、尝试、效果和回执。只归档本页链接的文件。
