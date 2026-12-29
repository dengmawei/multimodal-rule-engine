# 单图常驻代理与均温到期查证

## 候选和范围

首轮从 `31f847a4a76f99f3f1d8a2941d404b78d06be956` 合入固定后端 `d4b89b8e6d6da731efee34ad445058fbbc37ffca`，双亲依此顺序，合并提交 `c0b45c003fa29a78bbabe320e38cdecd23645920`，树 `8b883ad1596b3ef1232e80a90ae32b6e1af54195`。

成本与失败账复核从 `4822df9cb17fa997820d4567cd4f82861fccbf90` 合入固定后端 `6fe36922e96d82679f0b20b5935561ae624999f5`，双亲依此顺序，合并提交 `a466abc858dbce4f00c18ac6e6a220d0758f328f`，树 `d5844d4a4ab417f29a23cd64bed6c95850dbffa7`。本轮只做轻量离线检查。所有常驻实机格、浏览器、正式签发和时钟互通均未验。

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
& $py -B -X utf8 "$dir/test_resident_failures.py" -v
if ($LASTEXITCODE) { throw '成本和失败账反例' }
& $py -B -X utf8 -m unittest discover -s $backend -p 'test_*.py'
if ($LASTEXITCODE) { throw '后端反例' }
~~~

已验证 9 项原代理测试、13 项成本与失败账测试、12 项固定后端测试。原分段、追踪、预演、两类 wire、四点、同源与 v2 参照测试共 76 项通过，合计 110 项。另复算原十格归档及两分钟参照 local、external 各 116 行。故障查证、错代、停稳头变化、网关错配、失效证明复用、跨截止、重复 UNKNOWN、边界漏记和哨兵混入均有受控检查。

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

[代理复算](resident_check.py) 直接调用 [audit_resident.audit](../../../../control-service/src/test/scenarios/runtime-resident/audit_resident.py)。宿主在退出前采集私有原件，关闭环境后收集日志。执行、采集、清理、网关任一步失败都留存异常类型，仍尝试生成 proxy-ledger.json 并抛回首个异常。离线重读默认不写文件。后端 CLI 另写一次 resident.ledger.json。全部原件仅留本机 target，不提交或上传。

失败诊断时将 `$folder` 指向该轮原目录，单独执行下列命令，保留非零退出码。两个账本均拒绝覆盖。若已有账本，直接读原件。旧候选缺耗时和布局原件时不可补填或据此判成功。

~~~powershell
if (!(Test-Path "$folder/proxy-ledger.json")) {
  & $py -B -X utf8 "$dir/resident_check.py" $folder --save-ledger
  Write-Output "proxy exit $LASTEXITCODE"
}
if (!(Test-Path "$folder/resident.ledger.json")) {
  & $py -B -X utf8 "$backend/audit_resident.py" "$folder/resident.json"
  Write-Output "backend exit $LASTEXITCODE"
}
~~~

## 成本与差额

- resident.json 的 planningTimings 复用后端 planning_costs，跨文件按原日志 at 排序。核对 sampling-plan 的原修订、计划指纹、预检和扩图规模与耗时，sampling-ready 的签发重验耗时，以及 sampling-recheck 的审批摘要、节点、阶段、ISOLATED 或 REUSED、发现与内容摘要和分段耗时。只对获准的固定包记录重验。仅在能对应同一规划结果且节点和阶段齐全时才可比较整组，跨服务仅凭时刻相近或两种阶段均出现不能归为一组。
- timing 保留 resident-cost 原行。每代结束后按原请求、代次、来源分区核计算线程及各目标交付线程，核阶段、分区、目标与修订。耗时有重叠，不能相加作端到端延迟。线程未退出或日志不齐时保留已见内容，缺项、重复、跨代及 RESIDENT_FAILED 均不通过。
- 对照两份账本的 layout、rows、metrics、gaps 及适用的 observedPoints、timedHttp、expiry、readCosts。布局由签发原头和计划核出，另核原头、各批的实际分区。受控压差样本中点、订阅、入口依次在 10、11、12。原报、时序及哨兵齐全后才建分母。压差每目标 67 笔，普通均温 66 笔，定时均温 49 笔。缺原件时仅保留已核字段，空差额不表示已清账。后端终局不能消除代理或取证失败。
- [受控反例](test_resident_failures.py) 在完整 67 笔及哨兵上仅接管前三笔，代理失败账与后端 CLI 逐字段相等。按已确认、接管未结、未接管顺序，A 为 0、3、64，dp 为 1、2、64。dp 位点 1 的 NOT_APPLIED 属于未结子集 expiredNotApplied。expiredOriginal.pointCommit 只定位迟到历史，保留原尝试、checkedAt 和更新标识，无行级 pointCommit、确认或延迟。不得重投或追加确认，未知时仅查原尝试。错置原头或批次、伪造确认或改写 finding、重复发送、缺哨兵均失败。这些数字仅来自离线受控样本。

## 核对顺序与失败边界

1. 首次 GET 应为 404 CHANNEL_NOT_OBSERVED，reader 写入应为 403 FORBIDDEN，旧单次及分段 POST 各应为 409 CHANNEL_APPROVAL_REQUIRED。授权后仅一次有效启动 POST。每次预期拒绝必须有相应业务码且网关状态与上游一致。常驻请求保留 60 秒连接时限和原轮询预算。失联或允许的 503 未知只 GET 原运行，不补发。网关未对齐、连接中断、通道 5xx 均保留失败。即使后续 GET 有终局也保留原响应。混合目录的既定 503 故障探针仍按旧顺序核对。
2. 首次供数须第一代 READY、emptyPolls 大于零、nextOffset 为零、阶段原头和 A/7 等目标无积压。压差还核 dp/7 的 MISSING 零切点。普通样本批准 [0,67)，界外 67 只作哨兵。每目标上限 17。故障轮 A 失联后只查原尝试，压差还须 dp 前移。quiesce/1 后 STOPPED，reopen/1 后第二代 READY，入口不前移，第二代开始推进前的 Worker 原头与第一代停稳头逐项相等。迟到的第一代停领必须 409 CHANNEL_GENERATION_CONFLICT。
3. COMPLETED 核上界和各目标清账。查原撤权回执及 interrupted，再复核最初的 prepare。撤权后重开和有效期查询须被拒绝。查看 resident.json 的 managed、requests、views 与 routes.log 的实际方法、路径、状态和上游，trace.json 另列发布和启动的客户端与代理时序。receipt-events.tsv 的 MOVE 区间单列，GET 只能查原效果与尝试，文件时间不作生效证据。
4. 有效期轮在审批前固定未来整分钟、目录、物理主题、快照和空水位。第一代就绪后及锚前最后五秒各取一次原证明，末次再核空卷、登记及原签发。GET /channel/resident/validity 原响应根的 validity、progress、lastExpiry 分别留存，逐次与控制重验时长及提交日志核对。过期、换签、错源或跨锚均不得调锚补投。
5. 定时均温供入 50 报及位点 50 哨兵。位点 0 等待，1 至 47 计区间 47 次，48 和 49 计第 120 秒边界 2 次，HTTP 共 49 次。未确认仍留原分母。排空时须在截止前确证两成员有效，末次 SAMPLE 加 15000 ms 对应锚后 135 秒，唯一 UNKNOWN 不新增目标效果。实际唤醒和提交确认另核，不以 observed 或网页时钟替代。
