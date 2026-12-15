# WP09-T05 有界事件时间外部交付

依据 S3 规划 §6.4、§8.6 及 A09-S3-03、A09-S3-04。文档覆盖外部效果责任、目标确认与完成门。Worker 换主、恢复材料缺失、旧分支拒绝分别由对应 T05 开发与 QA 回执核对。

## 交付契约

固定计划的终端 `sample-receipt-out` 绑定同一个可幂等写入、可查询确认的目标。目标标识和地址摘要在时间运行门首次打开时固定。S1/S2 的目标继续使用原协议。事件时间交付载荷使用恢复前沿 R 保护后的正式捕获结果，保留原 `effectId`、帧引用、实体及记录时间。当前终端目标只接收业务效果，时间位置 W 和 END 保留在权威时间帧。

| 状态 | 持久证据与允许的下一步 |
| --- | --- |
| `PENDING` | R 后捕获与交付责任同事务入库。先保留原效果，轮到队首时才签发外部尝试。 |
| `UNKNOWN` | 原尝试在网络调用前入库。先按原效果查证。只有可信目标明确确认 `ABSENT` 且前次尝试租约已到，才允许同效果重新派发。查询失败时保留原责任。 |
| `TARGET_OBSERVED` | 已在本地保存原目标回执。重新读到同一目标、效果、载荷摘要及回执 ID 后，才能保护确认。未获得同样证据时保留责任。 |
| `ACKNOWLEDGED` | 目标重查成功，确认与审计同一控制事务提交。查询和重复推进保持稳定。 |

具有 `SAMPLE_RESULT_READ` 的调用方可按原请求读取 `GET .../time-input/execution/delivery` 和 `.../delivery/{effectId}`。受控结果观察者可按原运行操作读取 `GET /api/control/spaces/{space}/sample-starts/results/{operationId}/time/delivery` 和 `.../delivery/{effectId}`。各读操作使用原空间 ACL 并记录审计。效果摘要和回执标识属于元数据，载荷仍由原字段策略控制。持有运行控制权限的原主体可调用 `POST .../time-input/execution/delivery/{effectId}/advance`。202 表示目标责任仍待确认，200 表示原效果确认完成。

首次发送前保存 UNKNOWN 和 120 秒租约，租约使用数据库时钟并覆盖现有目标适配器最高 60 秒的请求时限。原运行行锁串行化交付责任和捕获事务。目标 `PUT` / `GET` 在事务外执行。进入恢复或停止期间，已经获得 R 并捕获的责任由控制面继续保管，外部交付无需旧 Worker 会话。正常 `finish` 仍需全部 R、捕获、目标保护确认和资源释放，外部队首或未确认效果存在时不能关闭完成门。

跨 Unit 按控制面入队次序发送，Unit 内保留捕获前驱顺序；阶段的业务事件时间各自保留在原记录中。

## 开发验证证据

A09-S3-03/04 正向实测的 `runScope` 为 `ref-bb9a2c9a9296`。目标已落盘后用 HTTP 502 丢弃有效 ACK，控制进程 33376 被强制结束并由 36612 接续，同时替换目标 PID 4300→10956，保留原目标目录。查询原效果得到 `TARGET_OBSERVED` 后再次强制重启控制进程 36612→6680。目标不可达时原观察未升级，由恢复后的原目标返回同一回执才提交 `ACKNOWLEDGED`。四条窗口效果在同一运行内以四次实际 PUT 和五次查询完成，重试保持原效果和回执身份。通过正式接口确认队首阻塞及终结门，最终运行 `COMPLETED`、包用途 `RELEASED`。 实测事实〔本地归档〕 · 构建摘要〔本地归档〕

不支持查证且无安全幂等的全链实测使用正式包安装、工作台保存、控制与 Worker 执行链路，`runScope` 为 `ref-03385978603c`。目标真实落盘后用 HTTP 502 丢确认，控制进程 36580→2252、目标进程 12616→4608。两次原效果查询均返回 HTTP 405，控制库持有原效果、尝试和帧摘要，仍为 `UNKNOWN`。目标实际接收一次 PUT，磁盘载荷摘要与控制库一致。整条运行保留 3 待派发、0 确认，结束请求被拒绝，两个包的用途保持 `ACTIVE` 且 Worker 材料仍在。 实测事实〔本地归档〕 · 真实目标落盘摘要〔本地归档〕 · 构建摘要〔本地归档〕

独立传输边界复测通过制品内的生产协调器和 HTTP 适配器确认未知目标不会触发第二次发送，同时覆盖控制存储适配返回过期尝试租约的情况。该项使用控制存储测试适配，外部目标、落盘、重启及生产发送决策均为实测。 边界实测〔本地归档〕 · 制品类摘要〔本地归档〕

## 部署与复测

沿用 `gewu.run-start.delivery-enabled` 和外置 `delivery.*`。先在授权的非生产库应用 `V023__task_time_delivery.sql`，并满足已有时间运行迁移与 `gewu.time-execution.enabled` 前提。`captureSinks` 与 Planner 绑定必须显式登记精确 `sample-receipt-out` 连接器。配置位于 `platform/config-examples/nacos/control-service.yaml` 和 `platform/config-examples/control-run-start.properties.example`。测试使用隔离随机空间、正式应用制品、真实 MySQL/MinIO、独立目标 JVM 和原持久目标目录。受测目标配置、用户凭据与目标凭据留在私有目录。

```powershell
# 在隔离源码副本的 platform 下执行，预先提供 workbench-ui/dist。
$env:JAVA_HOME = 'C:\example\tools\jdk-17.0.19.10-hotspot'
$mvn = 'C:\example\tools\apache-maven-3.9.10\bin\mvn.cmd'
$project = '<工作区绝对路径>\platform'
$archive = "$project\target\wp09-verification\t04-release-20261204\period-aggregate-operator.zip"
$connections = 'C:\example\config\wp01-t02\connections.properties'
& $mvn -B -ntp -o '-Dtest=B1PackageArtifactTest,TimeDeliveryCoordinatorTest,SampleDeliveryCoordinatorTest,SampleDeliveryBoundaryTest' `
  '-Dsurefire.failIfNoSpecifiedTests=false' '-Dit.test=PeriodApplicationsIT' '-Dfailsafe.failIfNoSpecifiedTests=false' `
  '-Dt05.time-delivery=true' "-Dt04.ui-root=$project\workbench-ui" '-Dt07.node=C:\example\tools\nodejs\node.exe' `
  '-Dt09.nginx=C:\example\tools\nginx-1.31.10\nginx.exe' "-Dt02.connections=$connections" "-Dt04.package=$archive" verify
```

不具备查证与安全幂等能力的全链复测使用 `-Dt05.time-delivery-no-lookup=true`。该场景通过正式工作台 API 保存第二版图并规划，隔离目标实际保存首次效果并丢确认，对同效果的 GET 返回 HTTP 405。若控制面重复发 PUT，该目标会追加一份效果。验收要求保留原 `UNKNOWN`、原尝试和未释放用途。环境异常记录分别保留首轮预览超时、第二轮原包接纳仍为 `RUNNING`、第三轮 MySQL 通信中断期间 Worker 准备结果未知。 首轮〔本地归档〕 · 第二轮〔本地归档〕 · 第三轮〔本地归档〕
