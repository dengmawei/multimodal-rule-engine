# G1 均温从空白画布到目标 A

[实机任务 #27](https://github.com/dengmawei/multimodal-rule-engine/issues/27) · [浏览器录像](normal/commission.mp4) · [环境与回归](checks.txt) · [冻结样本](../m0-review/README.md)

工作台选取 G1 两台循环泵的驱动端温度，按事件时间保留每台泵最近 15 秒内的采样，全员有效时逐泵等权求均值。四个分支各用新建的 Kafka 主题、MySQL 库、MinIO 桶、规则和独立接收进程 A。各轮只批准 A 的绑定修订 7。各轮以自己的来源、运行和提交位置核账。

| 用例与逐笔证据 | 输入别名与实际分区 0 偏移 | A 生效顺序（℃） | 核对重点 |
| --- | --- | --- | --- |
| [C29 正常](normal/results.json) | 100–103 对应 0–3 | 25、30、35 | 首帧只有 P101。101 到齐后按 (10+40)/2、(20+40)/2、(30+40)/2 生效，每笔一次 |
| [C30 重读和新采样](replay/results.json) | 100–103 对应 0–3，重读 103 仍为 3，104 为 4 | 25、30、35、35 | 重读没有新增帧、PUT 或实效。第 10 秒 D1.de 仍为 30，两次 35 的正文相同，事件、结果、效果、尝试、回执各自不同 |
| [C31 到期前](beforeExpiry/results.json) | 100–103 对应 0–3，105 为 4 | 25、30、35、36 | P102 在第 0 秒采得 40，年龄 14,999 ms 仍有效。P101 更新到 32 |
| [C31 到期和补齐](expiryRefill/results.json) | 100–103 对应 0–3，106、107 对应 4、5 | 25、30、35、37 | 15,000 ms 时 P102 到期，106 只提交 P101 的 32。第 16 秒 P102 更新到 42，用保留的 32 恢复计算 |

每份 `results.json` 的 `sourceInstance` 对应本轮 Kafka 集群与主题实例。`records` 给出别名、偏移、原文、毫秒时间、成员年龄、事件和结果身份，`entries` 是按原序读取的控制库提交与回执日志，`receiver` 按 A 的生效顺序列出效果、尝试及落盘正文。`observations` 是同一运行经代理读取的快照。监控对已结清的目标只显示最近确认，因此 106 的页面仍显示 103 的回执。该帧的输出列表为空。

## 页面与前置条件

1. [数据接入 #33](normal/register.json) 通过 Nginx 预览偏移 0 和 1 的真实报文，登记两台设备、四个单值点。重复登记返回原清单。改动 D2 的 nde 采集点号后收到 409，重查[目录](normal/directory.png)仍为四点。
2. [业务资产 #34](normal/assets.png) 新建循环泵模板和两台泵。从目录确认 de 的用途，在手机宽度分别完成 [D1 → cp1de → P101](normal/return-1.png) 和 [D2 → cp2de → P102](normal/return-2.png)，返回时保留筛选和原行。将两泵组成 G1，冻结 R1。
3. 环境管理员预先上架四个真实算子包并准备固定接收端。联验驱动在冻结后按本轮来源和快照生成独占空间的规划许可，重启工作台服务加载这份许可。业务用户从空白画布开始后，配置、试算、发布、启动均通过界面完成，无需编写代码或修改库表。
4. [算子目录 #35](normal/catalog.png) 逐项核对包服务返回的用途、声明端口、版本、摘要及目录代次。选包后将上述身份同[实际草稿](normal/commission.json)的四个节点逐一匹配。
5. [规则编排 #36](normal/commission.mp4) 选择 G1、R1、驱动端温度，依次连接 reading → sample、members → collection、average → result。检查关联有效期、[集合均值](normal/mean.png)和[输出](normal/output.png)。保存后执行准入检查和[整图隔离试算](normal/commission.png)，拟输出 25、30、35 ℃。单独确认[发布](normal/published.png)，此时 IDLE 且无运行。再确认[启动](normal/running.png)，试算、发布和运行的计划指纹相同。启动从偏移 0 读取，随后的 102、103 由驱动逐条投递。
6. [运行监控 #37](normal/monitor-103-receipts.png) 按同一规则、运行、节点和帧核对来源位置及目标身份。分别查看[同值新采样](replay/monitor-104-receipts.png)、[到期前](beforeExpiry/monitor-105.png)、[恰好到期](expiryRefill/monitor-106.png)和[补齐后](expiryRefill/monitor-107.png)。冻结观察期间核对成员及缺员节点，返回实时后仍可操作运行。五档视口检查页面宽度，手机端另验节点定位、返回总览、按图查询和再次进入。

[1920×1080](normal/run-1920.png) · [1440×900](normal/run-1440.png) · [1366×768](normal/run-1366.png) · [1038×617](normal/run-1038.png) · [390×844](normal/run-390.png)

## 复核与复跑

C30 使用[独立探针](../../build-support/local-integration/PointReplay.java)按实际来源、分区和偏移重读 Kafka，核对原文字节，使用原许可、前驱、已提交增量和原交付责任重建候选。在独立 JVM 中，从本轮 MySQL 日志恢复生产分区协调器，重投返回原帧 COMMITTED，任何追加都使验证失败。正式实例保持运行，重读前后另查正式日志、监控和目标。未回拨在线消费位置，未将同一报文再次生产为新偏移。

使用[单机联调环境](../local-integration/README.md)的 Windows 私有目录、Python 3.11 依赖、本机 Chrome 和 Playwright 录屏依赖。以下命令从仓库根目录运行。前两条只读取本次归档及冻结基准。后续实机复跑需指定新的目录和本机已核对的工具路径。

```powershell
$it = 'platform/build-support/local-integration'
python -B -X utf8 "$it/point_accounts.py" platform/docs/point-commission
python -B -X utf8 "$it/test_point_accounts.py" -v

$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -B -ntp -f platform/pom.xml verify
Push-Location platform/workbench-ui
npm.cmd ci
npm.cmd run build
npm.cmd test
npm.cmd run test:browser
Pop-Location
python -B -X utf8 "$it/point_workbench.py" --case commission `
  --mysql "$mysqld" --kafka "$kafkaLibs" --redis "$redisServer" `
  --nacos "$nacosJar" --minio "$minioExe" --nginx "$nginxExe" --output "$evidence"
python -B -X utf8 "$it/point_accounts.py" "$evidence"
```

[驱动](../../build-support/local-integration/point_commission.py)默认依次启动四轮。可用 `--branch` 单跑 `normal`、`replay`、`beforeExpiry` 或 `expiryRefill`。[登记与监控](../../workbench-ui/tests/acceptance/point-commission.mjs)及[目录与编排](../../workbench-ui/tests/acceptance/point-admission.mjs)通过标准输入获取本轮测试身份。[独立核账](../../build-support/local-integration/point_accounts.py)重算事件、结果、交付与回执，逐帧比对冻结预期和目标正文。脚本退出时关闭本轮进程并回收临时目录。报告只覆盖 #27 涉及的前端路径，其他故障注入、版本交接及容量测试沿用各自专项结论。
