# 压差采样签发与原号查证 · #174 / #148

2026-12-27 北京时间。在同一候选上串行运行两套隔离环境。**已确认真实发布、启动、签发及原运行往返。阶段读数未就绪，实际交付未验证。** 本轮未合主线，未签收。

## 候选和复测范围

- 分支 `dengmawei/m3-fe26-release-transfer`。先在 C103 `51291c526b719aabbc752a0268ef6faf2716bd50` 上完成工作台 `2737148c2762afa7b6584c0e35267b576126bcbd` 和[普通采样证据](../sampling-pressure/README.md) `22cfae54fd69fe47ed5bc90563518ba7423ab23c`。该记录包含基线、FE20 版本、首次失败和复跑环境。
- 继续合入远端核实的 C103 `2309aa02bc578bcc22a9b55db00107cece978785`，合并提交 `3bb48ea9f809d3881cbaacf50033216173d9b739`，树 `d874708ea5d7e8f2712b4f79001cc5ab7884bb76` 与预合一致。受管查证适配及双模式验证 `914ef5a5aab164a0ec87e0e9dbb93a9383c7368f`。在 workbench-ui 下用 `git log -1 --format=%H -- tests/review/sampling-signed` 取本证据版。
- [专用入口](../../acceptance/sampling/pressure.py)调用[上游原脚本](../../../../build-support/local-integration/sampling_services.py)的 PRESSURE exercise，脚本 Git blob `8e9073d94efd465c57dbf404cd891155eb9e10fa`。原脚本负责配置审批和命令提交，入口把场景发布查询、point-rules 和受管请求转给本轮独立 Nginx。[Chrome](../../acceptance/sampling/pressure.mjs)加载生产构建，沿用同轮主体，只发 GET，无响应替换。每轮 FE26 和 FE20 共用同一运行，各轮独立建库、配置分组、对象存储、消息服务、端口和身份。各自 services.json 的 gateway 记录制品及配置散列，proxy.txt 只记方法、路径与状态。

## 受管模式

[服务记录](services.json)轮次 `8f6d07286ad7`，[代理](proxy.txt) 59227，工作台 52548，控制服务 59491。图 `1ba22d05-90cc-48bc-87b8-9c7ee8881fb7`，运行 `run-ddbc4af1-6879-496e-8cd1-98677a9b5773`，V1。

| 核验项 | 实测对照 |
| --- | --- |
| 原修订许可 | 脚本和[页面](denied.png)在无许可时均收到 [403 SAMPLING_PUBLICATION_DENIED](denied.json)。精确批准 G1 压差图 R1 后，scenario-publication 回读原图 R1，发布和启动后草稿仍为 PARTIAL |
| 两次独立命令 | 脚本各提交一次，[发布](publish.png) CONFIRMED / IDLE，控制修订 0→1。[启动](start.png) CONFIRMED / RUNNING，1→2。页面查原请求 publish 和 start，与脚本回执一致。当前运行与 runtime-plan 的运行号、版本、图修订及计划指纹一致 |
| 单独签发 | 上游按刚生成的运行号、规则 stage-planner-v1 和原主体授予 600000 ms 的 START、REVOKE，控制服务重启前后运行计划相同。脚本以运行计划 compiledFingerprint 和 V1 提交一次 prepare，受管修订 0→1。未以采样许可代替受管授权 |
| FE26 [受管查证](managed.png) | 以同一运行号在受管查证输入原请求 prepare。[浏览器记录](approved.json)只有两次受管 GET，分别查 commands/prepare 和当前状态。原决定与服务回执逐字段一致，结果 START，当前 V1、修订 1，未中断。五个阶段标识逐个与计划匹配，各自 p0、代次 1、继承提交序号 0。查证前后确认按钮禁用。代理共三次 POST，均为上游脚本发出 |
| FE20 [运行总览](summary.png) | 匹配原运行、版本、组和计划，进入[诊断](detail.png)后返回同一行并恢复焦点。WAITING_INPUT，提交和交付均为 NONE。progress 返回 404 POINT_OBSERVATION_NOT_FOUND，页面无阶段曲线。启动原点不能证明成员处理进度或目标收到数据 |

## 同候选普通模式

默认 managed=False。[服务记录](ordinary/services.json)轮次 `c00c715b6858`，Nginx 60142，工作台 51157，控制服务 58804。[原稿拒绝](ordinary/denied.json) 403，获准后图 `97ce5801-a448-4641-9fda-33df474e7628` R1 两次命令分别确认 IDLE 和 RUNNING。[代理](ordinary/proxy.txt)只有这两次脚本 POST，无 managed-runs 请求。[Chrome](ordinary/approved.json)查证同一运行 `run-fa288e88-c85b-41bb-81ed-779b749888e6` V1 并返回[总览](ordinary/summary.png)，原行恢复焦点，阶段仍为 404 POINT_OBSERVATION_NOT_FOUND。

两轮均未出现 502，静态 favicon 返回 404。旧 [502、权限和未准备拒绝](../managed-http/README.md) 单独保留。未执行受管撤销、接管、回退或其他场景的真实写入。后续需有真实输入、逐阶段观测和逐目标交付证据再复测，不能据此开放写入口或判定最终交付。

## 复跑

沿用[普通采样复跑环境及命令](../sampling-pressure/README.md#复跑)。从空构建目录复跑时，在原 Maven package 的 `-Dtest` 列表追加 `ManagedRunLifecycleTest`，保留两种算子打包及均温档案步骤。然后按原步骤执行工作台构建、单测和选定浏览器回归。最后在 workbench-ui 串行执行以下两条命令，每次等待服务退出并检查退出码和独立目录。

```powershell
python -B -X utf8 tests/acceptance/sampling/pressure.py --managed
python -B -X utf8 tests/acceptance/sampling/pressure.py
```

本次增量复测复用上一轮同源码生成的算子档案，重打服务及 result-output 包。[复测摘录](regression.txt)记录 Maven 定向 14 + 18 项，工作台构建、单测 291 项和固定响应 Chrome 29 项通过。Vite 入口 630.99 kB 有体积警告。未跑全量 Maven verify、全部 Chrome 套件或压测。真实联验分别产出 node_modules/sampling-signed-* 和 node_modules/sampling-live-*，只保存脱敏摘要、代理记录和选定截图。
