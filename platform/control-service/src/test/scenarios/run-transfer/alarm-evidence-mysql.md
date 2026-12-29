# 告警持有和逐笔确认的 MySQL 事务实测

## 结论

在独占 MySQL 8.0.46 上，原七阶段与新增证明样本在两笔不同运行中首次执行均通过。
第一笔使用默认不可用证明源，持有和确认均被拒绝。第二笔只向测试账本注入合成证明。
第三条正式责任持有后换租，旧权的重复持有和首次确认均被拒绝。
最终 258 条正式责任中有 255 条未发送、1 条原尝试未知、2 条已确认。
这些状态只反映控制账本对样本证明的保管，不证明目标收到请求或产生效果。

## 版本与入口

- 独立合并 `41ae508e662ce267af574ba19d5d9cf6061b253a` 的父提交依次为
  `bef05137b1a6bc7a0ae8c1382aaf56d6b0e3a8a0`、`c66c4b80d464a49e651673ec853f74b960293512`。
  预合树与提交树均为 `973b966c71f996d242907fd11eeb4e441c8c555f`。
  对照 `39eef8fd` 的 `platform/docs/shared-ingress/alarm-control-evidence.md` 和
  [内存用例](../../java/io/gewu/platform/control/application/AlarmDeliveryEvidenceTest.java)，未合入后续版本。
- 实测提交 `b9cf6300e6283c76f553250d8eb381a22c9a6880`。V048 的 Git 对象为
  `93d3325a0d6d672ca5a259e477e9afb094aa563f`，生产 ManagedAlarmDeliveryMapper.xml 为
  `79ba2d71f45306895e6dae62312cbcba9cb2af5b`。合并后仅改测试和证据。
- 按[原隔离入口](alarm-ledger.md)准备 Java 17 与 MySQL 8.0.46。Maven 在离线模式 `-o` 下，
  `-gs` 和 `-s` 均显式传入已核实的 `platform/build-support/maven-central.settings.xml` 绝对路径，
  使用预热缓存与本轮临时本地仓库。串行执行 `-pl control-service -am test-compile`
  和 `org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath`，
  测试作用域的 150 个路径均存在，四份测试 XML 已就位，构建退出码 0。
- 构建结束后执行 `python -B mysql_probe.py --alarm-ledger CONTROL_DEPS`，将末项替换为本次清单的绝对路径。
  新临时库依次安装 V046、V047、V048。服务端查询返回 8.0.46，探针退出码 0，终标仅一次。
  本轮探针 JVM 与 MySQL 子进程均退出，回环端口 55154 不再监听，临时库和构建临时目录均已清理。

## 两连接核对

[探针](../../java/io/gewu/platform/control/application/AlarmLedgerMysqlProbe.java)通过生产运行锁、事务管理器和原 Mapper 写入。
两笔运行各从新 START 获得见证，同号重读不能给另一空会话授予见证。
下方每条 `stage` 记录都包含一次强制外层回滚和一次实际提交。
独立连接在外层事务未结束时读到原快照，并用 `FOR UPDATE SKIP LOCKED` 确认运行行受锁。
完成后再查锁释放、原意向、租约、明细和头。两笔运行均按样本帧逐行计算前缀，核对首个未结和末次确认。

| 核对项 | 本次观察 |
| --- | --- |
| 默认拒绝 | 原七阶段的第 5 步后有 129 条正式责任。默认源拒绝持有和确认，未调用 Mapper 更新，随后继续原缺头、缺行和换租断言。 |
| 正文比较 | 在强制回滚的隔离事务内分别测试修订 2、3。原正文加尾空格均命中 0 行，修订 3 改中文亦命中 0 行。精确原文命中 1 行，已追加正文配旧修订命中 0 行。 |
| 追加字节 | 第二连接通过[单表测试 Mapper](../../resources/mapper/AlarmProbeEntriesMapper.xml)读出存储字节的十六进制值。五次真实追加逐字节等于原文、一个 LF 和规范证明，中文内换行仍为 JSON 转义，持有后两段、确认后三段。 |
| 头更新失败 | 测试拦截器只在生产明细追加命中 1 行并读回新正文后，在同事务用原 Mapper 改头修订。生产头比较失败并拒绝，持有和确认各一次，第二连接均见全账回滚，见证未前进。此处是受控冲突，未模拟另一写者突破运行锁。 |
| 应答丢失 | 首次持有和首次确认均在外层提交后的回调抛出测试异常。原号查询不读证明，重复动作核对同笔证明且不写库，分别返回 UNKNOWN、CONFIRMED。 |
| 跨页 | 首帧 2 条，次帧 127 条，后继 129 条候选。首笔确认仅变更首行和头，其余 257 行完全一致。提前释放和未决期间领取第二笔均失败，后继结算后正式序号到 258。 |
| 释放与换租 | 同帧两笔按序确认，释放前沿由 0 到 1，仅覆盖当时合成扫描头。计算头为 3，第三笔持有后交付代次从 1 到 2，同计算权仍有效，旧权在读证前被拒绝。 |

[样本](../../java/io/gewu/platform/control/application/AlarmMysqlSample.java)中的准入材料、会话活性、计算帧与原结论受控。
证明源、日志动作锚点和回执均由测试提供。未验证真实日志连续性、正式准入、跨进程恢复、新代实际外发或接收端效果。
未启动 Kafka、Worker、HTTP 目标或正式服务。以下为本次同一入口输出，未累加前轮结果。

```text
alarm fresh-start rollback=empty replay=unproven
alarm stage=issue lock=held rollback=unchanged committed=verified
alarm revision=1 lease=1 compute=0 attempts=0 rows=0 candidates=0 formal=0 reads=unchanged
alarm stage=register lock=held rollback=unchanged committed=verified
alarm revision=2 lease=1 compute=0 attempts=1 rows=1 candidates=1 formal=0 reads=unchanged
alarm stage=exclude lock=held rollback=unchanged committed=verified
alarm revision=3 lease=1 compute=0 attempts=1 rows=1 candidates=0 formal=0 reads=unchanged
alarm stage=pages lock=held rollback=unchanged committed=verified
alarm revision=4 lease=1 compute=0 attempts=2 rows=130 candidates=129 formal=0 reads=unchanged
alarm stage=commit lock=held rollback=unchanged committed=verified
alarm revision=5 lease=1 compute=1 attempts=2 rows=130 candidates=0 formal=129 reads=unchanged
alarm default-source=unavailable hold=denied confirm=denied writes=0
alarm stage=pending lock=held rollback=unchanged committed=verified
alarm revision=6 lease=1 compute=1 attempts=3 rows=131 candidates=1 formal=129 reads=unchanged
alarm hidden=0 refused=ALARM_LEDGER_UNPROVEN rollback=unchanged
alarm hidden=129 refused=ALARM_DETAIL_MISMATCH rollback=unchanged
alarm hidden=131 refused=ALARM_DETAIL_MISMATCH rollback=unchanged
alarm revision=6 lease=1 compute=1 attempts=3 rows=131 candidates=1 formal=129 reads=unchanged
alarm stage=rotate lock=held rollback=unchanged committed=verified
alarm revision=7 lease=2 compute=1 attempts=3 rows=131 candidates=1 formal=129 reads=unchanged
alarm old-lease=denied outcomes=both pending=retained
alarm revision=7 lease=2 compute=1 attempts=3 rows=131 candidates=1 formal=129 reads=unchanged
alarm fresh-start rollback=empty replay=unproven
alarm stage=evidence-issue lock=held rollback=unchanged committed=verified
alarm revision=1 lease=1 compute=0 attempts=0 rows=0 candidates=0 formal=0 reads=unchanged
alarm revision=3 lease=1 compute=1 attempts=1 rows=2 candidates=0 formal=2 reads=unchanged
alarm action=RESERVE binary-cas=verified append=1 head-miss=rollback
alarm stage=hold1 lock=held rollback=unchanged committed=verified
alarm revision=4 lease=1 compute=1 attempts=1 rows=2 candidates=0 formal=2 reads=unchanged
alarm action=RESERVE seq=1 utf8-lf=verified replay=UNKNOWN untouched=1 notSent=1 unknown=1 confirmed=0 release=0
alarm revision=7 lease=1 compute=2 attempts=3 rows=258 candidates=129 formal=129 reads=unchanged
alarm action=CONFIRM binary-cas=verified append=1 head-miss=rollback
alarm stage=confirm1 lock=held rollback=unchanged committed=verified
alarm revision=8 lease=1 compute=2 attempts=3 rows=258 candidates=129 formal=129 reads=unchanged
alarm action=CONFIRM seq=1 utf8-lf=verified replay=CONFIRMED untouched=257 notSent=128 unknown=0 confirmed=1 release=0
alarm pending=129 next-hold=denied premature-release=denied reply-lost=hold1,confirm1
alarm stage=tail-commit lock=held rollback=unchanged committed=verified
alarm revision=9 lease=1 compute=3 attempts=3 rows=258 candidates=0 formal=258 reads=unchanged
alarm stage=hold2 lock=held rollback=unchanged committed=verified
alarm revision=10 lease=1 compute=3 attempts=3 rows=258 candidates=0 formal=258 reads=unchanged
alarm action=RESERVE seq=2 utf8-lf=verified replay=UNKNOWN untouched=257 notSent=256 unknown=1 confirmed=1 release=0
alarm stage=confirm2 lock=held rollback=unchanged committed=verified
alarm revision=11 lease=1 compute=3 attempts=3 rows=258 candidates=0 formal=258 reads=unchanged
alarm action=CONFIRM seq=2 utf8-lf=verified replay=CONFIRMED untouched=257 notSent=256 unknown=0 confirmed=2 release=1
alarm stage=hold3 lock=held rollback=unchanged committed=verified
alarm revision=12 lease=1 compute=3 attempts=3 rows=258 candidates=0 formal=258 reads=unchanged
alarm action=RESERVE seq=3 utf8-lf=verified replay=UNKNOWN untouched=257 notSent=255 unknown=1 confirmed=2 release=1
alarm stage=evidence-rotate lock=held rollback=unchanged committed=verified
alarm revision=13 lease=2 compute=3 attempts=3 rows=258 candidates=0 formal=258 reads=unchanged
alarm revision=13 lease=2 compute=3 attempts=3 rows=258 candidates=0 formal=258 reads=unchanged
alarm old-lease=denied proof-reads=0 notSent=255 unknown=1 confirmed=2
alarm verified
```
