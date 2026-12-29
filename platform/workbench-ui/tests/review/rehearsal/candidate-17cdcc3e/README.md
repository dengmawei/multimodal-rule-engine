# 双模式本机隔离联验 · 2026-12-29

## 范围与版本

从干净 `c69cab4c080af6d091e9504e53f0f05c320100c5` 合入第二亲本 `c7c0b2c436cefb6d789468ba8dba9a9baf489a4c`，候选 `17cdcc3e90bba852ab9d87ad97afcde59da2a287`，树 `e7e0af5ea4e7ac1882888991736091a331184053`。测试提交 `0d603d4f` 增加截止、客户端时钟及失败材料，`a461dfa3` 修正投料等待。合并后只改测试目录。主线集成、现场和常驻运行均待验。

本机串行独占，每轮使用新库、独立端口、主题和临时账号，服务只用回环。local 为独立目录，hybrid 的外部方为隔离目录服务。使用实际 MySQL 8.0.46、Kafka 4.1.2、Nacos 2.5.2、Nginx 1.31.10，代理轮接四服务、MinIO、工作台和 Chrome 159.0.8154.113。测试目标 A 为文件回环接收器。JDK 17.0.19、Maven 3.9.10、Node 24.14.1、Playwright 1.65.1、Python 3.11.9、confluent-kafka 2.16.2。

在 platform 按[说明](../../../acceptance/rehearsal/README.md)设置工具和 JVM 环境，串行执行 `mvn.cmd -o -B -ntp clean verify`、`operator-examples/result-output/package-operator.py`、workbench-ui 的 `npm.cmd ci --prefer-offline --no-audit --no-fund` 及 `npm.cmd run build`。29 模块成功，Surefire 与 Failsafe XML 合计 1300 项，无失败、错误或跳过。八个 rehearsal/test_*.py 及 test_reference_v2.py 初跑 79 项通过，改等待后重跑 wire_live 和 wire_realtime 共 10 项通过，含新增双钟先后到点与漂移用例。两分钟旧参照各 116 行，原十格归档复算通过。浏览器仅执行下述实机路径。

- [artifacts.json](artifacts.json) 记录四个服务 JAR 及页面文件 SHA-256。[inputs.json](inputs.json) 记录算子包、样本及固定后端脚本和四份 JSONL 摘要。后端 JSONL 只作版本对照。
- [equipment.json](equipment.json) 记录外部工具字节摘要。Kafka 目录按 JAR 名排序，将每行文件名、英文冒号、SHA-256、LF 拼接后计算 UTF-8 摘要。各服务配置取同候选脚本，代理轮的配置摘要在 gateway.configs。交接轮逐文件核 manifest。私有日志、录像及原始交接材料留在本机，未复制凭据、环境文件或设计目录。

## 同源供数

两轮成功报告均使用正式采集登记与精确版本快照。D101 和 D102 各有 inlet、outlet、temp、power，单位依次为 MPa、MPa、℃、kW。目录修订 12，流、组和快照修订均为 1，解析修订 local 为 1、hybrid 为 2。角色、绑定与源实例见各自 registration.json、manifest.json、capture.json。

| 目录 | 北京时间锚 | 单批确认 / 独立回读 | 区间 / 边界 | 最大发送偏差 / 最长确认等待 |
|---|---|---|---|---|
| [local-wire-02](local-wire-02/recheck.json) | 13:35 | 50 / 50 | 48 / 2 | 52 / 52 ms |
| [hybrid-wire](hybrid-wire/recheck.json) | 13:39 | 50 / 50 | 48 / 2 | 26 / 25 ms |

每轮只供一批，0 至 120 秒每 5 秒两个设备依序各一次。分区 0 空前缀至 EOF 50，分区 1 仍空。逐行核原报 UTF-8、摘要、样本身份、物理位点和 LogAppendTime，read_committed 独立回读。两个成功目录的复算均与在线报告一致。独立环境已销毁，历史前缀不能证明首报仍有效。

[local-wire 首轮](local-wire/failed.json) 13:32 锚，produce 阶段 ValueError，仅留四笔回调确认，无独立回读，判失败。原等待只比较单调钟，本机 GetTickCount64 分辨率 15.625 ms，前四笔双钟相对差为 −4、−2、−7、−5 ms。没有第五笔拒发读数，无法认定根因。新等待要求两钟都到原计划点，等待中也检查漂移，未改 100 ms 漂移、1 秒发送偏差和 10 秒 flush 上限。保留失败目录，在新空主题复测，无旧批补投。

## 分段代理

每轮 reviewer 经实际浏览器和网关核图修订 1、发布启动、原号及撤权。预签范围 PRESSURE 为 [0,2)，REALTIME 为 [0,4)，每段最多一份。16 段各一 POST 两次原段 GET 均为 200 且摘要一致。首笔 A 已生效后丢回复，原尝试 GET 先阻断再查到，每轮有一段只排空、不推进；该效果均无第二次 PUT。两轮压差独立 dp 读数均为 0.7、0.8，两轮均温均为 25、30、35。

`observation.json` 在投料前冻结同机观察起点和加 15000 ms 的诊断截止。下表按 A 端原子移动前后时刻减起点计算，末查是最后一次原段 GET 返回的相对毫秒。每一对上下界来自 receipt-events.tsv，文件时间、请求到达和查询时刻均未用作生效时刻。

| 目录 | 段数 / 排空段号 | A 生效区间 ms | 截止内 / 跨界 / 之后 | 末查 ms |
|---|---|---|---|---|
| [local-PRESSURE](local-PRESSURE/segmented.json) | 3 / 2 | 11304–11306，72553–72555 | 1 / 0 / 1 | 80014 |
| [hybrid-PRESSURE](hybrid-PRESSURE/segmented.json) | 3 / 2 | 11679–11681，70197–70198 | 1 / 0 / 1 | 78073 |
| [local-REALTIME](local-REALTIME/segmented.json) | 5 / 3 | 32354–32356，77937–77939，93085–93086 | 0 / 0 / 3 | 99245 |
| [hybrid-REALTIME](hybrid-REALTIME/segmented.json) | 5 / 3 | 32124–32127，78700–78702，94047–94048 | 0 / 0 / 3 | 99929 |

四轮均为排空后终局一致。此观察窗仅用于揭示落后，不能等同当前态有效期或验收时限。供数与逐段查证按原脚本串行，仍缺逐帧原文、逐笔发起、提交、精确生效、确认及 dp 独立生效时钟，不据此推算全链截止、积压年龄、吞吐或 P99。

## 原失败路径与本轮追踪

[原 409](../second-failure.txt) 发生于通道结束后的页面计划查询，原件缺响应体，无法还原业务码。两轮普通压差均核到 0.7、0.8，订阅两次，A 两次 PUT、一次原尝试 GET。每轮 10 条追踪均与代理一致。授权前的 403 SAMPLING_PUBLICATION_DENIED 属于预期权限检查。发布和启动各一 POST，宿主及页面各查一次原号，均为 CONFIRMED。

| 目录 | 通道后发布计划 | 通道后启动计划 |
|---|---|---|
| [local-pressure-trace](local-pressure-trace/trace.json) | 200，26482 ms | 200，26382 ms |
| [hybrid-pressure-trace](hybrid-pressure-trace/trace.json) | 200，25984 ms | 200，25406 ms |

[原 499](../transfer-aborted.json) 是 hybrid 宿主直提阻塞回滚的网关结果，缺上游状态。原号 GET 202 后 GET 200，业务已确定为 REJECTED / PREVIOUS_TARGET_UNSETTLED。网关失败保留。本轮交接按请求路径与原号组合摘要关联。下表只统计命令路径上的写和查，全量访问含其他路径。探针追踪条数单列。

| 交接 | 网关总访问 | 命令 POST / 原号 GET | 带追踪 | switch 页面额外同号 GET 相对探针 | 宿主阻塞回滚 |
|---|---|---|---|---|---|
| [local](local-transfer/gateway-commands.json) | 339 | 22 / 25 | 46 | +227 ms，均 200 | 200，14572 ms，上游 14.568 s |
| [hybrid](hybrid-transfer/gateway-commands.json) | 354 | 22 / 25 | 46 | +373 ms，均 200 | 200，14274 ms，上游 14.259 s |

每轮 22 个命令各提交一次，终局 17 个 CONFIRMED、5 个 REJECTED。20 个有原号查证，另两个宿主直提在原 15 秒预算内收到明确拒绝，未走超时查询，分别为 ROLLBACK 的 PREVIOUS_TARGET_UNSETTLED 和 ACTIVATE 的 POINT_STATE_INCOMPATIBLE。阻塞回滚未越过上一目标。另三项拒绝为失效包 RUN_PACKAGE_REFERENCE_INACTIVE、受阻激活 POINT_TRANSFER_TIMEOUT 和并发切换 CONTROL_REVISION_CONFLICT。并发停止胜出，状态 STOPPED、epoch 1，两轮均未由迟到的激活接管。

- 各轮 trace.json 中 44 条 200、两条 202。保留探针未能单独认定意图的 UNKNOWN 行，202 不作终局。两轮各有 24 条带追踪的 GET。另一次 GET 来自 switch 丢响应后的页面查证，关联键与探针相同，local 见原日志第 172 行，hybrid 第 186 行。没有第二次 POST。原 499 和 409 均未复现，未查明历史根因。
- gateway-commands.json 按原 proxy.log 行序保存命令方法、结束秒、两端状态和关联键。用时间、方法及两端状态匹配唯一追踪项，额外页面 GET 的 traceId 留空。GET 用去掉末尾原号的路径、LF、原号拼接后取 SHA-256。receipts.json 从 results.json 提取 22 条实际终局，按上述组合键匹配提交路径并核动作、阶段与原因，另留阻塞回滚修订与原属代次。race 提取自同轮 results.json 的并发原号终局。private-digests.json 保留两份私有原件摘要。

## 复跑

从 platform 执行，先按前文设置工具和构建。下列 `$dir` 为 `workbench-ui/tests/acceptance/rehearsal`，`$py` 为装有本机依赖的 Python。先离线复算。完整性文件列出归档数据 SHA-256，不含本说明及清单自身。文本统一为 LF，windows-digests.json 另列转换前的 31 份 CRLF 原件摘要。

~~~powershell
$arc = "$dir/../../review/rehearsal/candidate-17cdcc3e"
$hashes = Get-Content "$arc/sha256.json" -Raw -Encoding utf8 | ConvertFrom-Json
foreach ($item in $hashes.PSObject.Properties) {
  if ((Get-FileHash "$arc/$($item.Name)" -Algorithm SHA256).Hash -ne $item.Value) { throw $item.Name }
}
foreach ($folder in 'local-wire-02','hybrid-wire') {
  & $py -B -X utf8 "$dir/same_source.py" --check-wire "$arc/$folder"
  if ($LASTEXITCODE) { throw $folder }
}
foreach ($mode in 'local','hybrid') {
  foreach ($scenario in 'PRESSURE','REALTIME') {
    & $py -B -X utf8 "$dir/segment_host.py" "$arc/$mode-$scenario/segmented.json"
    if ($LASTEXITCODE) { throw $scenario }
  }
  & $py -B -X utf8 -c "import sys,json,pathlib; sys.path.insert(0,sys.argv[1]); import check; print(check.cell(json.loads(pathlib.Path(sys.argv[2]).read_bytes()),sys.argv[3],'PRESSURE'))" $dir "$arc/$mode-pressure-trace/service.json" $mode
  if ($LASTEXITCODE) { throw $mode }
}
~~~

实机另需独占授权，按[同源](../../../acceptance/rehearsal/same-source.md)、[分段](../../../acceptance/rehearsal/segments.md)、[追踪](../../../acceptance/rehearsal/followup.md)和[交接](../../../acceptance/proxy-review/joint.md)准备仓库外的新 `$root` 和八个工具参数 `@services`。逐轮检查退出码，失败留目录，另开新轮，不能对原号重发。本机成功轮耗时约 4 分钟每次供数、8 分钟每次分段、7 分钟每次普通压差、17 分钟每次交接。此为排期参考。

~~~powershell
foreach ($mode in 'local','hybrid') {
  & $py -B -X utf8 -u "$dir/wire_live.py" $mode "$root/$mode-wire"
  if ($LASTEXITCODE) { throw $mode }
  & $py -B -X utf8 "$dir/same_source.py" --check-wire "$root/$mode-wire" --output "$root/$mode-wire/recheck.json"
  if ($LASTEXITCODE) { throw $mode }
}
foreach ($scenario in 'PRESSURE','REALTIME') {
  foreach ($mode in 'local','hybrid') {
    & $py -B -X utf8 -u "$dir/live.py" $mode $scenario "$root/$mode-$scenario" --segments
    if ($LASTEXITCODE) { throw $scenario }
    & $py -B -X utf8 "$dir/segment_host.py" "$root/$mode-$scenario/segmented.json"
    if ($LASTEXITCODE) { throw $scenario }
  }
}
foreach ($mode in 'local','hybrid') {
  & $py -B -X utf8 -u "$dir/live.py" $mode PRESSURE "$root/$mode-pressure-trace"
  if ($LASTEXITCODE) { throw $mode }
}
Remove-Item Env:JAVA_TOOL_OPTIONS -ErrorAction SilentlyContinue
foreach ($mode in 'local','hybrid') {
  & $py -B -X utf8 -u "$dir/../proxy-review/joint.py" @services --mode $mode --chain transfer --trace-transfer --output "$root/$mode-transfer"
  if ($LASTEXITCODE) { throw $mode }
}
~~~

## 后续实时接线

在新环境首报前沿用 wire_realtime.py 冻结空卷和未来整分钟锚。尚需下列独立原件，未接签发前禁止放行。

1. 同一 sourceKey 的五份图授权，逐一绑定图号、修订、版本、计划指纹、运行、独立终点和绑定修订，运行中且已确认，授权末端 50。五份 ACTIVE 前沿各带原运行、分区 0、下一位点 0、epoch 和头摘要。
2. 压差独立订阅的生产运行、订阅运行、点及绑定修订，实证 ATTACHED 和 startAfter、confirmed、head 均为 0。授权原件需独立摘要、签发与失效时刻，覆盖锚后 135 秒。
3. 受信宿主在锚前两次读原件验签，末次在锚前五秒内，核空卷、登记、授权和前沿不变。均温另查有效时间。静态对照后端 `8749efcb`，原运行 GET `/channel/resident/validity` 根对象直接取 validity 的 clockId、runId、sourceKey、throughMs、validMillis、proofSha256，独立留存 progress、lastExpiry 核请求、代次、快照、物理来源、阶段头和到期。READY、observed、point.position 单独不能放行。
4. 五图真实独跑、同源共跑、恢复、可信标记与独立终点仍待接线。没有把历史投料、均温短样本、旧参照或后续常驻协议当成本轮五图当前态证据。
