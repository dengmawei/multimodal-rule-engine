# 告警固定会话的原号核验和逐笔交付

## 本次证据

生产提交 `183465bd75612656baf1c8d6f9ffb393c4046d47`，父提交 `9512dfc57401f56f708dc41057fd46ec5332c815`。本轮仅完成生产源码核对和离线生产编译。未启动测试、探针、持久回环、数据库、Kafka 或正式服务，未向任何目标发送请求。不沿用旧样本的许可、时效或结果。

在 `platform` 下先核实仓内无凭据配置及原预热缓存目录。以下命令中 `$repo` 取该缓存的本机绝对路径。未修改全局配置。

```powershell
$settings = (Resolve-Path -LiteralPath build-support/maven-central.settings.xml).Path
mvn -B -ntp -o -gs $settings -s $settings "-Dmaven.repo.local=$repo" -pl 'control-service,worker-service' -am '-Daether.priority.SimpleLocalRepositoryManagerFactory=100' '-Dmaven.test.skip=true' compile
```

首次退出码 0，构建结果 `BUILD SUCCESS`。编译结束时 Java 进程数为零。下表数字是编译器报告的生产源码文件数。

| 模块 | 源文件 | 结果 |
| --- | ---: | --- |
| execution-plan | 61 | SUCCESS |
| control-service | 169 | SUCCESS |
| worker-service | 123 | SUCCESS |

## 许可与提交顺序

1. 沿用控制 START 的原计算权。由 `EventDispatch.writers` 读取固定 Worker 的原许可，`AlarmDispatch.issue` 仅给 `sustained-alarm/p0` 的第 2 号写者绑定原交付代次。预留回执只证明准备状态。选定目标的图不能退回审计运行。
2. 新增独立的 `AlarmDeliveryCall`，保留现有 Call 和 Reply。按原固定会话、受理回执、原命令、编译指纹、Start 摘要、计算前沿和交付代次核验。操作名同时进入路由和规范报文，回复还绑定请求摘要和本次调用号。沿用现有授权、固定寻址、无重试及未知结果处理。
3. `alarm-original` 零序只能携带原始起点，不携带效果或尝试。控制侧以本次 START 在最外层提交后记录的最新头核对原命令、持久头、租约和完整明细。仅已核无持有才返回 EMPTY，缺证拒绝。正序逐笔区分 NOT_FOUND、NOT_SENT、UNKNOWN 和 CONFIRMED。查询不创建责任、不取证写账、不授予发送权。历史行已确认后仍保留最新 RESERVE 的原锚和摘要。
4. `AlarmPump` 在首帧前核空，使用签发的集群、主题、主题身份、计算分区 4 和交付分区 5。只接受本次活跃新会话。原事件和 mapping 交接、状态及目标责任由 `EventPartition.alarm` 写入同一计算批。登记时保管候选，只有原批 COMMITTED 才进入交付顺序。内部 mapping 和 count 先完成，随后由 `AlarmPump.run → EventPartition.publishAlarm → AlarmOutbox.publishCommitted` 消费该计算头下的责任，使用原告警事件。
5. 本地 RESERVE 提交后，发送前经 `AlarmFence.beforeSend → AlarmDeliverySession.create → alarm-hold` 请求控制核验。独立 Source 在写事务外读证。锁内依次复核运行、原计算意向和已提交位置、租约、头、完整顺序明细及活跃会话。只有本次精确追加且最外层提交完成才返回 created。重复、未知、超时或只读查实都不能重获发出权。Worker 还要比对原号、独立最新持有摘要、原锚、信封、正文及实际写权。
6. 目标回执经本地 CONFIRM 持久化后，`alarm-confirm` 才请求独立读证结算。控制回调丢应答只读原号。目标答复未知时至多按原尝试查一次，查证轮停领。末笔也须核对控制确认数、计算头及本地释放前沿。未结不返回完成，不凭内部计数推断目标效果。

## 仍然关闭或未证明的范围

- 本提交保留 `AlarmPlan.requireRuntime` 和 `SamplingRuntimeSessions.alarm` 的执行拒绝。当前 `PartitionAuthority.alarmLedger()` 仍使用默认拒绝的 `Source.UNAVAILABLE`。独立 Kafka 读证装配须由统一版本提供，读证本身不授予发送权。
- 最新头见证限同一控制进程、同一活跃 START、固定会话与原代次。重启、整账退回、旧代、失权、缺原件或缺见证均禁止凭旧检查点重建。跨进程最新见证没有实现。
- 未新增公开的交付推进或恢复操作。查证轮后仍有后续责任、控制确认待查或目标未知时，原命令不能重派。后续独立调度及跨进程恢复仍有缺口。编译通过不代表运行、交付、同源五图或性能验收通过。
