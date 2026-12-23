# 业务资产目录差异与影响清单

2026-12-23 北京时间 · [#70](https://github.com/dengmawei/multimodal-rule-engine/issues/70) · F1 · 基线 `4223f1316d449638d634023a4885535facd2d487` · 实现及测试 `7a24f7e3683a8bff71fb9ef760545732d82398c0`

## 主线集成复测

2026-12-23 北京时间，集成提交 `01a37e7609f3be21a72085d0029b045949083b7d`，同步主线 `77baf15cdf9534ca27452a31c5f916aea1adba36`。下文首轮记录中的资产模型 V005、18 张表仅适用于早期分支。当前部署按[迁移清单](../../asset-service/maintenance/README.md)执行来源同步 V005 和资产模型 V006。两份 SQL 与各自原文件逐字节一致。

复用下文环境和复跑命令，浏览器命令末尾增列 `source-catalog.spec.mjs`。本轮使用 javac 17 编译集成源码进行隔离演练。104 个类和资源与 Maven 资产包逐字节相同，资产包及演练所用 12 个依赖与控制服务 BOOT-INF/lib 逐个相同。

| 验证 | 预期与实际结果 |
| --- | --- |
| [空库与来源改名](integrated-sync.txt) | MySQL 8.0.46 回环端口 65527。6 项迁移连续，两套功能表均在，20 张表名与 InnoDB 引擎全部匹配。五行选三行、绑定保留、U01 去重、两代快照及旧格式回退保护均符合原预期。在 P061 升级后用本地合成批次确认 D061 的两点，再改设备名称，两点均由 MATCH 变为 RENAME。重复确认返回相同结果，实例、属性、继承版本、组和目录修订不变，仍可复读两代原文 |
| [旧库副本](integrated-copy.txt) | 回环端口 59012。复制 V003 历史数据后按 V004 至 V006 升级，核实 20 张表。重试、回退、旧版回读及重升均通过。超限保护触发后 3,202 点保留，三个空间对账通过 |
| [构建和页面回归](integrated-checks.txt) | 首轮并行验证时 ProcessSupervisorTest 第 95 行预期 TERMINATED_UNCONFIRMED，实得 TIMED_OUT，首轮失败。浏览器结束后按原超时、原断言重新执行全量离线 Maven verify，23 个模块成功，888 项测试无失败、错误或跳过。Vue 生产构建和 167 项单测通过，保留分块大小提示。Chrome 固定响应 38 项通过，资产 21、均温画布 14、来源目录 3 |

此次未连外部来源和真实代理，页面联合验收仍交接给 #55。

## 首轮核对结果

在 Windows、Temurin 17.0.19、Maven 3.9.10、MySQL Community 8.0.46 / InnoDB、Connector/J 9.7.0、Python 3.11、Node 24.14.1、Chrome 159.0.8154.113 执行。使用 [API 请求样本](requests.json) 描述消费契约。[实际持久化结果](mysql-model.txt) 来自 [Java 演练](../../asset-service/maintenance/AssetModelProbe.java) 调用资产服务和真实 MySQL。建库和数据生成只在临时回环实例中执行，未连接现有库。HTTP 测试使用 MockMvc，浏览器测试拦截固定请求。这三类结果分别核对。

| 检查 | 独立预期 | 实测 |
| --- | --- | --- |
| D061 到 P061 的五行清单 | 五项初始新增，只提交前三项。同实例沿用上笔修订，剩余两行不变 | P061 两项、P063 入口已绑，P064 仍为 R1。原清单复查前三行 UNCHANGED，P063 出口基准过时，P064 入口 ADD。争抢 D061 入口返回 SOURCE_OCCUPIED |
| 模板追加转速与额定功率，关闭扩展 | 预检零写入，只升级 P061。P061 原有绑定及修订不变，新增点未绑，P063 维持旧版 | P061 模板 R1 → R2、实例 R3 → R4，保留 inlet、outlet 及完整来源，新增 speed。受影响组 GA、U01。P063 仍继承 R1，可扩展 speed，升级时 EXTENSION_CONFLICT。P061 再扩展返回 EXTENSION_DISABLED |
| 直接子件和组级点 | 父件只读，组级测量独立于成员 | P061 只投影 motor 角色的 P063。以父件身份换绑 P063.inlet 被拒。U01 的 unitMeter 作为组级点所有者返回，未进入成员清单 |
| 树与多归属 | P061 同属 U01、GA。GA 另含 P063。两条路径到 P064 只计一次 | U01 直属 P061，含下级 P061、P063，含一跳关联再增 P064。移除一条路径计数仍为 1、2、3。每笔预检和写入影响一致，旧目录修订重提拒绝 |
| 关系编辑与两代快照 | 变更仅影响编辑视图，所有已冻结内容可按原引用复读 | U01 每次影响清单均包含 v1 R1 和 v2 R2。两代原文复读相等，v1 对当前无换绑差异。未确认属性时 v2 拒绝，额定功率 75 → 80 kW 后另冻 R3，差异只含 P061 的 memberChanges，增删和换绑均为空 |
| 旧格式保护 | 已写入新版数据时旧工具不能清表或覆盖 | 拒绝 MODEL_MIGRATION_REQUIRED。旧库兼容演练使用另一独立副本 |

全量离线 Maven verify 的 23 个模块通过，含 8 项工程约束检查、12 项资产服务测试和 2 项新增控制器测试。见[构建与浏览器摘录](checks.txt)。

[领域测试](../../asset-service/src/test/java/io/gewu/platform/asset/AssetModelTest.java)另核对直接子件不递归、同父重复角色、多父、树和部件环、非法数值、缺属性、禁止覆盖与跳版。[控制器测试](../../control-service/src/test/java/io/gewu/platform/control/api/AssetModelControllerTest.java)核对只读预检后提交 403、写入冲突 409、越空间、伪造字段和标量类型错误。[前端单测](../../workbench-ui/tests/unit/asset-pairing.test.mjs)核对同模板两代定位及缺失版本。Vue 类型检查和生产构建通过，有大于 500 kB 的分块提示。167 项单测通过，Chrome 固定响应回归 35 项通过，其中资产 21 项、均温画布 14 项。

## 迁移与复测差异

[副本演练](mysql-migration.txt)从 V003 复制 6 张表后执行 V004、V005，核对 18 张 InnoDB 表。旧持有者不符、跨空间绑定、目标占用及旧正文被改均拒绝。103 个实例、207 个业务点、4 项绑定回退至旧版读回后再升级。旧版主动移出一名成员，成员行从 3 变为 2。两代各两份历史正文保持一致，持有释放后状态符合预期。另建 3,202 点大目录，旧格式超限回退拒绝，3 个空间复核通过。

首轮影响清单只列出 v1，改为从两代快照正文按组批取精确引用，并在每次关系变更中逐项核对。第一次副本演练在旧客户端 TLS 握手时连接中断。缩小演练类路径后首次漏装 operator-sdk，加载 ResolveContext 失败。两次失败均不计通过。补齐依赖后依次在 65398、56893 两个新回环实例重跑空库和副本，均正常退出。最终持久化演练用 javac 17 从本次资产源码编译，资源与 Maven 输出一致，另 12 个依赖逐个与控制服务 BOOT-INF/lib 比对一致。

## 复跑

在 platform 目录执行。按[迁移说明](../../asset-service/maintenance/README.md)从刚构建的 control-service JAR 提取 BOOT-INF/lib 到空目录，将其路径赋给 $libs。MYSQLD 指向获授权的本机便携程序。演练使用 Git 历史 `7664da56f1246830e239f63b919f144f192426d2` 建立旧格式样本，无需数据库连接参数。

~~~powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp verify
python -m venv asset-service/target/venv
$python = 'asset-service/target/venv/Scripts/python.exe'
& $python -m pip install -r build-support/local-integration/requirements.txt
& $python -B -X utf8 asset-service/maintenance/rehearse.py --mysql $env:MYSQLD --libraries $libs --fresh
& $python -B -X utf8 asset-service/maintenance/rehearse.py --mysql $env:MYSQLD --libraries $libs
Set-Location workbench-ui
npm.cmd ci --prefer-offline --no-audit --no-fund
npm.cmd test
npm.cmd run build
npm.cmd run test:browser -- assets.spec.mjs graph-temperature.spec.mjs
~~~

## 影响和交接

- 资产库追加 V005，服务账号沿用原读写权限。控制服务新增授权接口。旧 v1 选择器仍只消费单流快照。工作台按实例继承修订定位业务点。公共 SDK、运行持有和释放、发布流程、Worker 与既有快照格式均未修改。
- 模板只支持追加、扩展开关和前向升级。未提供删除或破坏性替换。组树和生产关系提供候选清单，运行仍需显式确认集合并冻结。大规模深树性能、跨主机并发与故障切换未测。
- [#55](https://github.com/dengmawei/multimodal-rule-engine/issues/55) 可按[接口说明](README.md)接入实际编辑。现有 Vue 树仍是预演，Excel 沿用逐行提交。新接口的真实 Nginx 联调、混合部署、外部来源、完整 F1 页面证据及负责人验收待联合验证。后续消费方需保留精确快照引用，并按成员和属性差异重新评估规则范围。
