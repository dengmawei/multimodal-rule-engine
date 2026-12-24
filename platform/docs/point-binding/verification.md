# 虚拟点事务与并发核对

2026-12-24 北京时间。[C48 #85](https://github.com/dengmawei/multimodal-rule-engine/issues/85)，主线基线 `4f7aff9048eee2dbdda329738771e97b03057fe4`，代码、探针和样本提交 `bf3ed8663b17f2ec184bd339bc30baed31f9ee89`。Windows、Java 17.0.19、Maven 3.9.10、Python 3.11、MySQL Community 8.0.46 / InnoDB。

## 证据与差异

- 本地离线全量 Maven verify 完成 23 个模块，911 项测试，失败、错误、跳过均为 0。含资产模块 21 项、控制模块 159 项、工程检查 8 项。控制服务包内资产 JAR 与同轮资产模块 JAR 的 SHA-256 均为 `dea66c71fbde5f312ba57c08a0568f38c7aa79b3fc3bb02d6d723baaef379b3c`。
- [MockMvc 测试](../../control-service/src/test/java/io/gewu/platform/control/api/AssetModelControllerTest.java)使用模拟授权和模拟资产服务。[样本](../../control-service/src/test/resources/point-binding/preflight.json)只调用 preview，混入发布决定返回 400，只读身份预检返回 403。样本的空问题清单是桩返回值。
- 独立真实 MySQL 演练只使用回环临时实例和合成数据。主线原制品在 65070 端口复现同实例下另一 ID 可抢占已预留的 dp 点码，新增拒绝断言失败。两轮调试在 JDBC 建连中断，不计通过。仅在临时实例将握手等待改为 60 秒，并限制短生命周期 JVM 编译开销，保留 TLS 和业务断言。专项编译在 64700 端口通过。下表以最终控制服务制品在 56320 端口的独立复跑为准，8 个迁移，22 张 InnoDB 表。业务账号仅 SELECT、INSERT、UPDATE，故障触发器由隔离脚本创建并移除。

| 路径 | 操作与实测结果 |
| --- | --- |
| F3 试算 | 目录 R12 同时预检 P001.spare 和 P002.dp。前者仍 UNBOUND，后者 POINT_NOT_FOUND，无请求记录，目录修订不变。预留后仍无写权 |
| F3 事务失败 | 在点追加后令绑定状态更新抛出 INJECTED_BINDING_FAILURE。目录、实例、机组、业务点、来源、观测六张表回读与预留时逐行相同。原请求仍 RESERVED，无孤立点 |
| F3 未知与终态 | 新 JVM 按原请求查证并提交，混合计划只新增一个点。再启 JVM 仅读查证，两个目标均 BOUND。反向中止被拒，六表不变。中止先到、中止后迟到预留均只回 RELEASED，异文不能释放 |
| F3 并发及影响范围 | 两线程同抢 P064.dp，一个 RESERVED，另一个 STALE_DIRECTORY。新修订再抢同点拒绝。不同 ID 同码、跨实例同 ID、批量建档、撤销扩展许可的升级、预留期间输入换绑均被拒。独立预留不阻止原请求提交。P064.inlet 上直报与规则同时竞争，本轮直报胜出，规则未留下请求。另测预留先到时直报被拒 |
| F4 来源与历史 | 旧请求和无发布持有者的直报入口均不能写虚拟点观测。同窗口重放不重复累计，常驻、首次、恢复为 5、1、5，恢复补读 3 个位置，旧代次拒绝，过期原因回指 P061.inlet。仅含预留或绑定且无新版模板和关系时，物理清理旧目录的回退均被 MODEL_MIGRATION_REQUIRED 阻断。两代快照、持有行和采集记录逐行一致 |

## 复跑与后续

从 `platform` 执行 `mvn.cmd -o -B -ntp verify`，按[维护清单](../../asset-service/maintenance/README.md)设置 UTF-8 并从同次构建的控制服务 JAR 提取 `$libs`，按[演练说明](../../asset-service/maintenance/verification.md#复跑)准备虚拟环境及本机 MySQL 程序。执行以下命令，退出码应为 0。

```powershell
& asset-service/target/venv/Scripts/python.exe -B -X utf8 asset-service/maintenance/rehearse.py --mysql $env:MYSQLD --libraries $libs --fresh
```

核对[混合提交与重启](../../asset-service/maintenance/PointCommitProbe.java)、[竞争和观测](../../asset-service/maintenance/AssetModelProbe.java)及[逐表比对](../../asset-service/maintenance/rehearse.py)。回执未知通过丢弃上次进程结果、下一进程查原命令来模拟。未做真实网络丢包、存量库升级、生产部署、浏览器和代理联调。此次没有新增 DDL。既有[画布证据](../point-impact/README.md)不计入本轮实测。

按[接口说明](README.md)交接 C70 从已核权冻结图恢复原发布并查证决定，C51 核验写权、运行门与正式事件，FE09、FE10、FE11 联调预检、影响路径及未决状态。通用发布宿主、Worker 事件通道和页面联合验收不在此次资产侧演练内。
