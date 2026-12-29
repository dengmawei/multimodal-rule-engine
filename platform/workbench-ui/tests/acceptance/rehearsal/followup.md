# 代理失败与同运行多批核账

基线 `5bdfe91b918683de89fda59f6ea90b286f0084e6`。本轮只在工作台测试目录做离线验证。没有启动浏览器、网关、服务、构建或计时负载。以下接线要求供后端取证对照，字段名只用于离线样本。

## 需要后端交付的最小证据

| 责任方 | 同一次运行应能定位的内容 |
| --- | --- |
| 运行宿主 | 运行号、图和修订、冻结计划指纹、物理来源实例和主题、统一时基、截止与排空水位。每批独立标识及分区左闭右开偏移，含首次接管原点和下一位置 |
| 入口 | 来源分区与偏移、原报内容摘要、首次接收时刻。独立保存应发分母，不用末读、生产者回调或目标收据倒推 |
| 各阶段 | 阶段与分区、提交序号、覆盖原报键、上游提交引用、结果键或无输出、内容摘要、提交时刻。与原接管批次相连 |
| 目标交付 | 业务输出键、目标和绑定修订、载荷摘要、效果 ID 和原尝试 ID。逐次发送或查证序号、发起和观察时刻、未知或确认和回执 ID |
| 独立接收端 | 对同一效果单独提供目标、绑定、业务输出、摘要、原尝试、实际生效时刻和回执 ID，能查出多写和少写 |

五图须按同一物理来源的相同分区位置和原报摘要对照五个图修订，逐图独立验证消费范围、边界归属、恢复原点和目标，不串接五次投料。需补跨批状态引用、迟到、空窗、独立时钟水位以及窗口、告警、计量独立目标。分钟功率积分还缺功率点与单位、插值及缺样规则、跨边界覆盖、迟到截止、每设备分钟结果键、计算计划与真实目标确认。首轮全天班表计差分不能据此换算。后端协议、批量发送及恢复语义未定，当前校验器只认夹具内的同批源引用和单次发送，尚未接正式数据。

## 首轮失败的证据边界

- [独立压差](../../review/rehearsal/second-failure.txt)发布及启动各有 200 和原号查询，通道完成后页面查计划返回 409/409，后续页面原号请求没有发出。原件无响应体，不能指定业务码。当前 [SamplingPublication](../../../../workbench-service/src/main/java/io/gewu/platform/workbench/graph/application/SamplingPublication.java) 存在修订资料不匹配等拒绝分支，不能从状态码反推具体分支。计划读取被拒绝也不推翻前面的命令。
- [混合交接](../../review/rehearsal/transfer-aborted.json)由[交接宿主](../../../../build-support/local-integration/point_transfer.py)直接提交 ROLLBACK。代理为 499、上游缺读数。原号 GET 202 后 GET 200，回执 REJECTED / PREVIOUS_TARGET_UNSETTLED。该轮网关核对失败，业务拒绝已确定。缺少依据判定耗时来自何处。后续成功、并跑或独占均不能证明根因。
- [首轮矩阵及失败记录](../../review/rehearsal/README.md)保持原样。新探针不会回填旧轮次的关联号、时刻或响应内容。

## 复算与受控结果

从 platform 使用原 Python 3.11 依赖和 Node，逐步检查退出码。

~~~powershell
$dir='workbench-ui/tests/acceptance/rehearsal'
& $py -B -X utf8 "$dir/test_followup.py" -v
& $py -B -X utf8 "$dir/ledger.py" "$dir/fixtures/expected.json" "$dir/fixtures/observed.json"
& $py -B -X utf8 "$dir/test_rehearsal.py" -v
& $py -B -X utf8 "$dir/check.py" workbench-ui/tests/review/rehearsal
~~~

[独立预期](fixtures/expected.json)和[受控观测](fixtures/observed.json)为人工固定的两批四笔样本，时刻和摘要仅供校验。分区 0 的 [9,11)、[11,13) 属于同一运行。输出 r1 向 A 和 B 各产生一项责任，r2 仅交付 A。

| 观察点 | 入口 | 计算 / 出口提交 | A 生效 / 确认 | B 生效 / 确认 | 差额 |
| --- | ---: | --- | --- | --- | --- |
| 截止 100 | 4 | 2 / 1 | 1 / 1 | 1 / 0 | A 未提交 1，B 原尝试未知 1 |
| 排空 145 | 4 | 2 / 2 | 2 / 2 | 1 / 1 | 全部确认，B 仅查原尝试 |

[核账器](ledger.py)按独立分母和唯一键比对，同目标绑定分别计数，观察点包含相等时刻。未提交、已提交未确认、未知和在途不可相加，后两者属于未确认。漏掉排空证据直接失败。多次查证不得变为多笔效果。[离线测试](test_followup.py)覆盖 11 项，包含同数量替换、跨运行和跨批、帧依赖倒置、目标或绑定及摘要错配、重复发送、查错原尝试、错回执、网关缺失或冲突、非 JSON 及超时。浏览器侧只执行 [Node 受控 GET](check-exchange.mjs)，不启动 Playwright。

## 后续独占实机命令

等重任务窗口结束并取得同一集成候选，按[服务预演准备](README.md)与[旧联验准备](../proxy-review/joint.md)设置本机工具和制品。仅使用获准的回环空卷。`$services` 使用 joint.md 中的八项路径参数。单模式单链运行，失败立即保留原目录，先查原因再用全新目录重试。

~~~powershell
$dir='workbench-ui/tests/acceptance/rehearsal'
$private=Join-Path $env:TEMP ('proxy-followup-'+[guid]::NewGuid())
foreach ($mode in 'local','hybrid') {
  & $py -B -X utf8 -u "$dir/live.py" $mode PRESSURE "$private/$mode/pressure"
  if ($LASTEXITCODE) { throw "保留压差现场 $mode" }
}
Remove-Item Env:JAVA_TOOL_OPTIONS -ErrorAction SilentlyContinue
foreach ($mode in 'local','hybrid') {
  & $py -B -X utf8 -u "$dir/../proxy-review/joint.py" @services --mode $mode --chain transfer --trace-transfer --output "$private/$mode/transfer"
  if ($LASTEXITCODE) { throw "保留交接现场 $mode" }
}
~~~

- 本轮 F3 必须带 `--trace-transfer`。仅提交一次，丢响应时查询原命令，不调用旧幂等专项的显式重放。历史 handoff 的重放断言只对应旧原件。采样保留请求 240 秒、页面等待 95 秒，交接保留宿主 15 秒、原号 202 轮询预算 60 秒和浏览器转发 90 秒。网关禁止重试。
- 每轮新建 `trace.json`。按 round、资源路径和原号的组合摘要 key、单次随机关联号 id 关联。客户端 startMs/endMs 为毫秒，Nginx 结束时刻、总历时、连接、响应头和上游历时均为秒，空值保留未知。只记录受控阶段、动作、状态和格式受限的业务码，不复制正文、原号、查询串、凭据或请求头。既有私有目录中的原始收据、录像和路径日志仍按旧约定管理。
- 单独读 aligned 和 settled。代理缺失、重复、上下游错位即使事后查到明确终局也不能通过。PLAN_REJECTED 只描述有业务码的计划读取拒绝。命令仅当原身份匹配且有明确终局才记 CONFIRMED 或带原因的 REJECTED。202 仅待定，超时、404、非 JSON、未知码、错号和冲突均不得判为业务拒绝。查证失败不得换号或另发命令。新探针与正式后端的实机兼容、真实失败复现、五图同源和分钟集中结算仍待验。
