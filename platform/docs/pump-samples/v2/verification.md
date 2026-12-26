# #134 五场景样本离线复核

2026-12-27，Windows AMD64 10.0.26300，Python 3.11.9 标准库。仓库 `dengmawei/multimodal-rule-engine`，分支 `dengmawei/m3-c72-scenario-fixtures`。启动时工作区干净，HEAD、origin/main 和远端 main 均为 [b47cce4](https://github.com/dengmawei/multimodal-rule-engine/commit/b47cce482b49eadcbe24c424d58d5258161fde8d)。交付代码及冻结表 [21902e8](https://github.com/dengmawei/multimodal-rule-engine/commit/21902e8d1c3da1b938bdcb08c1be684829c37935)。本记录单独提交。

[版本 v2 的脱敏输入、格式、逐项手算、逐笔 CSV 和对照命令](README.md)。复测从 `platform` 执行，旧样本及其复算器均保留原文。

```powershell
python -B -X utf8 build-support/local-integration/pump_reference.py
python -B -X utf8 -m unittest discover -s build-support/local-integration -p test_pump_reference.py -v
$dir = 'build-support/local-integration/pump-samples/v2'
python -B -X utf8 "$dir/reference.py"
python -B -X utf8 -m unittest discover -s $dir -p test_reference_v2.py -v
```

## 逐项实得

首跑 v2 时预期表目录误指向 build-support/docs，读取首个 CSV 失败，退出 1。修正定位到 platform/docs 后重新核对，未改手算表。下表每项均由 local 与 external 独立执行，按业务键逐列核验，行数含状态与核对明细。每个入口 12 个案例共 278 行，双方归一后逐笔相同。

| 项目 | 冻结预期 | 本机复测实得 |
| --- | --- | --- |
| v1 | 13、22、216 行 | 三表逐行一致，旧专项 12/12 |
| 同泵与目标 | 0.70、0.88 MPa，5 / 4 / 2 | 7 + 12 行。两次待齐，重读无新增，P101 三笔 0.70 包含同值新报，逐次 5、变化 4、周期 2 |
| 按时与迟到 | 实时 25、30、35，样本 30、时长 28，迟到 26 / 等待 / 28 ℃ | 17 + 22 行。按时均温和两种均值一致。迟到分支第 10 秒 26，12 秒当前 30、完整分支 WAIT，13 秒 28。B 查原尝试确认、发送一次 |
| 持续告警与事件 | 中断后 110 / 200 秒，首小时 6 / 5 / 3 / 2 / 2 | 8 + 31 行。40、150 取消，50、170 重计，110 触发、200 恢复。首小时 6 份、5 事件、3 触发、2 恢复、2 台。两小时 4 触发、5 恢复，开启数 1 → 0 |
| 半小时电量 | 27.5 一次入账，缺段 25 | 9 行。表计、积分各 27.50，主路径仅一笔。短有效期 25.00，完整量空 |
| 三班与日报 | 86 / 114 / 60、240 + 20、254 + 6、换表未知 | 正常 14 行、缺交班 14 行、迟到 15 行、换表 13 行。前三种按预期分配，直接日报均 260。换表已确认 240，完整量为空 |
| 两分钟样本 | 48 压差、两窗、两事件、4 kWh | 116 行。窗口内各 24 笔，第 75 秒 84.50 → 79.00，分钟均温 90.00 / 81.75，60 触发、105 恢复，四笔各 1.00，120 秒两报另列 |
| 新版专项 | 正常导出可对照，错误输入和实得应被拒绝 | 16/16。含双源 JSONL、外部 CSV 回读、键内换序、进度不足、重复发送和下列三种反例 |

另按窗口联调命令从两入口各导出 9 个动作，再将 external 复算的 22 行临时 CSV 交给 `--actual`，返回 `actual 22 OK`。

## 首差证据

运行 [ExternalTest](../../../build-support/local-integration/pump-samples/v2/test_reference_v2.py) 时，每个反例通过临时 CSV 调用同一个 `--actual` 命令，分别断言退出码 1 和首差内容。测试不写入冻结表。

| 故意引入的错误 | 实际诊断 |
| --- | --- |
| 第二条外部报文错误映射到 P101 | pressure/P101/pressure/business 第 2 笔 s3，期望第 1 秒 0.70，实得第 0 秒 s2、0.90 |
| 等长替换，漏 s3 又重 s1 | two-minutes/P101/pressure/business 第 2 笔 s3，期望第 5 秒 s3，实得第 0 秒 s1，数值相同也拒绝 |
| 把 11:00 的 E5 放进前一小时 | hourly-events/P101/event/business 第 5 笔 E5，期望 [3600,7200)，实得 [0,3600) |

## 验证边界

仅证明独立样本、手算表、离线复算与核对命令。两入口使用不同脱敏来源身份和绑定，未连接现场目录或采集渠道。未验证浏览器、代理、真实服务、持久化、正式五场景并行、恢复、回执实效或性能，也未做全量 Maven 构建。共同案例 `v2/unit-temperature-late-reading` 的协议、固定响应与工作台联调，以及集成候选和主线回归由相应任务执行。
