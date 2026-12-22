# 业务结果、交付与回执契约 v1

单次采样可产生零个或多个业务结果。每个结果按提交时冻结的目标清单展开，每个绑定有一份交付责任。计算是否提交由[分区契约](partition-commit.md)判定，外部是否生效由目标按原交付身份出具证据。两类证据独立保存。

[Java 契约](../execution-plan/src/main/java/io/gewu/platform/plan/ResultDelivery.java) · [生产方与消费方 JSON](../build-verification/src/test/resources/partition-recovery/v1/lost-second.json) · [故障处置与复跑](../build-verification/partition-recovery.md)

[HTTP 交付实现与丢回执联验](http-delivery/README.md)覆盖已提交分区日志、独立目标实效和进程重启查证。

[采样事件与提交回执](sampling/README.md)说明多点同报、同刻拆报和跨重读的归组方式，以及零输出提交与目标尝试如何分别核对。

[均温运行诊断](run-diagnosis/README.md)说明工作台怎样按机组区分等待发布和回执待确认，查证原尝试，并对照冻结版本与最新发布版本。

## 身份和内容

| 名称 | 生成方和有序输入 | 变化规则 |
| --- | --- | --- |
| triggerId | 接入和分组时固定 `sourceInstance, sourcePartition, offset, itemId, groupId` | 来源实例区分同名重建的流。原位置的同一采样子项、同一派生组沿用身份。同温度、同时间的新位置产生新触发 |
| outputId | Worker 按 `spaceId, runScope, nodeId, triggerId, portId, outputOrdinal` 确定业务结果 | 每次触发、每个节点输出端口从 0 确定性编号。先编号再展开目标。序号不同是新结果，跨物理重启或持有者接管不变 |
| effectId | 交付责任按 `outputId, targetId, bindingVersion` 确定 | v1 每个结果每个绑定执行一次动作。A 和 B 分别查证。原责任沿用原版本、目标与序列化字节，不按最新路由补发 |
| attemptId | 控制服务按 `effectId, attemptNo` 确定发送尝试 | attemptNo 从 1 起，每次获准的新发送加 1。查询、超时和补确认都不分配新尝试 |
| payloadDigest | 输出适配器按冻结格式序列化，提交前保存原始字节或受保护引用及其 SHA-256 摘要 | 发送前、目标写入前及接收回执时核对。相同 effectId 更改内容必须报冲突，不能用新摘要生成新身份 |
| receiptId | 目标原子保存 `targetId, effectId, payloadDigest, receiptId` 和效果，适配器按原绑定核验并补全 bindingVersion | 回执证明该效果已生效，可由原请求或查询取得。重复确认返回同一证明。只保存发起记录或收到网络响应均不足以确认 |

身份使用 [PlanningFingerprint.of](../contract-json/src/main/java/io/gewu/platform/json/PlanningFingerprint.java) 对域和上述有序字段列表取摘要。域依次为 `sampling-trigger-v1`、`business-output-v1`、`delivery-effect-v1`、`delivery-attempt-v1`。取 64 位小写十六进制部分，加对应的 `trigger-`、`output-`、`effect-`、`attempt-` 前缀。输入为紧凑 UTF-8 JSON 数组 `[域, [字段…]]`，Identity 和 Revision 取字符串值，long（offset、attemptNo）取十进制字符串，int（sourcePartition、outputOrdinal）取整数。原字节摘要保留 `sha256:` 前缀。

本例为追加型业务结果。运行版本由分区帧记录，冻结绑定版本由 Target 记录。物理 Worker、持有代次、提交序号、网络地址、发送时间和回执不改变业务结果。同一次重试不得更换输出序号、目标或绑定版本。若版本切换新增 B，仅在新版本生效边界后的结果上展开 B，不重建旧帧的责任。

## 交付状态转换

控制服务持有每个 effectId 的唯一进度，和对应计算帧一起登记 PENDING。消费方只能使用从权威存储读取的最新进度。在同一写入边界校验当前授权、原帧可恢复确认、原责任归属、当前状态与尝试号，条件写入新进度。过期回调可交给当前持有者查证，旧持有者无权修改进度。

| 当前状态 | 可采信证据或事件 | 下一状态及责任 |
| --- | --- | --- |
| PENDING | 当前持有者核实原帧、原绑定及原字节 | `reserveDelivery` 分配下一尝试，先持久化 UNKNOWN，再由适配器执行这一次发送。预留写入结果不清时先查控制记录 |
| UNKNOWN | 超时、响应丢失、查询暂不可用、普通未命中、目标只确认收到请求 | 仍为 UNKNOWN，按原绑定和 effectId 查询。保留原尝试，不发第二次写入 |
| UNKNOWN | `Inquiry` 对当前尝试给出 NOT_APPLIED，能排除迟到生效 | 回到 PENDING，按授权和重试预算以原 effectId、原内容发起新尝试。旧尝试的否定答复无效 |
| UNKNOWN | 直达回执或 APPLIED 查询返回目标生效证明 | `acknowledge` 核对目标、绑定版本、effectId 和摘要，持久化 ACKNOWLEDGED 与 receiptId。查询命中只补确认 |
| ACKNOWLEDGED | 重复收到同一回执 | 保持已确认，不发送。不同回执编号报冲突，保留原证明 |
| 任意 | 同身份异内容、目标或绑定不符、回执证据矛盾 | 拒绝写入，保留原状态并暂停该责任，记录冲突交人工核实。禁止覆盖、自动换身份或撤销计算 |

目标的去重登记与效果必须原子生效，证明保留期覆盖平台重放和查证窗口。无法可靠查证时保持未决并升级人工核对。按序发布的同一目标不能越过未决效果，独立目标按各自的责任处理。控制服务在回执持久化并具备恢复保障前保留原责任、尝试与材料。确认写入响应丢失先查本地权威进度，未确认才查目标。

## 双方对照

- [固定样例](../build-verification/src/test/resources/partition-recovery/v1/lost-second.json)中，102 触发 G1 的 30 ℃ 结果。目标 A 的绑定修订是 7，发送内容为 `{"groupId":"G1","meanC":30}`，UTF-8 无换行。Worker 提交 `commit`，控制服务核对 `reference` 后从原责任生成 `attempt`，适配器用其 effectId 和 attemptId 派发。目标写入后丢响应，恢复查询取得 `receipt`，原尝试号仍为 1。
- 重读 103 的 35 ℃ 保持 triggerId、outputId 和 effectId。104 再报同值，内容摘要可相同，但原始位置不同，形成新结果和新交付。V4 同一结果发往 A、B 时 outputId 和内容相同，两份 effectId 互异。
- 现有 HTTP 夹具以 `/effects/{effectId}` 寻址，发送头使用 `X-Gewu-Attempt-Id`。其回执只携带目标 ID、效果 ID、摘要和回执 ID，适配器须从原责任取得冻结绑定，验证实际查证端点。单独的 HTTP 404 或 ABSENT 无法排除在途写入。这里验证身份格式及契约，未改动既有 HTTP 协议。
