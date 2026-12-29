# 压差运行撤权前后与独立备份回放 · #174 / #148

2026-12-27 北京时间，分支 `dengmawei/m3-fe26-release-transfer`。**真实服务验证本轮无备份读数的路径。带备份读数的路径使用留存原件固定响应。** 两份证据的运行号、批次、数据源均不同。

## 版本

[上一轮通道证据](../sampling-channel/README.md) `a53f8794fb011b64d9c0f6328fa5a4d96bef6a48` 已先推送并回读，工作区干净。确认固定 C103 `e26660a89c5b1f67236b98b29934516f68f8a181` 包含 53a9eb9 且为远端 51faf27 的祖先。仅合入指定版本，合并提交 `22611510e85f7073c2bdbde2d43d1c8b00d52e41`，预合与实际树 `c19c9fc50b19acd3951b7b93121f583ee14b46e5`。工作台变更 `8d7ea7736bd22a7bfb3c04d02443475fc176bab3`，在 workbench-ui 执行 `git log -1 --format=%H -- tests/review/sampling-revoke` 取证据版。

## 同一运行的真实服务与 Chrome

[入口](../../acceptance/sampling/pressure.py)调用[采样服务脚本](../../../../build-support/local-integration/sampling_services.py)原 exercise，脚本 Git blob `26254b4ecc2ed291633e2a7308c80c7e68f5f21b`。服务脚本单独负责审批、命令、目标核账和拒写验证。[浏览器](../../acceptance/sampling/pressure.mjs)从独立 Nginx 加载 dist，页面只发 GET。上游记录 verified 时同步读一次运行中页面，撤权及拒写后新建 Chrome 会话读取中断状态。两次均只用本轮临时主体，未注入响应。

轮次 `e84e79a6d421`，Nginx 50719，控制服务 49959，工作台 54337，Worker 58762。原图 `609e5ad5-a185-46b3-acfd-d55b51b0fdab` R1，组 G1，运行 `run-b3fb9264-c54c-47ae-8a74-d249ee2eda6c` V1。制品和配置散列见 [services.json](services.json)。[代理日志](proxy.txt)共六次脚本 POST，依次为 publish、start、prepare、channel、revoke 和撤权后的拒写验证。最后一次为 409，其余五次为 200。无 502，静态 favicon 404。

| 时点 | 原件与实测 |
| --- | --- |
| 无许可 | 脚本和[页面](denied.png)均返回 [403 SAMPLING_PUBLICATION_DENIED](denied.json)。精确授权只涉及原修订，草稿保持 PARTIAL |
| 运行中 | [原意向](managed.png)为 START，受管修订 1。真实 [Chrome](approved.json) 读回发布、启动、prepare 和 V1，确认按钮禁用。[总览](summary.png)定位[诊断](detail.png)并返回同一运行行，恢复焦点 |
| 运行中分段 | GET /progress 返回 200，逐字段匹配脚本结果。[source](source.png) 显示 D101 来源分区 0、下一位置 2。其他阶段不借用该设备位置。[join](join.png)、[calc](calc.png)、[out0](out0.png)、[out1](out1.png) 与 source 的 p0 提交均为 2。耗时与备份没读数，显示未提供和未观测 |
| 运行中投递 | A 与 dp 各累计确认 2，分别无积压、未知回执和在途项。脚本按两条末帧原始身份经 Nginx 各 GET 一次原尝试，均返回 CONFIRMED，与页面展示的 attemptId、发送次数和回执一致。原件 allowedAction 为 NONE，页面没有触发额外尝试查询或写入 |
| 原始核账 | A 第一次 PUT 已落盘但丢回执，按原 effect 和 attempt-c7422a5d7afd… GET 确认一次。第二次 PUT 对应第二条记录。A 落盘和 dp 订阅均为 0.7、0.8。此 GET 是宿主对目标的原号查询，另两次末帧 GET 是脚本向控制服务核对回执 |
| 撤权和拒写 | [服务脚本](stopped.json)发出 revoke 后结果 INTERRUPTED。原通道空体 POST 返回 409 RUN_PREPARATION_REQUIRED，未新增 PUT。撤权前后两行 PUT 日志逐字节相同 |
| 中断后 | [Chrome 新会话](revoked.json)分别核对[原 prepare](after-prepare.png) 和 [revoke](after-revoke.png)。START 决定仍为修订 1，当前为 V1 修订 2、已中断、无操作许可。原点保留，确认按钮禁用。[阶段查询](after-progress.png)返回 404 POINT_OBSERVATION_NOT_FOUND，未回填旧曲线。父运行 /runs 仍返回 RUNNING / WAITING_INPUT，不能用它推定受管写权或恢复运行。若需摘要同步显示中断，待控制端提供受管关联投影 |

## 带备份的留存样本回放

[固定响应测试](../../browser/run-monitor.spec.mjs)取 [pressure-backup.json](../../../../docs/managed-services/samples/pressure-backup.json)，Git blob `6a7a47a9577d6b4738214559bb41d85189d74332`，轮次 `565318bda338`，运行 `run-9ea27353-0542-4b98-ac3d-022c2674ed8d`。用空运行列表提供查询入口，按原空间与原运行号读取样本 progress，未将样本拼到真实通道。本轮没有连接 ClickHouse 或 Redis。[Chrome 回放](backup-replay.png)逐阶段确认备份已启用，最近提交 2026-12-27T14:40:43.591Z，D101 下一位置 2。样本 raw.reception 为 false。页面明确说明正式接收和目标确认需分别核对。

## 复跑

环境、打包、构建和固定响应 Chrome 命令沿用[通道轮说明](../sampling-channel/README.md#复跑)。在 workbench-ui 执行以下命令，等待前一轮结束再执行下一轮，逐项检查退出码。

```powershell
python -B -X utf8 tests/acceptance/sampling/pressure.py --channel
node node_modules/@playwright/test/cli.js test run-monitor.spec.mjs --workers=1 --grep '采样查证'
```

真实轮在 node_modules/sampling-revoke-* 保留脱敏结果。单独回放截图写到 Playwright 测试输出目录的 backup-replay.png。无参和 --managed 保留各自原断言，分别两次和三次脚本写入，原始实测见[双模式记录](../sampling-signed/README.md)。本次真实服务只运行 --channel。

[回归摘录](regression.txt)记录 Maven 定向打包 14 + 18 项、工作台构建、292 项单测通过，Vite 入口 632.66 kB 有体积警告。固定响应首次 30 项通过、1 项失败，备份回放的 `**/api/**` 匹配到 Vite 的 /src/api/ 模块，等待登录框超时。改为只匹配当前源根路径 `/api/**` 后，按相同筛选重跑 31 项全部通过。真实服务联验未用此拦截。

本轮不覆盖正式接收链路、真实备份落库、Redis 恢复、长时调度、跨主机迁移或其他图。未执行全量 Maven verify、全部浏览器回归或压测，未改主线，集成签收另计。
