# 独立复核记录

2026-12-22，北京时间。对应 [#41](https://github.com/dengmawei/multimodal-rule-engine/issues/41) 的[实测结论](README.md)与[复跑步骤](replay.md)。未把旧版 60 秒结果计入本次数据。

## 环境与影响范围

- 受测代码固定为 `f8b88ca4d24b6422a7df4e4a982179e6a0da4b84`。前两轮驱动见 [939078f](https://github.com/dengmawei/multimodal-rule-engine/commit/939078f)，补测只增加批量 2 单跑入口。已校验两版驱动摘要。[前两轮环境](data/environment.json)和[补测环境](data/repeat/environment.json)除驱动源码摘要外一致。每次销毁环境后重新核对清单。
- Windows 11 x64 26300，Ryzen 7 PRO 4750U，8 核 16 线程，可见内存 16,500,822,016 字节。联验 Java 进程堆上限 384 MiB，3 个可见处理器，TieredStopAtLevel=1。JDK 17.0.19、Maven 3.9.10、Node 24.14.1、Python 3.11.9。
- 独立回环环境，MySQL 8.0.46/InnoDB、单 broker Kafka 4.1.2、MinIO、Nacos 2.5.2、Nginx 1.31.10，包、工作台、控制、Worker 各一实例。主题 2 分区、副本 1，只写分区 0。固定 Worker 参与准入，控制服务执行单组 G1 两泵 V3，快照 R1，单目标 A R7。取数与每目标交付共用同一批量上限。每轮独立主题、来源、图、操作、库、对象前缀和回执目录。
- 变更限于联验驱动、测试探针、离线报告、反例、说明和脱敏样本。无生产代码、SQL、配置、接口或前端变更。Maven 及前端构建在冻结工作区执行。后续 main 上的其他改动没有纳入测量。

## 构建、持久化和真实代理

1. `mvn.cmd -B -ntp -f platform/pom.xml verify` 成功，20 模块，按 160 份 Surefire 和 Failsafe XML 汇总 766 项，失败、错误、跳过均为 0。工作台 `npm ci` 和 `npm run build` 成功。
2. 各轮执行包、控制、工作台、资产迁移 20、44、6、3 份，24 次跨库负例均返回 MySQL 1142。MinIO 回读成功并验证两次越权拒绝。Nacos 启动和收尾各核对 4 个本机回环监听。每轮 13 个子进程均已退出，私有临时目录均已回收。
3. Chrome 经 Nginx 真实建图、发布和启动。逐轮确认发布与启动的计划指纹、V3 运行实例、初始提交头与正式日志一致。未重跑全套浏览器回归、外部代理或跨机部署。

| 批量 | 环境存续时间（北京时间） | 启动记录 | 取回批数 | 轮询数 | 最大轮询间隔 ms | 逐帧、原始日志与目标 |
| --- | --- | --- | ---: | ---: | ---: | --- |
| 2 | 16:58:18–17:18:57 | [发布与启动](data/batch-2/publish.json) | 1,703 | 17,332 | 198.219 | [归档](data/batch-2/run.json.gz) |
| 16 | 17:19:00–17:34:47 | [发布与启动](data/batch-16/publish.json) | 1,427 | 16,733 | 307.711 | [归档](data/batch-16/run.json.gz) |
| 2 补测 | 17:35:07–17:50:48 | [发布与启动](data/repeat/batch-2/publish.json) | 1,793 | 17,033 | 162.201 | [归档](data/repeat/batch-2/run.json.gz) |

## 离线复算与失败路径

[复算程序](../../../build-support/local-integration/point_staircase_report.py)不连接数据库。根据每轮 10,199 条日志逐项核对 1 次授权、3,400 帧、3,399 次预留和 3,399 份确认。按每个采样点的日志前缀恢复首次可见时间，核对触发偏移、成员值、均温、前驱、尝试、目标落盘正文和回执。三轮均无缺帧、额外 PUT、重复生效、跳过或未决。按时间重算三段积压、窗口内吞吐、排空和延迟，生成的 JSON、CSV、SVG 与归档一致。

在冻结版本的 `platform/build-support/local-integration` 下运行 `python -B -X utf8 -m unittest discover -v`，32 项通过，其中[新增 9 项](../../../build-support/local-integration/test_point_staircase.py)。覆盖首帧无输出、同一采样内多个阶段、取回偏移错位、批量越界、时间不一致、提前确认、日志乱序、严格截止和排空遮蔽增长、旧短测混用及相同总量伪装十分钟。连接失败用原环境测试验证清理与阻断，未将连接失败计作业务成功。未在长测中注入目标拒绝、回执查询中断、授权撤回或崩溃，不能从正常确认推断其恢复能力。

## 主机负载旁证

[前两轮](data/host.csv)与[补测](data/repeat/host.csv)由旁路 Python 进程每约 10 秒读取 psutil 整机 CPU 百分比、可用内存 MiB 和当时 Java 命令行含 Maven 多模块目录标志的进程数。只保存时间和数值。该采集独立于正式驱动，复跑不会自动生成。各轮以浏览器写完启动文件的 UTC 时间加预热段结束偏移，估计定速起点为 09:07:49、09:23:55、09:39:43，各向后取 600 秒内的 60 个采样点。启动文件到首发还包含关闭浏览器和连接 Kafka 等短暂间隔，CPU 数据只能近似对齐。吞吐、排空和延迟全部用本轮单调时钟复算。
