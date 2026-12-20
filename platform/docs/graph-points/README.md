# 机组驱动端选点与字段联动

[议题 #16](https://github.com/dengmawei/multimodal-rule-engine/issues/16) · C11 · [操作录像](canvas.webm) · [六次预览的图、端口、字段和诊断](diagnostics.json)

Windows、Chrome 159、Nginx、Java 17、Nacos、独占 MySQL 8.0.46、Kafka 和 MinIO。工作台实现 `8d0a86a`。新建隔离空间，实际登记 D1、D2 的采集点，冻结 G1 快照 R1。成员 P101、P102 分别绑定 cp1de、cp2de。测试用户 editor 具有图编辑与资产只读权限。四份 1.0.0 ZIP 逐一与[包摘要清单](../../workbench-ui/src/catalog/group-temperature-guide.json)比对，再上传、安装、等待验证资源释放并上架。

| 浏览器操作 | 断言及实测 |
| --- | --- |
| 空白画布从资产选 G1、R1 和驱动端温度 | 两个业务点共享模板点 pump.driveTemperature。仅一个 reading 端口，来源与本轮 Kafka 实例一致。输入和关联持有相同快照 |
| reading 直接接 collection | 提示缺少成员集合，连线数保持零。[误连提示](incompatible.png) |
| reading → sample | 关联从无字段变为 groupId、assetId、businessPointId、partition、position、subItem、temperature |
| members → collection | 均值只显示 groupId 和 members，集合温度单位为 ℃ |
| average → result | 结果只显示 groupId、mean、memberCount。[三条边与结果字段](linked.png) |
| 移除未发布草稿的输入绑定 | reading 消失，服务返回 BINDING_MISSING，三个下游均无可用输入字段。保留三条边、关联成员和其余参数。[定位到输入节点、reading 和 properties.de](missing.png) |
| 重新选回同一测点 | 含配置字符串的整张草稿与移除前完全相同，均值再次显示 groupId 和 members。独立只读用户回查冻结正文和成员不变 |

**验收边界**　联验只核对编辑期连线与字段。未授予目标 A 写权限或批准输入、关联的执行配置，完整图仍为 INVALID。输出包解析时缺少目标资源，返回 PLANNER_CALLBACK_FAILED。工作台保留实际拒绝诊断，未发布或启动规则。执行计划、目标及启动准入由 [#17](https://github.com/dengmawei/multimodal-rule-engine/issues/17) 跟踪。

## 复跑

本轮全量 Maven verify 的 20 个模块均通过，汇总 714 项测试。随后新增的 GraphPointBindingsTest 两项单独通过，检查单次分析内复用、权限投影、跨空间拒绝、错版和服务故障。前端生产构建、97 项单元测试和 80 项 Chrome 回归通过。下面的代理联验单独执行。

按[隔离联调说明](../local-integration/README.md)准备依赖，在仓库根目录先运行 `mvn.cmd -B -ntp -f platform/pom.xml verify`，再在 `platform/workbench-ui` 执行 `npm.cmd ci`、`npm.cmd run build`、`npm.cmd test` 和 `npm.cmd run test:browser`。安装 Playwright FFmpeg 后，回到根目录运行下列命令。按本机路径替换工具位置，在仓库外使用独占的空目录保存证据。

~~~powershell
$lab = 'D:\lab'
$out = New-Item -ItemType Directory -Path "$lab\points-$([guid]::NewGuid().ToString('N'))"
& "$lab\venv\Scripts\python.exe" -B platform/build-support/local-integration/acquisition.py `
  --mysql "$lab/mysql/bin/mysqld.exe" --kafka "$lab/kafka-libs" `
  --nacos "$lab/nacos/target/nacos-server.jar" --nginx "$lab/nginx/nginx.exe" `
  --graph-minio "$lab/minio.exe" --report "$out/diagnostics.json"
~~~

[联验脚本](../../build-support/local-integration/graph_points.py)只在本轮临时服务中创建测试用户和资源。[浏览器脚本](../../workbench-ui/tests/acceptance/graph-points.mjs)通过标准输入接收临时凭据。首次上架观察到 AVAILABLE 先于资源释放，现先查询释放回执。重选时曾发现配置键顺序改变，已统一使用工作台规范编码，保留完整图相等断言。

一轮复测中，重选后图定义已恢复，但均值解析耗尽整图预算，返回 NODE_RESOLUTION_UNAVAILABLE。该轮未作恢复通过依据。复跑仍使用默认 30 秒预算，每次检查预览状态，恢复后同时比较完整图和全部端口声明。Windows 临时卷曾因 MinIO 对象目录过长清理失败，已清理残留并改用长路径回收。
