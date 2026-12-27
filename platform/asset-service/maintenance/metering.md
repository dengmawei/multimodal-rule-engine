# 计量范围与生产日历

[Java 服务入口](../src/main/java/io/gewu/platform/asset/MeteringResources.java) 由 `AssetCatalog.management().resources()` 提供，与目录共用数据源、空间锁和一致性读。业务日历、例外和计量关系归资产库管理。维护页面由控制服务 [AssetController](../../control-service/src/main/java/io/gewu/platform/control/api/AssetController.java) 经 `AssetManagement.metering()` 访问，沿用资产库连接和空间委托。见[HTTP 接线与复测](../../control-service/src/test/scenarios/metering-http/README.md)。

## 版本和授权

1. 受信宿主按本次授权构造 `Grant`。空间和有效期取自 `Access`，`ReadScope` 明列可操作的精确资源版本，位置区分实例和组，规则限定到 `GraphRef`，业务点也须授权。写操作须另有 `Access.writable`，各操作权限由宿主按本次动作收窄。不得把授权、原修订、持有者或来源身份当作页面参数。跨空间、撤权和过期统一拒绝，宿主转成工作台 ACCESS_DENIED 时清空位置、查证引用与受限详情。
2. 用 `publish` 提交名称及资源契约 v1 的 `ProductionCalendar` 或 `MeteringScope`。版本由调用方分配，使用规范十进制字符串。相同版本同名同文重试只核对，冲突不覆盖。日历给出实际毫秒边界、时区、日切、完整生产日、整日替换、未排班与独立检修标记。墙钟输入先用 `ProductionCalendar.boundary` 消歧。无例外推导或跨日拆班。范围中点号映射当前业务点，最小覆盖对象按本空间资产实例 ID 核验。目录校验不代替规则发布时的测点绑定冻结。
3. `describe`、`calendar`、`scope` 精确查版。查无日历返回 CALENDAR_VERSION_MISSING，工作台应定位 /calendar/publishedVersion 并提示重选。不存在“最新”回退。新发布、默认变更推进目录编辑计数，持有与释放不改目录。持有者按空间、图及修订、节点、目标位置、责任身份和资源类型隔离。
4. `setDefault` 使用目录当前修订保护写入，空值撤销本级默认。`inherited` 从本级开始沿部件父实例、组成员、组自身测点归属和组树逐层读取，生产关联不参与继承。最近一层必须唯一，未授权层拒绝解析，禁止绕过受限来源。不同位置指向相同版本仍可能存在来源冲突。
5. 工作台 v2 只提交 `Resource(spaceId, resourceId, publishedVersion, origin)`。宿主确认保存基准、图及节点归属后，用 `holdCalendar(grant, use, calendar, original)` 冻结。原修订已有绑定时由宿主传原 `Use`，校验原图、节点、目标、当前授权及未释放记录。相同继承引用保留原实际位置。首次继承或主动改选继承重新解析，必须与所选版本一致。指定来源取自受信图身份。无原记录且不能解析时阻止保存。普通无日历分支不用此接口。
6. `holdScope` 按 `Selection` 校验选点和有效区间。加总目标由宿主独立指定，拒绝总分表同加、覆盖不足或重叠、倍率契约错误和方向单位不一致。分列核对传空目标及 additive=false，不声明可加。持有记录保存选取摘要校验幂等，完整选取、可加性与运行配置由规则版本持有。
7. 保存、发布、运行和重放分别分配稳定 owner，重试使用原身份和原载荷。结果未知时先按原键复核。跨服务命令接纳与发布事务归宿主，未确认的写入不得换号重发。某一责任结束后仅对该 owner 调 `release`。释放先到保留终态，迟到持有被拒绝。释放不清理版本。其它分支、重放及待查证仍有责任时保留各自持有。

## 变更和续段

- `impacts` 列出给定版本可见的活跃持有者。`changes` 对照新旧生产日，返回有变化的前后班次及实际时间、日切或时区变化和检修变化。受限位置不出现在影响清单中，清单不能用来判定全局可删除。
- 主动选择候选后，宿主将所有仍开放分支的视图交给 `conflicts`。非空、缺版或任一侧不可用时禁止切换。旧班次保留原版。宿主负责在共同实际边界交接运行，不得按同名班次拼接。
- `next` 从活跃持有的版本按段读取。首次游标为空，以后传上次完成载入的返回游标。每段最多 900 个完整周期，发布时逐班与原件对照并同事务保存摘要清单。续段验证版本、序号、末端、摘要、下段起点和内容。重复游标返回同段，不重置表计基准。只有整段载入成功才推进宿主游标。
- `at` 是观察时刻，`warnThrough` 是宿主要求覆盖到的绝对毫秒，后者不能早于前者。达到预警界限返回 EXPIRING。到期返回 EXPIRED，仍可读取已覆盖历史。最后一段 last=true，继续越界返回 CALENDAR_EXHAUSTED，仅暂停缺少班表的分支。提示由查询返回，定时巡检与通知由消费端接线。

## 停写迁移与回退

1. 仅在获授权资产库执行。停写并备份，保存原有各表计数、有序导出及版本。V009 后追加 [V010](../src/main/resources/db/migration/V010__metering_resources.sql)，新库顺序执行 V001 至 V010。DDL 独立提交，部分失败时保持停写并从备份恢复。对照原记录，四张新表应为空且为 InnoDB。旧 FixedCalendar 和已发布绑定保持原样，缺失来源、日切或例外不能自动转换。服务账户沿用 SELECT、INSERT、UPDATE。
2. 回退前先停止新接纳，等发布、运行、重放和待查证责任正常结束并确认释放。停写、备份并有序导出全部表。使用有 RENAME 权限的维护账号执行 [archive-metering.sql](archive-metering.sql)。返回 ACTIVE_RESOURCE_HOLDS 时禁止切版。仅在四表全部原子移至 archived_ 前缀且目录数据不变后，才可用 V009 代码试读。旧版没有资源维护或续段能力，回退期间保持停写，不得另建同名空表。
3. 核对原目录及归档原件无改动后执行 [restore-metering.sql](restore-metering.sql)，逐行比对并以新版核验版本、分段、默认值和持有终态。核验失败时保持停写。V010 回退与目录 V004 的旧格式回退相互独立，存在发布资源时后者会被拒绝。
