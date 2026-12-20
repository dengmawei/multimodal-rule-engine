# 工作台框架与会话验证

2026-12-20 · [#30](https://github.com/dengmawei/multimodal-rule-engine/issues/30) · 生产代码 `adda640`（含 [#31](https://github.com/dengmawei/multimodal-rule-engine/issues/31) 公共交互及 [#13](https://github.com/dengmawei/multimodal-rule-engine/issues/13) 采集入口、[#35](https://github.com/dengmawei/multimodal-rule-engine/issues/35) 算子目录与实时均温版本策略）。[脱敏结果及制品摘要](results.json)记录本轮样本和检查数量。

## 范围与结论

| 用例 | 环境与操作身份 | 预期与实测 |
| --- | --- | --- |
| FE01-A 入口与定位 | Chrome 159，Vue 真实页面，模拟账户 operator，子目录 `/factory/` | 经六个入口检查首页、资源管理、规则工作台三种布局。用键盘选中结果节点，再刷新并重新认证，仍定位空间 plant-A、规则 thermal、修订 7、节点 result。不存在的修订拒绝装载，无权对象不呈现节点。从草稿引用清单定位已失配的原节点时，地址和画布均选中 mean，禁止设置参数。 |
| FE01-B 空间与权限 | 独占回环 MySQL 8.0.46、MinIO、Java 17 包服务和工作台服务，双空间只读、单空间只读和编辑账户 | 在两个空间分别持久化同名规则。拦住 A 已返回 200 的目录请求，切换至 B，再释放旧响应，列表只含 B 的规则 ID。单空间跨组织读取和只读建图均为 403。撤销双空间账户对 B 的权限后，B 的授权与规则读取返回 403，浏览器退出，A 仍为 200。 |
| FE01-B 迟到事件 | Node 24.14.1 单测及 Chrome 协议夹具 | 同一订阅处理器在注销后收到排队事件，旧回调无效且仅退订一次。即使网络层忽略取消，迟到读取也不能提交或让新会话退出。当前服务没有通用实时订阅接口，该项验证的是页面清理约定。 |
| FE01-C 主题、密度和焦点 | Chrome 五档视口，模拟的三节点温度流程 | 默认浅色管理区与深色画布，切换到全浅、全深并往返首页和算子管理。关闭外观弹窗恢复焦点，刷新保留偏好。五档均检查搜索、定位、返回、输出端口及保存按钮可见比例至少 95%，中心点未被遮挡，文档无水平溢出。 |
| FE01-D 代理与退出 | 本机独占 Nginx 1.31.10 管理及插件双源，生产打包文件和真实服务 | 带空间、规则、修订和节点直达，首次及刷新后精确读图均为 200。退出后退不会恢复业务内容。两个预览的释放和审计均由数据库复核。另以浏览器夹具检查带活动预览退出时发出关闭请求，移除 iframe，后退并推进 30 秒没有后台读取。 |

撤权测试只改变本轮私有身份文件。包服务在启动时载入权限，测试保留当前页面、工作台服务与代理，暂停浏览器定时器，在原端口重启同一包服务制品。服务就绪后触发窗口聚焦，必须观察到真实授权拒绝。跨空间迟到只延迟原响应，不构造业务结果。凭据、原始身份文件和含授权路径的日志不入库。

**仍待联合复核**　首页仅提供功能入口，业务资产保留未接入提示。截图中的采集数据来自协议夹具。首次多页面实机评审、[#27](https://github.com/dengmawei/multimodal-rule-engine/issues/27) 正式代理的 G1 真实端到端用例和 [#29](https://github.com/dengmawei/multimodal-rule-engine/issues/29) 候选构建复核各自保留，不从上述测试推定通过。

## 浏览器对照

[六入口与主题密度切换录像](browser/navigation.webm) · [首页](browser/entry-1.png) · [数据接入](browser/entry-2.png) · [业务资产](browser/entry-3.png) · [算子管理](browser/entry-4.png) · [规则编排](browser/entry-5.png) · [运行监控](browser/entry-6.png)

| 视口 | 重点 |
| --- | --- |
| [1920×1080](browser/graph-1920.png) | 算子、画布与详情同屏 |
| [1440×900](browser/graph-1440.png) | 基准布局与选中节点 |
| [1366×768](browser/graph-1366.png) | 工具条与端口 |
| [1038×617](browser/graph-1038.png) | 导航折叠，详情下移 |
| [390×844](browser/graph-390.png) | 底部导航，查询返回后选中节点及端口可见 |

[全浅紧凑](browser/light-compact.png) · [全深标准](browser/dark-standard.png) · [混合紧凑](browser/mixed-compact.png)

## 复跑

在 `platform/workbench-ui` 依次执行 `npm ci`、`npm run build`、`npm test`、`npm run test:browser`。录像仅对隔离的 [workspace.spec.mjs](../../workbench-ui/tests/browser/workspace.spec.mjs) 生效，设置 `WORKSPACE_EVIDENCE` 为输出目录并安装 Playwright FFmpeg 即可重新采集。真实身份测试不录像。

真实联调使用全新、独占的 `gewu_it`，按包服务和工作台服务迁移顺序初始化。包服务 V001 已含 holder_id 和 purpose，新库跳过仅供旧库补列的 V002。创建专用 MinIO 桶和前缀，通过仓库外连接文件传入。完成前端构建后，在 `platform` 以本机实际路径替换下列参数运行定向校验。

```powershell
mvn.cmd -q verify `
  "-Dverification.compact-fixture-processes=true" `
  "-Dtest=B1PackageArtifactTest" "-Dsurefire.failIfNoSpecifiedTests=false" `
  "-Dit.test=GraphPlanningApplicationsIT,ArtifactsIT,VerifierArtifactIT" `
  "-Dfailsafe.failIfNoSpecifiedTests=false" "-Dworkbench.sessionBrowser=true" `
  "-Dt09.nginx=$env:NGINX_EXE" "-Dt07.node=$env:NODE_EXE" "-Dt02.connections=$env:CONNECTIONS_FILE"
```

本轮只选取相关测试。无匹配项开关用于多模块中不包含上述测试的模块，须同时核对实际运行数量和 `browser-scope-facts.json` 的完整标志。早期试跑分别在测试包缺失、目标库名不符、桶前缀格式检查处中止。补跑夹具生成，改用本轮独占实例和带末尾斜杠的前缀后重测。原连接目标未执行迁移。手机首次实测返回后端口被裁切，改为渲染完成后定位整张节点卡片，再以相同断言复测。

整合数据接入页面后，前两轮保存测试规则时，包服务解析在不同节点用完图规划时间预算，返回 HTTP 503，未进入浏览器阶段。保留原超时和断言，改用新空间复跑后，8 项制品测试与 7 项定向集成测试全部通过。该结果不覆盖持续高负载下的服务性能。

整合算子目录时，回归发现画布会用旧选中项覆盖清单指定的节点。现由清单生成精确地址，验证旧摘要发生变化时仍定位原节点。授权接口不可用时，工作台停留在连接页，拒绝访问业务目录。浏览器测试分别按清单区域和业务请求路径断言，排除隐藏画布上的同名节点和 Vite 源码请求。
