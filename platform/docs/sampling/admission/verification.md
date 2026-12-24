# 发布与启动联验

2026-12-24，北京时间。任务 [#104](https://github.com/dengmawei/multimodal-rule-engine/issues/104)，F3、F5。合入点流后的基线 `d650f96`，受测实现 [42e0f8c](https://github.com/dengmawei/multimodal-rule-engine/commit/42e0f8cdf5a468e1473bb9a68de034d1f42aea27)。Windows、Temurin 17.0.19、Maven 3.9.10、Python 3.11.9、Node 24.14.1、Chrome 159.0.8154.113。

## 持久化与命令

[控制及资产联验](../../../control-service/src/test/java/io/gewu/platform/control/application/SamplingAdmissionIT.java)使用全新回环 MySQL 8.0.46。控制和资产独立账号，控制库 45 个迁移、资产库 9 个迁移。使用已保存的五节点压差计划，重新注册设备、绑定两条直报并冻结 G1。工作台图、包引用、登录身份与固定 Worker 应答由夹具提供，真实资产库执行快照保留、写权预留、拟建点和来源结算。控制命令、锁和许可使用实际 MyBatis 事务。原始[命令摘录](commands.txt)与[三组分区凭据](permits.json)只使用隔离环境的合成身份。

| 验收项 | 实测 |
| --- | --- |
| 发布检查后改目录 | 只读预览无控制记录。改动后发布被 STALE_DIRECTORY 拒绝，重新取证后 R1 已发布、无实例。P101.dp 来源 BOUND，影响点为 P101.inlet、P101.outlet |
| 容量与失权 | 无空位时默认拒绝且未调用准备，显式等待超时返回 RETRY_EXPIRED。另一轮窗口内空位恢复才开始装配。错误布局、包撤权和授权失效均未产生许可 |
| 丢失安装回执 | 夹具在收到原许可后丢弃响应，查证重装逐字段一致的原决定。GET 接口读回同一运行，监控状态 WAITING。相同请求异文拒绝 |
| 暂停、恢复和停止 | R2 启动，R3 暂停撤销全部许可，R4 恢复时 5 个分区从代次 1 切到 2。撤权、旧许可和未授权 ACTIVATE 均被拒绝。R5 停止后原发布仍持有写权 |
| 同修订并发 | 两个请求都拿到完整准备回执后同时竞争 R5。只有一个取得 R6 和 5 份许可，另一个返回 CONTROL_REVISION_CONFLICT。R7 停止后运行门为空。总计 16 条命令，待结算记录为零 |

## Worker 与前端

- [Worker 联验](../../../workbench-service/src/test/java/io/gewu/platform/workbench/graph/application/SamplingTrialJointIT.java)使用实际编译的多分支图、六个本轮 ZIP、回环包材料应答、正式加载器和会话账本。部分许可、过期许可均拒绝，同文安装两次回执一致。只有 point 输出阶段能取得 P101.dp 的点流绑定及两个上游，其他分区为空。关闭后拒绝迟到安装。
- 依赖 [#84](https://github.com/dengmawei/multimodal-rule-engine/issues/84)、[#85](https://github.com/dengmawei/multimodal-rule-engine/issues/85)、[#86](https://github.com/dengmawei/multimodal-rule-engine/issues/86)、[#88](https://github.com/dengmawei/multimodal-rule-engine/issues/88) 与前端 [#75](https://github.com/dengmawei/multimodal-rule-engine/issues/75) 均已关闭。本次沿用共享入口、来源和执行归属约束，未启用旧控制会话。前端在 `dc559fc` 基线上运行，工作台构建、203 项单测和 8 项针对性 Chrome 测试通过。浏览器使用固定接口样本，与服务侧查证测试分开统计。
- [构建和测试摘要](verification.txt)中最终 Maven verify 为 23 个模块、940 项，另跑上述两项专项。开发中一次并行构建覆盖同一目录导致 Mapper 类缺失，另一次丢包夹具重复设置模拟应答触发空指针。切换串行并修正夹具后从空库复跑，不计失败轮次。

## 复跑与交接

在 platform 下执行。Python 使用[本地联调](../../local-integration/README.md)的依赖和独立 MySQL 可执行文件。脚本创建并清理临时卷，不接受已有数据库地址。Maven 工程共享 target 目录，以下步骤串行执行。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=3 -XX:TieredStopAtLevel=1 -Xmx768m'
mvn.cmd -o -B -ntp -T 2 verify
python -X utf8 operator-examples/result-output/package-operator.py
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 -Xmx512m'
python -B -X utf8 control-service/src/test/scenarios/sampling-admission/verify.py --mysql $env:MYSQLD
mvn.cmd -o -B -ntp -pl workbench-service -am test '-Dsampling.trial.joint' '-Dtest=SamplingTrialJointIT#samplingWorkerActivation' '-Dsurefire.failIfNoSpecifiedTests=false'
Push-Location workbench-ui
npm.cmd ci --offline --no-audit --no-fund
node --test --test-concurrency=2 tests/unit/*.test.mjs
npm.cmd run build
node node_modules/@playwright/test/cli.js test --workers=1 graph-pressure.spec.mjs graph-temperature.spec.mjs run-monitor.spec.mjs --grep "发布|交接|激活权限|commands|controlScope"
Pop-Location
```

本次范围为单个固定 Worker 会话的发布与准入。未跑全部真实服务串联的浏览器、网络断链、多个 Worker 接管、跨规则连续消费、真实点流落盘和外部 HTTP 交付，未部署生产。C50、C52、C53 对接时按[准入接口](README.md)核对当前运行门和每个阶段的写点范围，沿用原始提交身份验证数据通道。版本热交接及逆向接续另按交接协议授权。
