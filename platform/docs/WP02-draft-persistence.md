# WP02 草稿持久责任：首增量

日期：2026-11-27。本文记录实际内部模块和接续约束，不宣布完整 WP02 已完成。

## 1. 实现范围

工作台服务新增 `graph/domain` 与 `graph/persistence`，复用公共 Identity、Revision、PackageDigest 和既有 MyBatis/事务依赖。此增量实现新建空草稿、保存已准备快照、CAS、不可变保存收据、按修订读取及最小事务审计。

没有开放 HTTP 图保存入口、前端保存按钮或 Spring 自动装配。原因是 GRAPH 包引用、节点规范化与规划绑定尚未接入，不能直接把用户 JSON 包装为已准备内容后持久化。这是后续必须完成的集成工作，不是将它们移出 WP02。

## 2. 身份与数据归属

`GraphActor` 是身份适配器产生的内部投影，不是浏览器 DTO。它带 tenantId、orgId、spaceId、actorId、serviceActor、有效期和写权限。内部存储检查有效期；创建/保存/重复写入还检查写权限。

读取当前图和历史快照按 tenant/org/space 限定，组织成员不因不是创建者而被排除。查询写操作收据额外绑定 actor 和 service holder，不能通过另一个账户查询原用户的请求收据。上游适配仍必须检查真实空间成员资格及读权限；本模块不取代认证系统。

## 3. 内部接口

| 接口 | 成功含义 | 失败与未知 |
|---|---|---|
| create(actor, requestId, title) | 服务端生成 graphId、初始 revision=0、空图 PARTIAL、CREATED 收据和审计同事务 | 同请求不同 title 冲突；审计失败全部回滚 |
| save(actor, graphId, saveId, expectedRevision, prepared) | SAVED 时新增不可变快照并推进修订；CONFLICT 时只持久化冲突裁决 | 不返回假成功；数据库异常不能当作确定未提交 |
| query(actor, action, requestId) | 返回原 CREATED/SAVED/CONFLICT 收据 | 未找到不证明并发原请求永不会提交；应继续按原身份查询 |
| get(actor, graphId) | 当前草稿及固定修订 | 跨空间/组织统一 GRAPH_NOT_FOUND |
| snapshot(actor, graphId, revision) | 该不可变修订的准备内容 | 不存在明确拒绝，不回退到当前快照 |

修订为公共十进制字符串，最大 128 位；不经 double/long。128 位上限溢出拒绝并回滚。请求指纹包含 action、graphId、expectedRevision 和完整快照；快照摘要包含标题、图、布局、分析内容与状态，**不是语义图或计划指纹**。后续 Planner 需要独立的语义指纹，不能复用此摘要把布局变化当执行语义变化。

`PreparedGraphSnapshot` 是固定的内部准备结果；构造器只检查必要字段、状态取值和 UTF-8 总量上界（当前 1 MiB 存储 profile），不验证业务节点或配置。图/布局/分析用文本保留原表示，不由 MySQL JSON 重排。数据库 JSON_VALID 仅兜底语法，不等于契约校验。

## 4. 事务与持久记录

| 表 | 责任 |
|---|---|
| rule_graph | 图空间归属与当前修订指针 |
| rule_graph_snapshot | graphId＋revision 的不可变准备内容 |
| rule_graph_write | 空间＋账户＋动作＋请求唯一；请求指纹与固定收据 |
| rule_graph_audit | 每个已裁决操作的最小审计事实 |

锁顺序：请求行 → 图及当前快照 → 新快照/修订 → 收据/审计。审计或任一写入不满足预期行数，事务回滚。CAS 冲突也写收据和审计，原请求重试返回原冲突时修订，不根据后来版本重新裁决。

PENDING 仅存在于本地未提交事务；此增量没有对外承诺“持久接纳后异步准备”。如果查询发现意外持久 PENDING，明确返回 GRAPH_WRITE_UNFINISHED，不冒领继续执行。跨服务包准备的持久操作需要下一增量接入，不能将此事务内 PENDING 当作已具备跨服务协调器。

迁移为 `workbench-service/src/main/resources/db/migration/V002__rule_graph_drafts.sql`。仅工作台写这些表；不跨服务共享写表。沿既有受限数据库权限不建立外键，关联关系由同事务、父行锁及唯一键维护，禁止应用绕过 Repository 直接插入快照。

## 5. 下一增量必须接上的责任

1. 固定草稿请求及精确包集合，持久记录引用准备责任。
2. 包服务在材料/目录权威锁和 generation 检查下接纳真正 GRAPH 用途；禁用/移除不能与新增绑定发生无围栏竞争。
3. 工作台得到可核验的引用结果后才提交带节点的草稿；CAS 失败等终态保留待释放责任，未知结果先查原责任再释放。
4. 历史快照需要的包用途不能随当前页面关闭而释放；后续运行引用也不能被更新草稿删除。
5. 规范化与两步端口解析、失效边保留、计划与诊断绑定完成后开放完整保存 API/页面，不以样本通过替代校验。

## 6. 验证边界

实际日志位于 `platform/evidence/wp02/`。01 为类型未实现时的编译失败；02 为迁移 REFERENCES 权限不足（业务未执行）；03 为真实数据库就绪但持久行为未实现的反例；04 的 6 项真实事务和 3 项领域契约通过。扩展回归终态在实施记录中追加。

本增量的 Repository 重建测试证明新连接可以查询原持久结果，不冒充实际服务进程故障。没有生成虚假的包、GRAPH 引用或 Planner 结果。现有测试身份仍不代表生产认证完成。

最终 05 全量 verify（12:45:21）包含 8 项真实图事务及 3 项新领域契约，八模块成功；逐类汇总、真实 XML 与操作事实归档为 `06-test-summary.json`、`06-graph-draft-tests.xml`、`06-graph-draft-facts.json`。本次没有重跑 WP01 的全部外部环境和浏览器矩阵，不混用其旧证据作为 WP02 通过证明。

独立审查保留一项非阻断边界：等待请求锁后幂等收据返回前未再次检查身份到期；接入 HTTP/身份适配时需统一有效期策略。目前无公开入口，且不会导致重复写入。不得据此宣布生产身份或完整 WP02 已验收。
