# 计量与日历工作台 HTTP 对接清单

后续进展见[同候选生产构建与真实代理联验](metering-verification/proxy/README.md)。C80 现已提供下列四条路由，实际接口及权限粒度以[控制服务说明](../../control-service/src/test/scenarios/metering-http/README.md)为准。下方保留接线前约定。

[页面适配器](../src/assets/metering-resources.js) 和 [Chrome 固定响应](../tests/browser/metering.spec.mjs) 的最小联调约定，供 [#146](https://github.com/dengmawei/multimodal-rule-engine/issues/146) 与 [#143](https://github.com/dengmawei/multimodal-rule-engine/issues/143) 共同复测。基于合入版 `888911ac3c5c64b27b13b48f67d3eb2b4fb34644` 的 AssetController、MeteringResources 和维护说明。该版本只有资源 Java 入口，下列 HTTP 扩展待正式接线。

## 路径与授权

沿用 `/api/control/spaces/{space}/assets` 的空间、Bearer、JSON、鉴权及错误处理。工作台先 GET 该地址读取资产目录。以下 **B** 为 `/api/control/spaces/{space}/assets/metering/{kind}/{id}`。位置 kind 取 ASSET 或 GROUP，id 为目录中选定的实例或组标识。资源类型 resourceKind 取 PRODUCTION_CALENDAR 或 METERING_SCOPE。标识按 Identity，目录修订和版本均为规范非负十进制字符串。

| 方法及地址 | 请求 | 成功响应（200，JSON） |
| --- | --- | --- |
| GET B | 无正文 | 下方索引。页面按绑定版本定位，未绑定时展示首项，可手动选版 |
| GET B/{resourceKind}/{resourceId}/{version} | 无正文，旧版也用相同精确地址 | 直接返回 [资源 v1](../../contract-json/src/test/resources/metering-calendar/v1/README.md) 的 calendar 或 scope 正文，不套 data。例 `/api/control/spaces/plant/assets/metering/ASSET/A/PRODUCTION_CALENDAR/line/3` |
| POST B/publish | `{"name":"一线班表","resource":...}`，resource 是完整 v1 正文，含新 ref。按类型调用 publish | `{"directoryRevision":"8"}`。同版同名同文可幂等，不允许覆盖。页面以索引和正文回读为准 |
| POST B/default | `{"expectedRevision":"7","calendar":{"spaceId":"plant","resourceId":"line","publishedVersion":"4","origin":"ASSET_INHERITED"}}`。撤销本级默认时 calendar 为 null，保留 expectedRevision | `{"directoryRevision":"8"}`。按目标和原目录修订调用 setDefault，返回变更后的目录修订 |

页面的“保存”指保存本级默认日历。新版编辑在页内进行，确认发布才写入不可变资源。发布、设默认和更新规则是三件独立操作。无规则写入、持有或切换路由。页面不传 sourceId、原图修订、owner、Grant、开放分支或权限。宿主从当前请求、真实空间及目录确定可见目标和精确版本，读写均重新授权，写权按动作核验。包含关系、覆盖实例及业务点同样核权。默认保存只接受同空间日历及 ASSET_INHERITED，不接受页面指定来源位置。规则指定和继承的原修订校验、实际来源冻结、正式冲突检查由规则宿主在持有与切换时负责。

## 索引示例

```json
{
  "spaceId": "plant",
  "target": {"kind": "ASSET", "id": "A"},
  "directoryRevision": "7",
  "canPublish": true,
  "canSetDefault": true,
  "calendar": {"spaceId":"plant","resourceId":"line","publishedVersion":"3","origin":"ASSET_INHERITED"},
  "sourceLabel": "一线",
  "localDefault": null,
  "resources": [
    {
      "ref": {"spaceId":"plant","kind":"PRODUCTION_CALENDAR","resourceId":"line","version":"3"},
      "name": "一线班表",
      "status": "AVAILABLE",
      "affected": [{"graphId":"energy","graphRevision":"8","nodeId":"shift"}]
    },
    {
      "ref": {"spaceId":"plant","kind":"METERING_SCOPE","resourceId":"workshop","version":"1"},
      "name": "车间用电",
      "status": "AVAILABLE",
      "affected": []
    }
  ]
}
```

- 顶层字段全部必带。calendar 是工作台 v2 四字段引用，origin 为 ASSET_INHERITED 或 RULE_SPECIFIED。sourceLabel 仅为获授权的实际来源展示名。没有默认日历时二者均为 null。localDefault 仅表示本级默认，取 v1 ref 或 null，撤销后仍可能继承上级。
- resources 逐项列出获授权的精确版本，包括绑定、历史和刚发布的版本。ref 不能重复。status 取 NOT_STARTED、AVAILABLE、EXPIRING 或 EXPIRED，由资产侧给出。affected 只投影可见活跃持有的规则、修订和节点；不能据此宣称无全局影响。当前 WorkbenchApi 单次响应上限为 1 MiB，超限拒绝展示，不能静默截断。
- 示例时间和数据来自合成样本。实际状态按宿主观察时刻、预警界限和版本有效期计算。Java v1 资源的毫秒、倍率均传字符串，formatVersion 是数字 1。日历整体校验生产日期和前后交界，检修单列。前端对当前选择与绑定的同一日历作本地差异及三种视图的交接预演。

## 失败和查证

所有非成功响应按 `{"code":"错误码"}`，不回显受限对象、定位、查证引用和正文。客户端按 HTTP 状态和 code 处理。

| 条件 | 返回与页面行为 |
| --- | --- |
| 凭据失效、撤权、跨空间或任一受限来源 | 401 或 403 ACCESS_DENIED。清空弹窗、原定位与受限内容，禁止绕过来源或回退样本 |
| 最近层多个来源 | 409 CALENDAR_SOURCE_AMBIGUOUS。提示核对上级，不自行择一 |
| 明确查版缺失 | 404 CALENDAR_VERSION_MISSING 或 METERING_VERSION_MISSING。日历提示重选 /calendar/publishedVersion，禁止回退最新。错版正文拒绝展示 |
| 同版本异文、目录并发变化 | 409 RESOURCE_VERSION_CONFLICT 或 ASSET_REVISION_CONFLICT。保留拒绝，重读后再编辑 |
| 格式、缺班、重叠、计量包含等违反契约 | 400 或 422，code 使用资源契约错误码。页面预检先定位字段，后端独立拒绝 |
| 超时、断开、5xx、RESULT_UNKNOWN、成功后读回失败或不符 | 保留当前操作，禁用重复写入。只按原 B 重读索引和原 ref 正文。发布核对名称、版本与正文，默认变更核对目录修订推进及 localDefault 的原目标或撤销结果。未核实不显示成功，不换号重发 |

正式联调需核对真实代理路径、配置及授权主体，保存后强制刷新并回读旧版，同名不同空间、受限持有者、同层冲突、同号异文、过期授权和丢响应分别留证。若写后无法证明本次命令归属，仍须由宿主查证；当前页面核实目标状态，不代表运行已切版。
