# 正式接收与原始备份联合验收

[任务 #44](https://github.com/dengmawei/multimodal-rule-engine/issues/44) · [原有四种压力报文](../layouts/README.md) · [Kafka 解析](../../kafka-json.md) · [原文保管与恢复](../../../raw-backup/README.md)

## 接口与部署

工作台沿用空间授权的 `GET /api/control/spaces/{space}/acquisition/source?topic=…`。控制面先核实读权、主题和 Kafka 集群及主题 ID，按实际空间、物理实例取得观测，返回前再检查授权期限。新增可选的 `observation` 沿用[原 v1 字段](../README.md#接口和交接)。没有证据的通道省略，两项均无证据时保持原元数据响应。页面点击「刷新来源」重新取数，浏览器按各自有效期自动转为未知。所有时刻都是 Unix 毫秒十进制字符串，页面按北京时间显示。

- **实时接收**由正式单机均温会话 `PointSessions` 记录最近非空 Kafka 批次的接收时刻，观察窗 60 秒。空轮询、来源检查、预览、重刷页面和原文备份均不能续期。过期仍带原来的 `RECEIVING` 样本与有效期，工作台显示停更并保留时间。它只证明收到原文，解析、计算提交和交付要看对应回执。
- **原始备份**由固定 Worker 通过内部只读 `POST /internal/worker/backup-observation` 返回装配状态与本会话最近确认提交时间。控制面用已有固定 Worker 的 OpenFeign 通道和专用控制凭据，查询超时 2 秒。只接受同一 Worker ID、空间和物理实例的回执。观察窗 120 秒。启用、关闭、重试、原文冲突分别用 ENABLED、DISABLED、RETRYING、CONFLICT 表示。可选 `committedAtMillis` 只在归档核对且组提交成功后推进。重试和冲突保留此前的确认时间。精确位点仍需独立核对 Kafka 组。
- **配置**由控制服务 Nacos 项 `gewu.acquisition.backup-worker-id` 指定该采集空间唯一负责备份的 Worker，默认空，保留未知。仅在归属明确且具备固定 Worker 准备接口时设置。需启用 `gewu.run-start.worker-enabled` 和 `gewu.worker-preparation.enabled`，配置既有私有 `worker.origin`、`worker.token` 和对应宿主凭据。指定宿主上该实例没有启用的任务才报告关闭。多宿主分担备份时保持空值。独立备份进程仍可在没有准备接口时运行。旧接口、错配、超时或失联不推断关闭。浏览器拿不到备份凭据。
- **边界**接收时间仅由已有单机取数路径提供。默认 Worker 执行路径没有同等来源回执时显示未知，不能从运行诊断帧或试算反推。未更改执行归属默认值。进程重启不恢复内存观测，同名重建、失权、换空间不得沿用旧实例证据。没有表结构、消费组、提交顺序或写入权限变更。
