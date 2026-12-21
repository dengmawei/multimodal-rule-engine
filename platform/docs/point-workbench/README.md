# M1 第四批前端配套联调

关联 [#36 FE07-D](https://github.com/dengmawei/multimodal-rule-engine/issues/36)、[#34 FE05-D](https://github.com/dengmawei/multimodal-rule-engine/issues/34)、[#37 FE08-D](https://github.com/dengmawei/multimodal-rule-engine/issues/37)。

## 验收范围

| 场景 | 实际链路 | 检查要点 |
| --- | --- | --- |
| 计划及准入 | Chrome、Nginx、工作台、包服务、控制服务、固定 Worker | G1 从资产选点，P101 与 P102 逐泵等权。0 秒无效，15 秒可用，90 秒超授权。启动检查单独识别资源等待、失权、能力不足和恢复可用。 |
| 补绑返回 | 同一代理下的资产目录、采集目录、计划与发布检查 | G1 增加 P103。取消保留缺绑提示。补绑 cp3de 后重新核对全员、计划和原修订准入。原快照 R1 仍为两泵，缺绑清除，成员差异保留。另一轮在真实绑定写入后延迟响应，切换到新稿再返回回执。 |
| 恢复与交付 | 独立 JVM、Kafka 分区日志、Redis 检查点、HTTP 目标 A、Chrome 与 Nginx | 故障副本缺第 2 帧，页面显示 mean / G1 可恢复至 1、需恢复至 3。切回完整日志重放 2、3。第 4 帧交付后丢失回执，按原尝试查证，拒绝替换尝试 ID，最终同一效果只写入一次。 |

前两项使用正式服务接口。启动检查不会启动规则。每轮只在本机独占目录、临时数据库与桶内准备数据。等待资源使用独占 Worker 唯一命令槽中的关闭回执，失权与能力不足通过同一地址重启 Worker 复现。

恢复场景沿用[分区恢复联验](../point-recovery/README.md)，读取本轮冻结的 R1 与实际来源标识，使用四条固定采样。恢复探针在独立运行范围内驱动真实协调器。仅在联验进程中用 [PointObservation](../../build-support/local-integration/PointObservation.java) 为这一个分区提供只读查询，专用 Nginx 只向本轮观察者开放该场景。查证使用日志中的原尝试调用目标 GET，协调器独立查证并持久化确认。浏览器不能发起重放或重投。此项不覆盖 [#26](https://github.com/dengmawei/multimodal-rule-engine/issues/26) 的生产查询服务、正式运行实例接入及多租户授权。

## 联调证据

2026-12-21 在本地 `main` 的 `bb24be0` 及本次未提交改动上验证。使用 Java 17.0.19、Node.js 24.14.1、Chrome、Nginx 和独占的 MySQL 8.0.46、MinIO、Kafka、Redis、Nacos。前端生产构建、106 项单元测试和 100 项浏览器回归通过。后端执行定向 Maven 构建和测试，另复跑原有分区恢复脚本。以下代理联调有独立的浏览器与持久化证据。

| 核对项 | 浏览器画面 | 服务记录 |
| --- | --- | --- |
| 有效期与原计划 | [0 秒](evidence/VALIDITY_INVALID.png) · [15 秒](evidence/PUBLISHABLE.png) · [90 秒](evidence/VALIDITY_SCOPE_DENIED.png) | [逐次预览及原计划指纹](evidence/create.json) |
| 资源与授权 | [等待资源](evidence/WAITING_CAPACITY.png) · [失权](evidence/SCOPE_DENIED.png) · [缺少能力](evidence/CAPABILITY_MISSING.png) · [恢复可用](evidence/STARTABLE.png) | [Worker 现场](evidence/workers.json) · [等待](evidence/WAITING_CAPACITY.json) · [失权](evidence/SCOPE_DENIED.json) · [能力](evidence/CAPABILITY_MISSING.json) · [可用](evidence/STARTABLE.json) |
| 资产补绑 | [取消](evidence/cancel.png) · [绑定后](evidence/bound.png) · [重查](evidence/recheck.png) · [切换草稿](evidence/switch.png) | [原修订前后差异](evidence/repair.json) · [迟到回执](evidence/late.json) |
| 恢复与交付 | [缺口](evidence/gap.png) · [未决](evidence/unknown.png) · [查证](evidence/lookup.png) · [确认落账](evidence/acknowledged.png) | [浏览器查询与响应](evidence/observation.json) · [日志、检查点与目标实效](evidence/journal.json) |

计划预览中，连线未完成时会出现端口数量诊断。以三条边连齐后的整图结果验证有效期。补绑后再次预览通过，原 R1 仍然有效。当前成员清单已变，发布检查继续返回 `MEMBERS_CHANGED`，需重新选点并保存才能采用三泵方案。切换草稿场景单独建库，因此规则 ID 与正常返回场景不同。

对目标 A 的两次页面查询、一次协调器确认使用同一效果和尝试。独立审计前共有三次 GET。三条输出各一次 PUT，第 4 帧对应的均值为 35 ℃。目标回执已查到与协调器已写入确认分开取证。证据包省略了 Worker 会话标识。

## 复跑

按[本机联验说明](../local-integration/README.md)准备工具和 Python 依赖。在仓库根目录构建平台，确保四个算子归档已生成。在 `platform/workbench-ui` 执行 `npm.cmd ci` 及 `npm.cmd run build`。使用 Chrome 和可启动临时进程的独占环境。以下 PowerShell 变量指向本机可执行文件、Kafka 库目录及 Nacos 服务包。输出目录须为新路径，父目录应为受控的本机短路径。

```powershell
python -B -X utf8 platform/build-support/local-integration/point_workbench.py `
  --mysql "$mysqld" --kafka "$kafkaLibs" --redis "$redisServer" `
  --nacos "$nacosJar" --minio "$minioExe" --nginx "$nginxExe" --output "$evidence"
```

默认依次运行 `late` 与 `normal`，各自新建环境。可用 `--case late` 或 `--case normal` 单独复跑。临时用户凭据通过标准输入传给浏览器。报告中不应包含令牌、连接配置或服务日志。

- [计划与资产脚本](../../workbench-ui/tests/acceptance/point-admission.mjs) 保存 `create.json`、各项启动检查记录、`repair.json`、`late.json` 及对应截图。比较原图、修订、计划指纹、成员和缺绑清单。
- [监控脚本](../../workbench-ui/tests/acceptance/point-observation.mjs) 保存 `observation.json` 和四个观测时刻的截图。用 `journal.json` 的恢复边界、原尝试、回执、查询和实际写入顺序交叉核对。审计读取单独执行，不追加 PUT。
