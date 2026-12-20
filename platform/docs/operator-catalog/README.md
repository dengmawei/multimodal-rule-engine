# 算子目录与包版本验收

[前端议题 #35](https://github.com/dengmawei/multimodal-rule-engine/issues/35) · 2026-12-20 · 工作台实现 [c68035b](https://github.com/dengmawei/multimodal-rule-engine/commit/c68035bd56bb556c0cc77fed72349d7ab333d50b)

**目录交互、精确版本选择和引用定位已通过前端回归。** 已独立核对五份包材料和包服务导出的四组计划与运行引用。真实服务联验仍由 [#15 C10](https://github.com/dengmawei/multimodal-rule-engine/issues/15) 和 [#16 C11](https://github.com/dengmawei/multimodal-rule-engine/issues/16) 跟踪。FE06-D 与 [FE07-A](https://github.com/dengmawei/multimodal-rule-engine/issues/36) 还需共用一次真实选包进入草稿的证据。

## 复测记录

在 Windows、Node 24.14.1、npm 11.11.0、Playwright 1.65.1、Chrome 159.0.8154.112 下，从 `platform/workbench-ui` 执行。基线含 `1adc9fb` 的公共列表与表单。浏览器使用本机 Vite 加载 Vue 源码，空间 `plant-a` 和角色均为 HTTP 协议样本。未使用生产账户或写入业务库。

| 命令 | 实测 |
| --- | --- |
| `npm run build` | vue-tsc、Vite 8.3.8 通过，58 个模块，入口 `index-CHjG-nUH.js` |
| `npm test` | 75 项通过，0 失败，0 跳过。含[版本和回执断言](../../workbench-ui/tests/unit/package-reference.test.mjs) |
| `npm run test:browser` | 39 项通过，0 重试。含 [12 项目录用例](../../workbench-ui/tests/browser/package-catalog.spec.mjs)，本轮目录用例经 Nginx 1.31.10 双来源回环代理执行 |

| 范围与操作身份 | 预期 | 实测与证据 |
| --- | --- | --- |
| FE06-A · editor | 输入、关联、均值、输出展示用途、适用条件、端口、版本与示例。预览修改不写规则 | [五份包的对照](package-guides.png)逐个比对了 ZIP 投影与[独立规划连线](../../workbench-service/src/test/resources/group-temperature-plan/v1/plan.json)。另用可编辑参数样本拒绝重复键，示例改值后原节点 JSON 未变。样本参数范围不代表真实包授权 |
| FE06-B · reader、未取得权限、manager | 审核前、验证未通过或已限制时不能新增。管理动作必须授权，拒绝不能提示成功 | 三种状态均不可选，未建立预览。前两种身份没有修改按钮，manager 收到 403 时保留拒绝码。另测上架、推荐、限制按原代次提交。回执失配只允许显式重试原请求。[上传与安装回归](../../workbench-ui/tests/browser/workbench.spec.mjs)按原请求确认结果 |
| FE06-C · editor | 推荐变更不改旧节点，带入后限制旧版应阻止确认 | 旧版确认被拒绝，仍保留 4 个节点。重新选择 1.0.1 后仅新增 1 个节点，送往计划预览的前 4 个节点与原样本逐项相等。[摘要失配对照](version-drift.png)保留原版、摘要和代次 |
| FE06-D · editor | 引用清单与画布共用有效端口，失配定位原节点，隔离页面不获得管理身份 | 按节点 ID 返回并聚焦同一节点。摘要错误未自动换包，清单身份错误未建会话。跨来源 iframe 无法读取宿主文档，插件上游未收到管理 Authorization、Cookie 或 Referer。插件入口访问管理 API 得到 HTTP 404 |

五档视口均检查搜索、精确包展开、同一节点返回、端口一致性和整页无横向溢出。手机额外断言返回后焦点回到目录搜索框。

[1920×1080](declaration-1920.png) · [1440×900](declaration-1440.png) · [1366×768](declaration-1366.png) · [1024×768](declaration-1024.png) · [390×844](declaration-390.png)

## 与包服务和画布的交接

- 目录使用包服务的 `state`、`selection` 与当前空间操作权限。旧包无版本策略时沿用安装状态。受管包只允许 `AVAILABLE` 且已上架或推荐的版本新增。确认前复查原页、安装身份、包标识、类型、版本、摘要、代次和清单，服务端继续裁决写入。版本动作使用 `LIST`、`RECOMMEND`、`RESTRICT`，不递增安装代次，回执核对主体、请求、摘要、类型、代次、验证尝试、动作及原因。
- 草稿协议只保存类型、摘要、目录代次和配置。目录交给画布的是选定包和配置快照，由画布确认后写入。旧引用未能匹配时只显示有证据的字段。已知版本在本次草稿会话中保留。清单里的端口来自当前节点分析，静态说明不能授权连线。
- 现有描述接口不返回原包的 `definition.json`。用 [生成器](../../workbench-ui/scripts/package-guide.py) 读取 #15 版本 `0d36fe4` 构建的 ZIP，核对配套摘要，提取固定端口并结合规划样例整理说明。页面在服务端目录和描述核对后才展示[按摘要索引的说明](../../workbench-ui/src/catalog/group-temperature-guide.json)。示例中的资源修订仅供演示，实际配置仍需绑定当前空间并通过验证。不同摘要不会继承旧说明。新包如已在清单中提供 `description` 和可选字符串注释 `gewu:applicability`、`gewu:ports`、`gewu:example`，优先读取随包声明，后两项分别为端口数组和配置对象的 JSON 文本。
- [脱敏复核](references.json)读取 #15 联调导出，独立核对 5 个版本的摘要、类型、验证尝试和操作顺序。4 个原版的 PLAN、RUN 引用在读取时均为 ACTIVE、目录代次 2，测试结束后已释放。推荐从集合均值 1.0.0 切至 1.0.1，随后限制 1.0.0。核对使用的服务记录与浏览器构造的代次、摘要分开保存。

复核时在 UI 目录执行下列命令，参数分别为 #15 的构建包目录和引用导出文件。

```powershell
python -X utf8 scripts/package-guide.py ../operator-examples/group-temperature/target/packages
node tests/acceptance/package-references.mjs ../docs/group-temperature-versions/references.json
```

浏览器测试默认在回环端口独立运行。复验双来源时，测试进程的 `CATALOG_FIXTURE_PORT` 指定本机样本上游，`CATALOG_MANAGEMENT_PORT` 指向 localhost 管理入口，`CATALOG_PLUGIN_PORT` 指向 127.0.0.1 插件入口。管理入口拒绝插件路径，插件入口只转发 `/plugin/t06/`，清除授权和 Cookie 并保留原 Host。临时 Nginx 已退出。

**待联调边界**　本轮没有同时运行已接入版本管理的包服务、真实 Worker 与 FE07 画布。复核已有记录和经代理的页面样本不能代替管理接口的真实权限拒绝、宿主专项验证或真实草稿持久化签收。
