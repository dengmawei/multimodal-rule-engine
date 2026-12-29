# 单图常驻代理与均温到期查证

## 候选和范围

本轮从 `31f847a4a76f99f3f1d8a2941d404b78d06be956` 合入固定后端 `d4b89b8e6d6da731efee34ad445058fbbc37ffca`，双亲依此顺序，合并提交 `c0b45c003fa29a78bbabe320e38cdecd23645920`，树 `8b883ad1596b3ef1232e80a90ae32b6e1af54195`。本轮只做轻量离线检查。所有常驻实机格、浏览器、正式签发和时钟互通均未验。

[入口](live.py) 的 `--resident` 和 `--segments` 互斥。不指定时仍走原单次通道。仅 PRESSURE 与 REALTIME 支持常驻，`--fault` 选择故障轮，`--validity` 仅用于常驻 REALTIME。local、hybrid 选择独立目录、混合目录。hybrid 的外部目录仍为本机受控对端。每轮独立批准一个运行，仅本机回环。

[代理宿主](resident_proxy.py) 复用固定版 [resident.py](../../../../control-service/src/test/scenarios/runtime-resident/resident.py) 的 prepare、exercise、独立生产线程、ReceiverWatch 及私有日志 capture。四服务、目录、原图审批、Chrome、Nginx 和 A/7 接收夹具沿用原预演。Worker 以隔离配置启用 3 条常驻线程，普通轮关闭丢响应，故障轮只丢第一笔。控制驱动的 env.api 固定指向本轮 Nginx，未暴露内部核权接口。认证材料只在本轮进程内使用。

| 证据 | 能确认的内容 |
|---|---|
| 工作台页面 | [observe.mjs](observe.mjs) 读取运行列表，核对 RUNNING、图修订、指纹和版本。通过页面“采样发布与启动查证”核对 publish、start 原号及实例显示，只读、不补发。常驻完成后、受管撤权前执行 |
| 网关与服务 | 宿主经同一 Nginx 驱动受管命令，区分首次空读、授权与阶段原头、代次、反压、在途、原点重开、排空、撤权及有效性。页面没有展示这些逐笔数据 |
| 私有原件 | 真正的采集登记、Kafka 生产与独立 read_committed 回读、交接载荷、计算与交付日志、A 端文件和原子移动区间。仅实机新轮取得这些材料后方可核账 |

本入口使用该单图冻结的采集点。压差用一泵的 inlet 和 outlet，均温用两泵的 temp。不能把单图的 validitySourceKey 移植到四点清单，不能以这些轮次代替[五图同源](same-source.md)、多图授权、跨进程恢复、吞吐或现场验收。

## 执行与复算

从 platform 运行，`$py` 指向有本机测试依赖的 Python 3.11。以下离线命令不会启动服务。新增代理用例以受控响应驱动后端状态机，旧分段原件只提供字段形状。测试替身不产生实机签收。

~~~powershell
$dir = 'workbench-ui/tests/acceptance/rehearsal'
$backend = 'control-service/src/test/scenarios/runtime-resident'
& $py -B -X utf8 "$dir/test_resident_proxy.py" -v
if ($LASTEXITCODE) { throw '代理反例' }
& $py -B -X utf8 -m unittest discover -s $backend -p 'test_*.py'
if ($LASTEXITCODE) { throw '后端反例' }
~~~

已验证 9 项代理测试、10 项固定后端测试。原分段、追踪、预演、两类 wire、四点、同源与 v2 参照测试共 76 项通过，合计 95 项。另复算原十格归档及两分钟参照 local、external 各 116 行。故障查证、错代、停稳头变化、网关错配、失效证明复用、跨截止、重复 UNKNOWN、边界漏记和哨兵混入均有受控检查。

**以下仅在重任务放行后执行。** 按[本机工具及制品准备](README.md)和[固定后端要求](../../../../control-service/src/test/scenarios/runtime-resident/README.md)在同一候选重建四服务、算子和页面。设置 MYSQLD、GEWU_JOURNAL_KAFKA_LIBS、NACOS_JAR、MINIO_EXE、LOOPBACK_JAR、NGINX、PYTHON、CATALOG_PEER_PYTHON，保留原 JVM 配置和时限。报告只能写入 platform/target 下全新目录。以下共十二轮，每轮独占，逐轮检查退出码，失败不覆盖。

~~~powershell
foreach ($mode in 'local','hybrid') {
  foreach ($case in 'PRESSURE','REALTIME') {
    foreach ($fault in $false,$true) {
      foreach ($timed in $false,$true) {
        if ($timed -and $case -ne 'REALTIME') { continue }
        $folder = "target/resident-$mode-$case-$fault-$timed-$([guid]::NewGuid())"
        $flags = @('--resident')
        if ($fault) { $flags += '--fault' }
        if ($timed) { $flags += '--validity' }
        & $py -B -X utf8 -u "$dir/live.py" $mode $case $folder @flags
        if ($LASTEXITCODE) { throw "保留失败轮 $folder" }
        & $py -B -X utf8 "$dir/resident_check.py" $folder
        if ($LASTEXITCODE) { throw "保留代理差额 $folder" }
        & $py -B -X utf8 "$backend/audit_resident.py" "$folder/resident.json"
        if ($LASTEXITCODE) { throw "保留后端差额 $folder" }
      }
    }
  }
}
~~~

[代理复算](resident_check.py) 直接调用 [audit_resident.audit](../../../../control-service/src/test/scenarios/runtime-resident/audit_resident.py)。在线成功路径额外生成 proxy-ledger.json。离线重读只打印摘要，不改原件。后端 CLI 另写一次 resident.ledger.json，拒绝覆盖。核对两份 metrics、timedHttp、expiry 和 readCosts。若代理失败且保留有 resident.json 与 resident.private.json，可单独执行最后一条诊断，后端终局不能消除代理失败。全部原件仅留本机 target，不提交或上传。

## 核对顺序与失败边界

1. 首次 GET 应为 404 CHANNEL_NOT_OBSERVED，reader 写入应为 403 FORBIDDEN，旧单次及分段 POST 各应为 409 CHANNEL_APPROVAL_REQUIRED。授权后仅一次有效启动 POST。每次预期拒绝必须有相应业务码且网关状态与上游一致。常驻请求保留 60 秒连接时限和原轮询预算。失联或允许的 503 未知只 GET 原运行，不补发。网关未对齐、连接中断、通道 5xx 均保留失败。即使后续 GET 有终局也保留原响应。混合目录的既定 503 故障探针仍按旧顺序核对。
2. 首次供数须第一代 READY、emptyPolls 大于零、nextOffset 为零、阶段原头和 A/7 等目标无积压。压差还核 dp/7 的 MISSING 零切点。普通样本批准 [0,67)，界外 67 只作哨兵。每目标上限 17。故障轮 A 失联后只查原尝试，压差还须 dp 前移。quiesce/1 后 STOPPED，reopen/1 后第二代 READY，入口不前移，第二代开始推进前的 Worker 原头与第一代停稳头逐项相等。迟到的第一代停领必须 409 CHANNEL_GENERATION_CONFLICT。
3. COMPLETED 核上界和各目标清账。查原撤权回执及 interrupted，再复核最初的 prepare。撤权后重开和有效期查询须被拒绝。查看 resident.json 的 managed、requests、views 与 routes.log 的实际方法、路径、状态和上游，trace.json 另列发布和启动的客户端与代理时序。receipt-events.tsv 的 MOVE 区间单列，GET 只能查原效果与尝试，文件时间不作生效证据。
4. 有效期轮在审批前固定未来整分钟、目录、物理主题、快照和空水位。第一代就绪后及锚前最后五秒各取一次原证明，末次再核空卷、登记及原签发。GET /channel/resident/validity 原响应根的 validity、progress、lastExpiry 分别留存，逐次与控制重验时长及提交日志核对。过期、换签、错源或跨锚均不得调锚补投。
5. 定时均温供入 50 报及位点 50 哨兵。位点 0 等待，1 至 47 计区间 47 次，48 和 49 计第 120 秒边界 2 次，HTTP 共 49 次。未确认仍留原分母。排空时须在截止前确证两成员有效，末次 SAMPLE 加 15000 ms 对应锚后 135 秒，唯一 UNKNOWN 不新增目标效果。实际唤醒和提交确认另核，不以 observed 或网页时钟替代。
