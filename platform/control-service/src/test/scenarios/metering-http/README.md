# 计量与日历维护的同源接口复测

原资产交付 `88ef23ab1486cd41017b3721cff2ef10e7b77a11` 随 #193 合入。原分支从干净工作树快进到基线 `888911ac3c5c64b27b13b48f67d3eb2b4fb34644`。本轮后端 `b8f7e9c009dc0de4e64a0fd046faeff636669d12` 对照 FE18 `be1cfd7e447013acc717cafa1437c7e92581f5c3` 中的 `platform/workbench-ui/docs/metering-http.md` 与 `src/assets/metering-resources.js`。本轮未合并页面或改动代理。共同候选与集成提交由协调端记录。

## 接线

工作台先读取资产目录。设 B 为 `/api/control/spaces/{space}/assets/metering/{kind}/{id}`。位置分别取实例 ASSET、组 GROUP。提交 JSON，按原目录方式传 Bearer。所有版本和目录修订都是规范十进制字符串。

| 路径 | 请求及成功结果 |
| --- | --- |
| GET B | 返回目标、目录修订、两个写能力、实际来源展示名、继承结果、本级默认、精确版本清单和受权影响。没有绑定时 calendar 与 sourceLabel 均为 null。 |
| GET B/{resourceKind}/{resourceId}/{version} | 原样式的 v1 JSON 对象。类型为 PRODUCTION_CALENDAR 或 METERING_SCOPE，缺版不得替换为最新版本。 |
| POST B/publish | 只收 name、resource。资源按 v1 解码，版本一经发布不可覆盖。返回 directoryRevision。 |
| POST B/default | 只收 expectedRevision、calendar。后者为同空间四字段引用 spaceId、resourceId、publishedVersion、origin，来源只允许 ASSET_INHERITED。传 null 撤销本级。返回 directoryRevision。 |

- [AssetController](../../../main/java/io/gewu/platform/control/api/AssetController.java) 沿用控制服务配置和资产库连接。资产库迁移至 V010，本轮不加表。配置 `gewu.assets.enabled=true`、`gewu.assets.space-id` 和既有运行委托。`gewu.assets.metering-expiry-warning` 默认 P7D，取非负 ISO 8601 时长，见 [Nacos 模板](../../../../../config-examples/nacos/control-service.properties.example)。请求沿用 512 KiB 上限，响应超过 1 MiB 整体拒绝。代理须保留用户凭据，移除外来服务凭据，禁止自动重发。
- 控制端每次向包服务 `/internal/package-runs/spaces/{space}/authorizations/assets` 委托，验证返回空间、服务身份和有效期。用户在同租户组织空间需 READ、ASSET_READ，写另需 ASSET_WRITE，受托控制主体需 DELEGATE 和 RUN_CONTROL。资产事务内再次检查有效性。未授权响应只有 code，不回显位置、持有者或查证引用。
- 现有资产委托粒度为整个空间。位置须实际存在，计量点和覆盖实例按该空间查库，来源由目录解析，组用组标识展示。空间维护者仅见本空间未释放持有的图、修订和节点，按版本去重，只读主体不显示关联。现有委托不下发逐图或逐位置授权，空清单不能用于推断全局无影响。
- 不接收页面传来的 Grant、sourceId、图修订、owner 或能力位。规则指定、原修订来源冻结、切换和释放仍属规则宿主，见[资产维护说明](../../../../../asset-service/maintenance/metering.md)。发布成功不会切换旧绑定。

## 复跑

2026-12-27 本地 Windows、Java 17.0.19、Maven 3.9.10、Python 3.11.9、MySQL 8.0.46/InnoDB、Nginx 1.31.10。从 `platform` 运行，预先将 MYSQLD、NGINX 指向本机二进制文件。Python 依赖使用[仓库固定版本](../../../../../build-support/local-integration/requirements.txt)，Maven 本地缓存已就绪。

```powershell
$env:MAVEN_OPTS='-XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp -pl control-service,package-service -am verify
$env:PYTHONUTF8='1'
$env:PYTHONDONTWRITEBYTECODE='1'
python -m pip install -r build-support/local-integration/requirements.txt --target asset-service/target/pydeps
$env:PYTHONPATH=(Resolve-Path asset-service/target/pydeps)
python control-service/src/test/scenarios/metering-http/verify.py --mysql $env:MYSQLD --nginx $env:NGINX
```

[脚本](verify.py) 创建独占回环 MySQL、空库和临时随机凭据，按仓库迁移脚本建库，启动真实包服务与控制服务 JAR，由本地 Nginx 代理 `/api/`。使用隔离测试身份和固定回环 OpenFeign 地址。测试通过正式目录接口创建模板、实例 A/B/C、组 lineA 和 peer。使用 [v1 样本](../../../../../contract-json/src/test/resources/metering-calendar/v1/) calendar-v3、calendar-v4、scope，将空间替换为临时委托空间。持有投影用资产库内专设的四行测试记录。脚本结束关闭本轮进程并删除临时目录。

## 验证记录

- 首轮 Maven 包服务 217 项、plugin-verifier 31 项通过，在控制模块的两项 AcquisitionConfigurationTest 装配失败。最小上下文不支持隐式 Duration 转换，改为显式解析后，`-pl control-service -am verify` 八模块 390 项通过，无跳过。MeteringHttpTest 四项另覆盖重复键和权限注入、非规范版本、503 RESULT_UNKNOWN 不重试、错误脱敏与响应上限。
- 另跑 [资产迁移回退探针](../../../../../asset-service/maintenance/rehearse_metering.py)，使用含本轮 asset-service JAR 及运行依赖的目录执行 `python asset-service/maintenance/rehearse_metering.py --mysql $env:MYSQLD --libraries asset-service/target/probe-libs`。旧库基线 `04bd3a4`，实际跨 JVM 续段 900 + 195，共 1095 班。活跃持有阻止回退，损坏段拒绝，释放后归档版本、段、默认及持有分别 4、4、4、7 行，旧目录可读，恢复比对通过。

### 正式路径与隔离数据库

[输出摘录](results.txt) 来自本机隔离环境。MySQL 拒绝跨库读写共 24 次，错误号均为 1142。Nginx 记录 35 次 GET 和 31 次 POST，包含建档与负例。代理请求方法逐条匹配，所有上下游状态一致。

| 核验项 | 预期 | 实测 |
| --- | --- | --- |
| 当前授权 | 缺失、过期拒绝。跨租户即使有同名权限也不得访问 | 401、403 ACCESS_DENIED，错误体仅 code。只读不能发布或设默认。保留原控制服务与令牌，重启本轮包服务加载撤权配置，原写用户四路全部 403，只读用户仍读到原索引 |
| 资源所有权 | 不接受跨空间引用、伪造来源、目录外点和对象 | 异空间返回 403。伪造 sourceId、RULE_SPECIFIED 返回 400，未推进修订。对象、点、计量环分别拒绝 UNKNOWN_COVERAGE_OBJECT、UNKNOWN_METER、METER_INCLUSION_CYCLE |
| 发布及精确查版 | 同版同名同文不增修订，异文或异名拒绝，旧版不漂移 | line/3 同文重发修订不变，异文或异名 409 RESOURCE_VERSION_CONFLICT。缺班 400 CALENDAR_GAP。line/4 和 workshop/1 发布前查版均 404，缺版绑定 404。发布后两版日历及计量范围与原样本逐字段相等，含 13/11 小时调班 |
| 本级默认和继承 | 最近来源唯一，撤销恢复上级，冲突拒绝 | 组 lineA 默认 3，实例 A 本级 4，撤销后 localDefault 为空且恢复 3。peer 同层设默认后 409 CALENDAR_SOURCE_AMBIGUOUS。过期目录修订 409 ASSET_REVISION_CONFLICT |
| 未知写入结果 | 保留原目标，只做只读查证 | 收到响应头后放弃正文。发布一次后仅 GET 索引及原 4、3 版正文。绑定和撤销各一次后仅 GET 索引，核对修订推进、来源及本级状态 |
| 影响与到期 | 当前空间活跃关联去重，已释放及其他空间不显示 | 两位持有者投影为 energy/8/shift 一条，只读用户影响为空。三个历史版本均 EXPIRED，仍可精确读取 |

## FE18 临时启动

用同一候选的已构建 JAR 和上面的 Python 环境，在前台执行以下命令。默认自动验证模式会退出，手工联验需额外指定 `--serve`。

```powershell
python -u control-service/src/test/scenarios/metering-http/verify.py --mysql $env:MYSQLD --nginx $env:NGINX --serve
```

1. 等待 READY。它给出本轮回环 Nginx 地址和临时 `workbench.json` 路径。文件内含 origin、spaceId 和短期 tokens，assets 可写、viewer 只读、denied 无资产权限。仅交给本机联验进程，不入库、不打印、不放入静态站点。有效期一小时。临时目录另有已替换空间的 calendar-v4.json、scope.json。
2. 在页面的独立回环 Nginx 配置中沿用现有静态站点和独立插件来源，将已有控制代理指向 READY 地址。以下片段以页面根路径为例，实际将 PORT 换成本轮端口。保留整个请求路径，代理不附加服务凭据，不要用仅含 /api/workbench 等路由的开发代理替代。该临时服务只覆盖控制端资产路径，其他宿主仍按联验环境配置。

```nginx
location /api/control/ {
    proxy_pass http://127.0.0.1:PORT;
    proxy_set_header X-Gewu-Service-Authorization "";
    proxy_next_upstream off;
}
```

3. 用该空间打开实例 A，初始继承组 lineA 的 line/3，实例无本级默认。可发布 4、绑定、撤销并回读 3。需要撤权时在启动终端输入 `revoke`，等到 REVOKED 再用原令牌回读。回车结束，临时目录随进程清理。手工模式不执行完整自动验收。

本轮用第二个独立回环 Nginx 按上述配置完成启动烟测。实读目录三台实例、继承第 3 版、只读能力和无权拒绝。撤权后原用户 403、只读仍可读，退出后临时凭据文件已清除。

## 待共同候选联验

由 FE18 在同一候选接上真实页面和部署代理，核对授权身份、发布和撤销后的强刷、旧版切换、撤权清屏、冲突重读及丢失响应后禁止重复写。本机未覆盖浏览器、生产身份、Nacos 发现、真实运行持有或运行切版。放弃响应正文仅模拟客户端无法采信写入回执，未注入网络断流或数据库提交中断。读回能证明当前状态，不能证明命令归属，仍有疑问时保留待查证。
