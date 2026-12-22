# 格物工业数据工作台

## 空间会话与页面定位

工作台在当前连接内按历史页分别记住列表筛选。切换空间、退出或刷新后须重新核对目标。参见[导航契约、三页只读样本与验证记录](../docs/workspace-foundation/README.md)。

工作台提供首页、数据接入、业务资产、算子管理、规则编排和运行监控。隔离调试在规则编排下。无定位参数时进入首页。原有带空间和页面的链接继续直接定位。外观菜单提供混合、全浅、全深主题和标准、紧凑密度。仅在用户更改时写入 `gewu.theme` 和 `gewu.density`。

代理把静态产物、`workbench-runtime.json` 和已有的 `api/` 转发规则挂在同一个目录（根目录或以斜杠结尾的子目录）。例如在 `/factory/` 部署时，浏览器请求 `/factory/api/…`，代理去掉 `/factory` 再转至原服务。插件来源仍由运行配置指定，保持跨来源隔离。定位使用查询参数，不要求代理重写深层路径。

```text
/factory/?space=plant-A&view=graph&graph=thermal&revision=7&node=mean
/factory/?space=plant&view=run&operation=op-1&group=G1&node=associate
```

凭据只在当前页面内存中使用。刷新后重新认证，目标修订和节点须与有权读取的草稿一致。切换空间前请保存草稿、记录待查的原请求 ID。切换或退出会丢弃未保存内容并停止旧页面读取。已发送的写入仍需按原身份查证。当前隔离账户没有服务端令牌注销接口，退出仅结束本页会话。重新聚焦、每 15 秒和单项拒绝时复核空间授权，认证失败、权限变更或无法确认权限时退出。

接入页面从 `src/shell/workspace.js` 调用 `useWorkspace()`。返回值提供 `space`、`access`、`generation`、`client`、`route.value`、`navigate(view, target)`、`signal` 和 `subscribe(start, receive)`。新代次重新挂载业务组件。订阅的 `start` 接收回调并返回退订函数，模块可提前调用 `subscribe` 返回的清理函数。空间失效时自动退订并屏蔽排队事件。各页保留自己的接口、缓存、读序和命令查证。地址字段白名单见 [routes.js](src/shell/routes.js)，请勿传递授权信息、配置正文或样本。

见[工作台框架与会话验证记录](../docs/workspace-shell/README.md)。

## 首页与跨页定位

新空间先核对数据接入、机组和测点绑定，再按权限进入规则编排或只读浏览。首页不会写入业务示例。自动化脚本从根地址登录后，需显式点击业务导航，或指定对应的 `space` 和 `view`。

浏览器在同一来源内按管理前缀、空间和操作者隔离记录。最近访问保留五条不同规则的最后位置，另可收藏五个精确修订和节点。两者仅保存定位标识，不保存凭据、规则名称、配置或观测正文。未启用跨终端同步。禁用存储时仅在当前会话内保留。回首页时对每个不同规则重新鉴权读取，拒读或移除则清除对应记录。当前画布已有另一份未保存草稿时需先处理原稿。服务端修订变化时，有原稿可核对差异，无原稿时只提供明确打开新修订的入口。

运行关注复用监控页同一空间的观测与状态解释。精确链接在操作和机组之外保留规则、运行范围、版本、节点、观测时间和服务端可选的事件 ID。没有事件标识时只定位已提供的实例和节点。过期快照标记当前未知，不根据机组名称推断恢复或停机。详见[首页验证记录](../docs/workbench-home/README.md)。

## 目录同步与一级映射

在「数据接入」核对授权主题、实例、流与解析修订。已有流可先「读取已登记声明」。点击「目录同步」查看本地已登记的采集点，或读取外部目录、导入 UTF-8 CSV 和分页 JSONL。进入同步会清空未提交的采样预览。为待映射点填写唯一采集点 ID，核对整批后确认登记。结果未知时先查证原批次。点击「查看采集目录」可继续选点并进入业务资产绑定。

外部目录依赖宿主提供同源只读入口和逐页授权。目录版本仅在当前空间会话中比较，刷新或重连后需重新核对。详见[文件格式、接口边界、异常恢复与 F1 验证](../docs/acquisition/catalog-sync/README.md)。

## 业务资产与测点绑定

在「业务资产」选择「模板」定义业务点，再到「实例」分配各自的业务点 ID。扩展点只属于选中的实例。若从采集目录进入，请先核对采集点、设备和字段，再选择实例与业务点。确认绑定后可原位返回目录，也可打开完整资产目录。

在「机组」保存完整成员，按模板测点检查缺绑。冻结新快照须指定独立修订，不会切换运行。选择历史快照可对照候选清单。规则编排中的测点输入节点可用「核对成员与补绑」打开原机组，补齐后返回原草稿重查计划。见[操作、权限与联验记录](../docs/asset-workbench/README.md)。

## 从算子到时序规则

1. 使用有规则编辑权限的账户进入「规则编排」。在空间规则中按名称打开，或填写新名称并创建。规则列表按页加载，搜索范围为已加载的规则。
2. 「算子管理」可查看用途与参数、打开随包页面和查看管理记录。「导入算子包」需要上传权限。选择 ZIP 后先上传原包，再提交校验与安装，查到可用后刷新目录。安装等待时请保留原请求 ID。一个包可在目录中使用，并不保证任意配置组合都已获准运行。
3. 在画布左侧点击或拖入算子。选择节点的「配置」，填写参数并应用。解析后拖动输出到下游输入，或依次点击两个端口。字段名参数可从上游选择，列表显示来源、分支、类型和单位。普通标识参数请按用途填写，填入字段名不会自动更改运行语义。
4. 「复用已有规则的参数」从当前空间可读取的有效修订取值。仅替换同一算子类型、摘要、目录代次且规范化配置唯一的节点参数。确认前可查看各节点取值，应用后可撤销。该动作不复制连线、运行状态或权限。
5. 「预览计划」检查数据流。橙色节点需要处理，按下方提示定位。可保存待修复草稿。通过校验并保存后可从该修订进入「调试规则」或「运行此修订」，再按权限提交。进入运行页不会自动启动任务。保存结果未知时先查询原保存。
6. 时间窗口需要上游进度。检查各输入分片的事件时间、水位线及输入结束步骤。调试与正式运行分别授权，运行观察用原操作 ID 查询。

### 正式运行与诊断

首页和「运行监控」共享空间内的运行摘要。按规则、机组、节点或操作 ID 查询，再按首因筛选。打开一行会定位到该运行的只读节点。选择时间线样本或「暂停观察」只停止本页刷新。「返回实时」先重读。关注阈值以秒计，只调整显示顺序，在本次空间会话内有效。失联时以带时间的最后快照为准，当前状态未知。

正式运维只显示当前运行授权的操作，需核对版本、持有代次和影响范围再确认。结果未知时请保留原请求 ID，在原运行查证。查帧和查回执都不会发送业务数据。诊断和运维依赖控制服务的正式运行投影及命令接口，当前为[前端联调约定与样本验证](../docs/run-monitor/README.md)。服务未接入时显示未知，原时间窗口查询和已保存修订的启动入口仍可独立使用。

## 四节点样本和本地恢复

在空白规则中展开「机组 · 驱动端温度」，点击「从资产选点」，选择机组和已冻结的绑定快照。核对两台泵后选择驱动端温度，确认输入、关联、均值、输出四个可用版本，再选择「添加四个节点」。若缺包，先加载更多算子并核对摘要。当前版本只支持两成员、FLOAT64、℃ 和 properties.de。候选与快照不符时需先核对资产。目标 A 为示例，仍须取得独立授权。`plant-a` 另保留固定 R1 样本入口，一旦开始读取资产，失败时不会退回样本。

用户需要图编辑和资产读取权限。在 Nacos 的工作台配置中指定 `gewu.graph-workbench.asset-service-id=control-service`，控制服务须提供资产快照接口。编辑输入时「移除草稿绑定」只去掉当前草稿的快照引用，原边和下游参数保留。重新选点或撤销后等待服务复核。若切换快照，成员关联仍保留原引用，须核对并修正后再保存。详见[真实代理验收](../docs/graph-points/README.md)。

待服务解析出端口后，拖动 reading 到 sample，依次点击 members 和 collection，最后点击 average 和「推荐连接」。聚焦节点标题后，用左右方向键或 Home、End 定位。画布上按 Ctrl/Cmd+Z 撤销，按 Ctrl/Cmd+Shift+Z 重做。修改上游后，可从「定位首个问题」检查端口和字段，修复后重新预览。

本地修改序号和服务器修订独立。编辑时，当前标签页的 sessionStorage 暂存一份图、参数、布局、名称和未决保存身份，按管理路径、空间和操作者隔离。请勿在参数中填写凭据。刷新或断网退出后，以同一账户重新连接，点击「恢复本地草稿」。恢复前会重读原图，服务端基准不一致时可查差异或放弃本地修改，不能直接覆盖。保存结果未知时只查询原保存。成功提交全部编辑、主动退出或切换空间会清除该份暂存。浏览器禁用存储或空间不足时会提示，请保留本页和原请求 ID。

监控页面可复用 [GraphCanvas](src/graph/GraphCanvas.vue)。传入已授权的 `graph`、布局 `positions` 和选中 ID `selected`，监听 `select` 更新选中项。默认只读。挂载后调用 `locate(nodeId)`，找不到节点时返回 false，成功时选中、滚动并聚焦。跨页面继续使用工作台的空间、图 ID、修订、节点 ID 四项定位。

[验证记录与视口对照](../docs/graph-workspace/README.md)

## 自定义算子接入

宿主在有效预览会话内读取原包配置 Schema。使用对象的 properties 声明参数，填写 title、description、单位、default、examples、required、枚举和范围。示例片段如下。

```json
{
  "type": "object",
  "properties": {
    "inputField": {
      "type": "string",
      "title": "待统计测点",
      "description": "选择参与统计的温度字段，单位为摄氏度。",
      "minLength": 1,
      "examples": ["outletTemperature"]
    }
  },
  "required": ["inputField"],
  "additionalProperties": false
}
```

通用参数表覆盖不超过 32 KiB 的配置 Schema、最多 128 个顶层标量和枚举。复杂声明交给原包自定义页面。不能无损编辑的数值保留原文，可在高级设置中处理。页面预览只在内存暂存，宿主编辑表单不替代服务端及 Planner 的准入。表单提供的字段来自上游输出契约，配置说明由算子作者提供。

## 部署与复核

- 同步更新 package-service、workbench-service 和 Vue 产物。管理端 Nginx 的原包 PUT 路径 `/api/t02/spaces/{space}/operations/{operation}/content` 需单独放行相应请求体大小，首批上限 64 MiB。插件入口继续使用隔离来源。
- 规划进程的 SDK、验证器、公共契约和 contract-json 要配套。应用更新后不要把历史规划环境的库路径指向易被覆盖的构建输出。整图解析超时应结合规划日志核对。此次本机通过进程环境覆盖为 75000 毫秒，重启需保留覆盖或在工作台的 Nacos 中按环境配置 `gewu.graph-workbench.planning-budget-millis`。不要扩展单次调用许可或跳过校验。
- 在 platform 下运行 `mvn -pl package-service,workbench-service -am verify`。在 workbench-ui 下依次运行 `npm run build`、`npm test`、`npm run test:browser`。浏览器夹具验证交互和协议，真实安装、授权和运行需在指定环境单独验证。

## 以下为早期工作台验收记录

# Workbench UI — T06/T07 进行中

目前交付的是实际来源策略模块和 V04 浏览器验证，尚未交付 Vue 工作台页面、配置桥接或完整 B2。平台前端方向仍为用户确认的 Vue 3；不把静态浏览器夹具当成产品页面。

## 当前验证

```text
npm ci --ignore-scripts
npm test
npm run build
npm run test:browser
```

使用本机已有 Chrome（Playwright channel=chrome），不自动安装浏览器。2026-11-26 实际环境 Node 24.14.1、npm 11.11.0、Chrome 158.0.8127.88；@playwright/test 1.65.1 及其传递依赖由 package-lock.json 固定。Node 两项及真实 Chrome 一项通过，记录在 `../evidence/t06/35-frame-policy.log`、`37-v04-browser.log`、`browser/v04-facts.json`。

V04 在测试自己创建的两个临时 HTTP 服务上运行，host 为 localhost、plugin 为 127.0.0.1。覆盖：父页面 DOM/内存凭据访问拒绝、host-only HttpOnly 管理 Cookie 不进入插件请求、请求不带 Authorization/Referer、CSP 禁止未声明网络/worker/表单、错误 origin/窗口对象拒绝、停止监听后迟到消息不再接纳。

测试不制造安装/授权/释放记录，不连接生产，不证明 Nginx、完整桥接或生产认证已实现。夹具端口临时分配，测试结束关闭；截图/视频/trace 默认关闭，避免把后续真实凭据录入通用浏览器产物。

## 必须保持的边界

- 管理与插件 origin 不同；首批浏览器宿主还要求 hostname 不同，因为不同端口不能隔离 Cookie。
- 部署端必须使用 host-only 管理 Cookie，不把管理凭据 Cookie 设置到插件所属共同父域。浏览器脚本不能替部署端证明 HttpOnly Cookie 的 Domain 政策。
- 插件 iframe 只准 allow-scripts/allow-same-origin；可信插件共享专用 origin，不宣称插件之间强存储隔离。
- `frame-policy.js` 只做来源前置过滤。T07 必须继续检查消息结构、能力、session/page/node/digest、修订和请求身份；不能直接把任意合来源消息解释为配置。
- 重载/关闭先作废旧监听与桥接，再移除 iframe；真实引用释放仍由工作台持久关闭待办和包服务确认决定。
- 随包页面始终完整自定义，不能用自动生成表单替代；配置暂存在宿主内存，不显示规则保存成功。

## 官方依据（2026-11-26 查询）

- [Vue 快速开始](https://vuejs.org/guide/quick-start.html)：后续 Vue 构建采用其 Vite 路径，尚未将候选依赖写成已集成结论。
- [Playwright 浏览器支持](https://playwright.dev/docs/browsers)：实际使用已安装 Chrome channel，不以依赖安装成功替代浏览器运行结果。
- [iframe 与 sandbox](https://developer.mozilla.org/en-US/docs/Web/HTML/Reference/Elements/iframe)：sandbox/来源限制需结合部署来源与服务端响应策略，本测试不称为不可信代码沙箱。

## Vue 宿主与桥接增量

已接入既有 T05 目录/描述和 T06 工作台会话 API，提供目录、完整 iframe、配置内存暂存及关闭进度。凭据只保存在当前 JavaScript 对象，默认请求不带 Cookie、拒绝重定向；不生成虚假目录数据。当前生产认证、规则图保存和 Planner 均不在此增量中。

开发启动时通过进程环境 `GEWU_WORKBENCH_URL` 指向既有工作台 API，`GEWU_PLUGIN_ORIGIN` 指向独立主机的插件资源入口，再执行 `npm run dev`。插件资源不经管理 origin 代理。部署静态制品须提供不含凭据的 `/workbench-runtime.json`：`{"pluginOrigin":"https://plugins.example.invalid"}`；实际域名由部署配置决定。开发代理不是 Nginx 验收，不自动修改共享环境。

构建版本：Vue 3.5.46、Vite 8.3.8、plugin-vue 6.0.11、vue-tsc 3.3.14、TypeScript 5.9.3。TypeScript 7 候选与 Volar 的实际 peer 范围冲突，已改为 5.9.3，未关闭兼容检查。类型检查针对 JS/Vue 启用 checkJs；并非声称全项目 TypeScript strict 模式。

桥接在来源前置过滤后验证 session/page/node/digest、请求身份、编辑/上下文修订及 JSON 额度。int64/decimal 声明值的字符串保持原样，缺失与 null 不互换，不猜测类型或应用 default。CONFIG_ACCEPTED 仅表示当前页面暂存。重载创建新的会话和页面身份；迟到结果不能覆盖新编辑。关闭失败保留原请求查询/重试，浏览器时钟到期只能限制交互，不能证明服务器引用已释放。

首批桥接额度：64 KiB 消息、10000 值节点、64 层、8 个在途请求；握手/取配置 10 秒、校验调用 15 秒。完成的纯校验响应仅有界缓存 128 个，跨上下文不提供持久幂等承诺；这不是控制面修改操作的幂等实现。没有插件业务回调、状态提交或规则保存能力。

`61-ui-unit.log` 为 21 项协议/接口检查；进一步覆盖 iframe 发送失败仍销毁所有待办后，`70-ui-unit.log` 为 22 项通过，`71-ui-build.log` 为类型与生产构建记录。`63-browser-visual.log` 的两项 Chrome 场景包含实际 Vue 与完整自定义页面，但服务响应是明确的协议夹具，不能替代真实 B2。无敏感值的截图 `../evidence/t06/browser/vue-preview-fixture.png` 已检查。

服务端 Schema 检查已通过工作台接入，按包声明与桥接协商授予 `config.validate`。返回仅证明当前配置在受限 Schema profile 下的校验结果，不代表 Planner、规则保存或业务计算正确。`80-ui-unit.log` 为 23 项单元测试，`81-ui-build.log` 为类型/生产构建；`82-ui-validation-browser.log` 为协议夹具浏览器验证。

`83-full-b2-browser.log` 的 PreviewBrowserIT 使用正式 B1 安装、真实两服务、MySQL/MinIO、生产 dist 与 Chrome，验证 INVALID→VALID、重载保留精确值、关闭两个会话及实际引用释放。脱敏事实保存在 `../evidence/t06/b2-ref-8ea0a10483ac/`。其入口使用测试静态/代理进程，不是 Nginx 验收；生产认证、真实 Nginx 部署仍未验收。
