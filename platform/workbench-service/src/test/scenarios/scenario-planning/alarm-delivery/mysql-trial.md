# 机组告警原修订及隔离报告的 MySQL 换池回读

基线 `7cc703e7b74b3d049b66bdabe716d1da0b86a0c7`，本次补充[隔离试算](isolated-trial.md)中尚未覆盖的本地真实持久化。工作台沿用现有单表 Mapper 和事务实现。新建独占 MySQL 8.0.46，在临时数据目录执行工作台 V001 至 V008 迁移。仅监听本机回环随机端口，核对监听进程归属后配置临时账号。

## 首轮实收

入口退出码 0。两项均首轮通过，无失败、错误或跳过，未重试。结束后确认本次 MySQL 进程已退出，原端口无监听。

| 用例 | 通过 | 实际核对 |
| --- | --- | --- |
| `AlarmDeliveryStoreIT` | 1 | 工作台创建草稿、表单建图、两次保存与隔离试算，关闭写池后以仅有 SELECT 的另一账号重建连接池、存储、工作台和试算服务 |
| `TrialStoreIT` | 1 | 保留原并发同号两次提交、报告一致、换池回读、跨主体拒绝、修订更新后旧报告标记过期及旧修订写入冲突 |

### 两版原文和报告

- 同一草稿的 R1 省略目标，R2 只在表单增加目标号 `alarms` 和绑定版本 `8`，资源摘要由服务端生成。两版均为 `COMMITTED`、`PARTIAL`。换池后逐版核对快照、指定修订原图、已提交意图及各 5 条已取得的包引用，当前图及编辑器内容仍为 R2。
- 仅在断言用的解析副本中摘出 `alarmDelivery` 检查目标，剩余原文与 R1 一致。全图保留 4 条连线、持续告警到 mapping 的交换及 count 审计终点。试算使用各自完整原图，试算指纹与发布指纹分离。
- 复用 `AlarmDeliveryIT` 的受控目录和 `AlarmFormTrialIT.interruption()`，运行机组温度快照、条件、持续告警、告警事件映射及事件计数五个真实发行包。每版 5 条记录，触发 1 次、恢复 1 次、转换 2 次，逐版校验预期结果及脚本摘要。报告号和隔离命名空间各自独立。
- 换池后分别按请求号和报告号回读完整证据，其他主体读不到。R1 仍可追溯且已过期，R2 未过期。只读账号下同号重试返回 R2 原报告，无法执行插入或更新。

### 旧证据的访问边界

| 条件 | 操作 | 实收 |
| --- | --- | --- |
| 移除目标目录授权 | 查报告 | `SCENARIO_TRIAL_PLAN_CHANGED` |
| 目标号和版本不变，目录成员顺序变化导致摘要漂移 | 同号重试 | `SCENARIO_TRIAL_PLAN_CHANGED` |
| 恢复目录后保持脚本标识，替换截止值 | 查报告及同号重试 | `TRIAL_PLAN_MISMATCH` |
| 调试授权撤销 | 查报告 | 403 |

拒绝后再次核对存储中的原证据、R2 快照和持包引用均未改变。

## 定向复跑

Windows、Java 17、Maven、Python 3.11 与 psutil。先准备上述五个 1.0.0 发行 ZIP，位于 `operator-examples` 下 sustained-alarm、condition-routing 和 event-count 各模块的 `target/packages`。在当前会话指定 `$env:MYSQLD_EXE` 为独立 MySQL 8.0.46 发行版的 mysqld.exe 绝对路径，同目录需有 mysql.exe。将 `$cache` 设为已预热的 Maven 本地仓库绝对路径。从仓库根目录运行。

```powershell
Set-Location platform
python -B -X utf8 workbench-service/src/test/isolated_mysql.py $env:MYSQLD_EXE $cache
if ($LASTEXITCODE -ne 0) { throw '隔离存储验证失败' }
```

入口核验仓内 `build-support/maven-central.settings.xml` 和缓存路径，离线调用 Maven，`-gs` 和 `-s` 同时指向该文件。仅选择上述两个测试类，要求各执行一项且均无失败、错误、跳过。客户端建库语句经标准输入传递，输出只保留阶段、测试结果及匹配的测试位置。

## 未覆盖范围

本轮真实库限本地临时 MySQL。身份、授权、资产快照、来源、目标目录和包服务使用受控替身，包规划使用本地回环测试通道。没有连接现有数据库、调用业务 HTTP 目标、正式发布或提交运行。未重复执行浏览器用例。真实授权目录、正式交付和双模式十格仍待联验。未开展 C104 测试联调或性能验证，不冻结、不签收。
