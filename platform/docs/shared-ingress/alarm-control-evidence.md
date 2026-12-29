# 告警交付的控制侧持有与逐笔确认

基线 `2bf65fe4503a1d5ea0db691489ae2685624c4302`，验证提交 `c66c4b80d464a49e651673ec853f74b960293512`。本次仅涉及控制应用、V048 对应的单表映射和隔离回归。保留[首段账本及兼容边界](alarm-control-ledger.md)和[前轮验证](alarm-control-verification.md)原件，前轮测试不重复计数。

## 准入、前沿和证据

- [控制账本](../../control-service/src/main/java/io/gewu/platform/control/application/AlarmDeliveryLedger.java)的包内 hold 和 confirm 只收原 Start、当前计算 Authority 和 Request。原笔由正式交付序号、完整原计算引用、原尝试号定位。原签发绑定命令、图、会话、目标修订、资源和端点摘要、交付代次及路由。[正式入口](../../control-service/src/main/java/io/gewu/platform/control/application/SamplingRuntimeSessions.java)仍在调用 Worker 前拒绝带目标告警，未增加公开或跨服务接口。
- [证据源](../../control-service/src/main/java/io/gewu/platform/control/application/AlarmDeliveryEvidence.java)只允许读取独立核实的本地已提交快照。默认 Source.UNAVAILABLE 拒绝。仅测试在账本构造时装入替身。持有须有 RESERVE，确认须有此前持有及同笔 CONFIRM，不接受裸回执。日志身份核对原集群、journalTopic、journalId 及原写者 index × 2 + 1。持续告警原写者为索引 2，交付日志分区为 5。
- 前锚点对应上次已保管的交付动作，中间可以有扫描。核对动作顺序、前锚点摘要、扫描及释放边界，未决扫描拒绝。持有最多释放到原帧前驱，确认后若扫描范围内仍有未结则只释放至其前驱，最后一笔才释放至当时扫描头。独立验证真实日志连续、事务已提交且未丢尾仍是正式证据源的职责。当前没有此实现。
- 预检后读证，实际写入另在运行锁内重核固定会话、计算代次及精确位置，锁计算最新意向并按键批读原提交引用，再核独立租约、零号头和顺序明细。读证期间见证、会话或租约变化即拒绝。事务内不调用目标或远程服务。仅最早未结的正式责任可首次持有，计算意向未决时禁止新领，已持有前笔可查实。明细追加、头比较更新同事务，最外层提交后更新会话见证。旧代不得以新租约补原写权。
- inspect 仅按原命令、原签发和当前会话查回计算头、原意向、租约代次、候选、未发送、原尝试未知、已确认数量及首个未结和末次确认。重复原笔仅返 UNKNOWN 或 CONFIRMED，不发新许可。持有后发前中断和已发送未查实均保留 UNKNOWN，不能据此判定接收端生效。缺见证或全账回退拒绝续写，当前没有跨进程恢复路径。

## V048 正文与回退

1. 不修改迁移、行身份、正式顺序或双唯一键。COMMITTED 明细修订 2 沿用原单行紧凑 Payload。修订 3 在原字节后追加 LF 和持有 Proof，修订 4 再追加 LF 和确认 Proof。无末尾分隔符。候选和排除行沿用旧格式。
2. [单表更新](../../control-service/src/main/resources/mapper/ManagedAlarmDeliveryMapper.xml)以原分区、行号、正式顺序、状态、修订及原正文二进制比较约束 CONCAT 追加。六个参数由 MyBatis 展开核对。每段分别严格解码并校验规范字节，保留 JSON 内转义换行。额外 JSON、空段、截断、错修订或动作错位拒绝。
3. [有序前缀](../../control-service/src/main/java/io/gewu/platform/control/application/AlarmDeliveryEntries.java)从起点按 128 行复核旧摘要，同时重算变更行及全部后缀。头 prefix 在首次持有后才带 `evidenceFormat=alarm-lines-v1`，旧式前缀严格解码拒绝未知字段，新代码也拒绝缺标记的升级行。回退时不能删标记或截尾伪造未发送。已写入证据的运行须停领，保留完整原账、原计算意向、独立日志和最新见证，待兼容实现及独立核验后再恢复。

## 本次验证

Java 17.0.19，控制层一次串行离线调用退出 0。首轮 8 份新 Surefire XML 逐项核对共 61 项，失败、错误和跳过均为 0，无修复重跑。按全限定类名、井号和方法名连接，按字典序排列，每项后接 LF，UTF-8 的 SHA-256 为 `f09d3197c0c9af33edf211c0d604f299f0c20ccdd38305d6f0066ad4a2bb2759`。不提交含本机属性的 XML。

| 控制测试 | 通过 |
| --- | ---: |
| [AlarmDeliveryEvidenceTest](../../control-service/src/test/java/io/gewu/platform/control/application/AlarmDeliveryEvidenceTest.java) 新增 | 13 |
| AlarmDeliveryLedgerTest | 12 |
| AlarmDeliveryMappingTest | 1 |
| AlarmLeaseBoundaryTest | 6 |
| AlarmDeliveryApprovalTest | 5 |
| AlarmDispatchTest | 2 |
| ManagedRunLifecycleTest | 9 |
| ManagedStartDispatchTest | 13 |

新增用例覆盖缺证与原件缺失、持有丢应答、发前中断、顺序和最后确认、重复与只读、外层回滚和头比较失败、撤权与换租、读证间头变化、日志和双身份错配、正文与回执冲突、旧头及损坏段拒绝、单表语句参数。跨页向量含首批 2 条、后批 127 条和未决 129 条，首笔确认后核对余下 257 行不变，未决结算后核对正式顺序和未发送数量。仅为控制事务内存夹具，未执行 InnoDB 语句，未运行 Kafka、HTTP 接收端、Worker、正式服务、C104 或五图联验。实际数据库并发及回退、受信日志来源、跨进程见证、实际外发和接收端效果均待独立验证。提交时 Git 提示共享 packed-refs.lock 已存在，未操作该锁，已核提交父链及实现远端回读。

## 定向复跑

在 platform 中核实 Java 17、仓内双设置及已预热的离线缓存，`REPO` 指向该缓存。输出须先过滤，配置解析报错和本机属性不进入报告。

```powershell
$settings = (Resolve-Path -LiteralPath build-support/maven-central.settings.xml -ErrorAction Stop).Path
$repo = (Resolve-Path -LiteralPath $env:REPO -ErrorAction Stop).Path
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$common = @('-B','-ntp','-o','-gs',$settings,'-s',$settings,"-Dmaven.repo.local=$repo",
    '-Dsurefire.failIfNoSpecifiedTests=false','-am','test')
$classes = 'AlarmDeliveryEvidenceTest,AlarmDeliveryLedgerTest,AlarmDeliveryMappingTest,AlarmLeaseBoundaryTest,AlarmDeliveryApprovalTest,AlarmDispatchTest,ManagedRunLifecycleTest,ManagedStartDispatchTest'
$lines = & mvn @common -pl control-service '-Daether.priority.SimpleLocalRepositoryManagerFactory=100' "-Dtest=$classes" 2>&1
if ($LASTEXITCODE -ne 0) { throw 'control suite failed' }
```

按此次调用前记录的起点筛选 control-service/target/surefire-reports 下八份新 XML，逐类核对 testcase 和失败、错误、跳过数。缺报告或计数不符时不能据退出码单独判定通过。
