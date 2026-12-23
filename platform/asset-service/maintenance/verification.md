# 采集与业务资产目录迁移验收记录

[M2 C61 / #61](https://github.com/dengmawei/multimodal-rule-engine/issues/61) · [迁移及回退清单](README.md) · [执行脚本](rehearse.py) · [并发和分页断言](CatalogProbe.java)

2026-12-23 北京时间。开始时任务分支干净，拉取后与 `origin/main` 同为 `7664da56f1246830e239f63b919f144f192426d2`，包含 C37。应用、DDL、迁移工具与副本演练代码为 `0ad6e25afe18f5ff479110c210f93435adbbb837`。本记录所在提交另补空库模式。Windows、Temurin 17.0.19、Maven 3.9.10、Python 3.11.9、MySQL Community Server 8.0.46 / InnoDB、Connector/J 9.7.0。

## 样本与环境边界

使用仓库的 C37 local、hybrid、原 v1 和双来源 v2 合成样本。独立 Python 重算 v2 摘要。用 git archive 取基线资产源码、Mapper，单独编译并置于旧 JVM 类路径首位，旧版在 V001～V003 空库登记和冻结。新建第二库，逐表拷贝并比对六张表全部行后仅在副本执行 V004 和维护。测试账号由临时实例生成，运行账号只授 SELECT、INSERT、UPDATE，维护账号只在副本增授 DELETE。临时数据目录前缀 `asset-catalog-copy-`，库名 `asset_seed_` 和 `asset_copy_` 附随机后缀，最终副本端口 60308，另轮空库端口 55452，均只监听本机回环。每轮退出回收进程和临时目录。未连接已有库、未使用用户数据。

## 复跑

先按[清单](README.md)在 `platform` 构建并解出 `$libs`。本轮使用专项模块、依赖和驱动共九个 JAR，逐一与控制服务 BOOT-INF/lib 对比，内容相同。需要本地历史包含基线 SHA、Git、JDK 17 和 `MYSQLD` 指向授权的 MySQL 8.0 便携程序。以下命令各自新建环境，不接受现有库连接。

```powershell
python -m venv asset-service/target/venv
$python = 'asset-service/target/venv/Scripts/python.exe'
& $python -m pip install -r build-support/local-integration/requirements.txt
& $python -B -X utf8 asset-service/maintenance/rehearse.py --mysql $env:MYSQLD --libraries $libs
& $python -B -X utf8 asset-service/maintenance/rehearse.py --mysql $env:MYSQLD --libraries $libs --fresh
& $python -B -X utf8 build-support/local-integration/multi_role_snapshot.py --mysql $env:MYSQLD
```

## 实测

- 重启中断的首次全量构建未计入。重跑离线 Maven verify 20 个模块成功，Surefire 803、Failsafe 7，失败、错误、跳过均为 0。含 EngineeringGuardsTest 8 项，单表 Mapper 和业务表命名通过。最终专项 verify 的 18 + 15 + 52 + 7 = 92 项全部通过，与全量重叠不累加。
- 底表初始为流修订 3、设备 5、采集点 10、快照 4、持有 2、编辑空间 2。每次正常升级、重试、校验、回退前后，五张原位表逐行全字段差异均为 0。四份快照含 v1 两份和 v2 两份。原始持有一活跃一释放。最后主动释放后两条均为终态，迟到 retain 拒绝，正文和采集行仍无差异。
- 新建库独立验证 V004 后有 14 张 InnoDB 表。新版直接创建与旧版同样的两空间样本，G2 冻结 R9 后 v1 选择器只有一个引用，两代正文共四份。C37 双进程独立探针写读 R1、R3、R4 及持有 R3 成功，R3/R4 摘要与样本一致。探针另有 24 次临时跨库拒绝返回 1142。

| 核对时点和空间 | 模板 | 模板点 | 实例 | 业务点 | 绑定 | 组 | 当前成员 | v1 目录引用 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| plant-a 首升、重试、核验、无编辑回退 | 1 | 2 | 2 | 5 | 4 | 2 | 3 | 1 |
| plant-z 同码隔离，所有阶段 | 1 | 1 | 0 | 0 | 0 | 0 | 0 | 0 |
| plant-a 批量与换绑后、带编辑回退 | 1 | 2 | 103 | 207 | 4 | 2 | 3 | 1 |
| plant-a 旧进程移除一成员、再次升级 | 1 | 2 | 103 | 207 | 4 | 2 | 2 | 1 |
| plant-zz 大目录拒绝回退后复核 | 1 | 32 | 100 | 3202 | 0 | 1 | 1 | 0 |

回退行列的是反向装配并读回的业务数量。成功回退后八张新表在对应空间清零，保留 V004 兼容结构，旧版继续写入成功。未编辑时原正文逐字节一致。编辑后保留新增 101 台实例、P001 修订 6、入口绑定修订 2、G1/G2 修订 5/3，旧 JVM 能读原 G2 快照。旧进程随后调整 G1，重升只少一条当前成员关系。

## 失败路径

- 未激活访问返回 `DIRECTORY_MIGRATION_REQUIRED`。活跃记录改指不存在的 R99、绑定改指另一空间、第二空间目标预占，分别拒绝为 `HOLDER_CONFLICT`、`BINDING_SPACE_CONFLICT`、`TARGET_OCCUPIED`。两个空间均未激活，预占内容原样保留。
- 旧正文追加空格触发 `LEGACY_WRITE_CONFLICT`，第一空间已执行的回退同事务撤销。非空批次中混入被占业务点，整批拒绝，实例数仍为 2。100 + 1 台新增后分页为 100、3，稳定 ID 合计 103 无重复，末页无游标。两个线程同争 P001 修订 5，仅一次返回 6，另一次 `ASSET_REVISION_CONFLICT`。换绑后重用旧快照修订返回 `SNAPSHOT_REVISION_CONFLICT`。
- 大空间写入 100 × 32 个继承点及两个扩展点。成员换序、移出后，修改已移出者不推进原组。反向序列化超过 1 MiB 返回 `ROLLBACK_DIRECTORY_LIMIT`。重查三个空间全为激活状态，逐空间 verify 成功。

本次为真实 MySQL 对合成数据的服务层验证。未验证生产数据、生产规模耗时、在线切换、外部同步、浏览器、代理、后批 HTTP 接口和多层资产编辑。集成前须按清单停写，并将 V004 纳入资产库升级顺序。C41、C42、C64 和 FE03 后续接入时需遵守现有来源、授权及版本边界。
