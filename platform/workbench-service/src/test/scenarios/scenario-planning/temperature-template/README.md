# 实时均温模板换组受控验证

基线为 `b9de557e99fe442456c7381778e763a2178c3308`。本次只补工作台首次发布新模板的页面操作。空白画布的「机组 · 驱动端温度」使用四个精确包，须逐条连线、取得规划许可并实际保存。场景表单 REALTIME 的 PARTIAL 预检图没有这个资格。

## 复现与修复

1. 在空白画布选择四个 1.0.0 包。待每轮端口预览更新后连接 reading → sample、members → collection、average → result。保存原图为 R1，读取 VALID 及计划指纹。未做试算时另存审阅返回 422 TEMPLATE_TRIAL_REQUIRED。
2. 用画布默认的四条报文跑整图隔离试算。两泵 P101、P102 依次等待、25、30、35 ℃，输出绑定 A R7。PointTrials 回调记录本次完成依据，ScenarioService.basis 按图、修订与计划核验。页面核对审阅后另存 DRAFT R0。修复前 Chrome 在 `publish-confirmation` 失败，另存已返回 200，回执缺少「发布为新模板」，目录不会列出草稿。既有验收脚本在此处直接调用发布接口。
3. 已确认的 R0 可单独确认首次发布。受控测试在后端成功后丢弃响应，查原请求取回 ACTIVE R1，只有一次发布 POST。该入口只创建新目录项，不向已有模板追加修订。回执归本次工作台会话，关闭回执前完成发布。没有新增草稿管理目录或跨会话回执恢复。
4. 在场景模板选择 R1 生成独立图。R0 保留四包、三条连线和 15000 ms 有效期，无组、快照、目标、规则版本或运行许可。PARTIAL 诊断定位 input、associate、output。G2 缺 P103 时不提供选点按钮。测试目录恢复后重选 G2（P102、P103）及 B R8、规则版本 V4。新图 R1 独立保存 VALID，整图试算用 D3 替代 D1，第一条仍等待，随后输出 25、30、35 ℃。两图计划指纹和报告分开。
5. 改第二图标题期间不能另存，保存 VALID R2 后原 R1 审阅返回 GRAPH_REVISION_CONFLICT，R2 返回 TEMPLATE_TRIAL_REQUIRED。原图仍为 R1，图、原计划和报告保持不变。撤回 A 写权保留 B 后，原图试算拒绝 TARGET_SCOPE_DENIED，不能覆盖旧报告。撤销调试授权后审阅拒绝 403。

## 定向复跑

从 platform 目录使用 Java 17 和仓内设置。示例采用已预热缓存，机器路径请按实际情况指定。前端要求仓内锁定版本的依赖已安装、Node 24.12+ 及 Chrome 可用。

```powershell
$settings = (Resolve-Path build-support/maven-central.settings.xml -ErrorAction Stop).Path
$cache = (Resolve-Path D:/repo -ErrorAction Stop).Path
$offline = @('-B','-ntp','-o','-gs',$settings,'-s',$settings,"-Dmaven.repo.local=$cache",'-Dsurefire.failIfNoSpecifiedTests=false')
mvn.cmd @offline -pl operator-examples/group-temperature -am '-Dtest=PackageArchivesTest' test
mvn.cmd @offline -pl workbench-service -am '-Dtest=TemperatureTemplateIT,ScenarioServiceTest,PointTrialsTest' test
Set-Location workbench-ui
node --test tests/unit/scenario.test.mjs tests/unit/graph-temperature.test.mjs tests/unit/trial-report.test.mjs
```

本次发行包生成测试 1 项、工作台均温和模板测试 13 项、前端 22 项均通过，无跳过。另在已有窗口发行包的本工位把 `WindowFormTrialIT#approvedArchiveAndScopedGrant` 追加到工作台测试筛选列表，共 14 项通过。负向用例覆盖错空间、错模板、错请求、错修订和草稿回执与发布回执混淆。第二图只变更标题也需重算，精确包未开放其他有效期。

## 验证边界

- TemperatureTemplateIT 启动本地 Vite 和无头 Chrome。页面请求由 Playwright 经进程管道送至 MockMvc，调用真实工作台控制器、规划、保存协调器、试算和模板服务。没有手工填图、构造试算报告或固定校验结果。样本目录、资产读取、权限、事务和 Mapper 行为受控替身，包引用保存在内存。发行 ZIP 对照 UI 目录摘要，固定端口取自包定义，SDK 子进程实际发现、解析。首次尝试套用动态端口夹具被 PORT_DISCOVERY_REQUIRED 拒绝，过早连续接线也被旧预览保护拦截，复跑按固定契约逐轮核对。
- 未验证真实数据库并发或重启、Nacos、网关代理、正式包服务及资产服务、运行实例、交付与业务接收。状态隔离结论仅覆盖两图修订、试算与模板依据。未启动 C104，双模式十格与真实业务接收仍待联验，未冻结或签收。
