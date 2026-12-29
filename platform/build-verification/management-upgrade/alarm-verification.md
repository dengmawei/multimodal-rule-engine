# V048 告警责任升级与恢复实测

起点 `c3b1a075022a37a4082a65259b53017e368547c8`，检查代码 `a7b1b952a11ded48f3369b5c111a587d11a198d3`。沿用 [V047 历史记录](mysql.json)，本轮结果单列于 [四库与告警专项摘要](alarm-mysql.json)。[复跑命令](README.md#v048-告警责任专项) 使用已核 MySQL Community 8.0.46 Windows x64 程序和 Python 3.11，指定列出的控制库提交。所有记录均为合成样本。

## 输入核对

- 本工位控制库到 V047。对照 `793247cd75d05b3360a53e9be65941b13e35232a`，迁移目录只增加 `V048__managed_alarm_delivery.sql`。原 47 个 Git 对象清单一致。按文件名、NUL、统一换行的 UTF-8 正文、NUL 顺序拼接，SHA-256 为 `88d09194f853fb11fec07d743b6a73d7497d2385635ff095edb27e65dc5507be`。
- 固定提交的 V048 原文 SHA-256 为 `09a3bbddffe0fbff70ae1a5f3b7beae9aa3c90111d637d5f4494d0a45bd6987b`。仅在本轮临时目录使用，未合并该提交或复制到生产资源。
- 轻量 Python 单测 10 项通过。含原 4 项和 [告警专项 6 项](test_alarm_delivery.py)，覆盖已跟踪末版缺失、末版和前缀改写、额外迁移、固定对象被替换、错误约束及连接失败误分类、四行十列逐项变异。已合入 V048 的本地目录分支由离线样本模拟，真实库使用固定提交模式。

## 单实例串行实测

独占放行后创建新回环实例，受测脚本首轮退出 0。没有非预期业务失败或重试。程序关闭后核对本轮初始化和数据库子进程均已退出，原回环端口无监听，临时目录已移除。

| 检查 | 预期及实得 |
| --- | --- |
| M2 原样本及双时点恢复 | 包、控制、工作台、资产分别为 25、80、16、26 张 InnoDB 表。四库 restoredBoth 为真，repeatFromBackup 与 upgraded 相同。控制 V046、V047、V048 逐个误重放均拒绝 1050 |
| V047 带数据增升 | 79 表副本保留旧帧、采样控制和命令，另写 UNKNOWN 计算意向、代次 7 的租约和旧审计决定。增升后 80 表，旧行全等，告警表 0 行 |
| 同分区四类原件 | 物理位置 0 为 HEAD、1 为 EXCLUDED、2 为 COMMITTED、3 为 CANDIDATE。仅位置 2 持有正式顺序 1、业务号和信封。完整备份恢复后四行十列逐字段一致，约束探针执行后仍一致 |
| V047 副本重升 | 同一带数据备份再升，alarmDelivery.repeatFromBackup 等于 v048。旧意向、租约和审计均在，但与新增责任对比时只报 managed_alarm_delivery。通用 M2 副本另报 managed_compute_attempt，两项各自断言 |

完整恢复前后的 alarmDelivery.retained 与 restored 都是 `f8c44c5defca105e5dd814e5e9c4460105265527d2a69f7598da1abceaf796f8`。下列 15 次写入都被数据库拒绝，逐次同时核对错误码和约束名。

| 错误码 | 约束名 | 次数 | 反例 |
| --- | --- | ---: | --- |
| 1062 | uk_alarm_delivery_frame | 1 | 原帧及帧内序位重复 |
| 1062 | uk_alarm_delivery_sequence | 1 | 正式顺序重复 |
| 1062 | uk_alarm_delivery_business | 1 | 业务号重复 |
| 1062 | uk_alarm_delivery_envelope | 1 | 信封重复 |
| 3819 | chk_alarm_delivery_slot | 5 | 未知状态、明细冒充头、修订为零、负序位、无原帧 |
| 3819 | chk_alarm_delivery_order | 6 | 候选或排除行占用正式键、正式顺序为零或缺失、缺业务号或信封 |

结论限于本次 DDL、结构样本和整库备份。旧副本缺行由验证器与合成预期比对检出。未执行正式恢复器、交付查证、自动补发、业务事件解码或端到端接管，未冻结或签收。
