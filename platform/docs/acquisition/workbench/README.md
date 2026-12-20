# 数据接入与采集目录验收

2026-12-20 · [前端 #33](https://github.com/dengmawei/multimodal-rule-engine/issues/33) · [控制与目录 #13 / C08](https://github.com/dengmawei/multimodal-rule-engine/issues/13) · [操作与接口](../README.md)

## 范围

[采集模块](../../../workbench-ui/src/acquisition)复用 [#30](https://github.com/dengmawei/multimodal-rule-engine/issues/30) 的空间会话、主题与定位规则和 [#31](https://github.com/dengmawei/multimodal-rule-engine/issues/31) 的对象列表。Windows 本机使用 Node 24.14.1、npm 11.11.0、Playwright 1.65.1、Chrome 159.0.8154.112。

整合工作台与算子版本策略后的生产构建为 `index-e0DxB_tb.js`。`npm run build`（vue-tsc、Vite）通过，`npm test` 通过 86 项，`npm run test:browser` 通过 59 项。无跳过，Playwright 使用一个工作进程，重试次数 0。采集模块包含 7 项[单测](../../../workbench-ui/tests/unit/acquisition.test.mjs)与 9 项[浏览器用例](../../../workbench-ui/tests/browser/acquisition.spec.mjs)。

首轮生产构建 `index-iE1nb7BP.js` 通过 79 项单测与 45 项浏览器用例。整合算子目录时，全套浏览器测试曾有 1 项定位旧节点失败。同步 #30 的画布定位修复后重新执行全套测试，五档视口的 20 张采集截图与首轮一致。

| 用例 | 操作与预期 | 实测 |
| --- | --- | --- |
| FE04-A | 用无采集权限的 denied 访问主题，reader 尝试写入。更换来源后不沿用预览 | 服务拒绝读取和写入。服务端拒绝同名主题的过时实例引用。浏览器样本更换实例并延迟旧报文响应，未恢复旧点号或写入资格 |
| FE04-B | 分区 1 读取 D1、D2、D1 重投和 nde 为字符串的 D2。应保留真实位置，类型错误不产生部分读数 | 位置 0、1、2 各两项 FLOAT64，单位 ℃。无质量码。位置 3 返回 `/properties/nde`，读数为空，页面阻止整批提交 |
| FE04-C | writer 登记两设备四点并重入。D3、D4 的批次复用 cp1de，预期整笔回滚 | 登记后目录为 D1 的 cp1de、cp1nde 和 D2 的 cp2de、cp2nde。冲突返回 409，回读仍为一份流声明、两设备、四点。页面只提交采集目录，不调用业务资产写接口 |
| FE04-D | 从 D1 的 properties.de 带入 cp1de，取消后恢复筛选、行和位置。旧修订不可用 | 进入资产页时重新查询原引用，核对流修订 1 和解析修订 3。取消后仍选中 cp1de。独立浏览器样本额外校验滚动距离、拒绝错误修订和刷新后重新授权 |

实际绑定 P101 驱动端温度和联合评审录像由 [FE05-B #34](https://github.com/dengmawei/multimodal-rule-engine/issues/34) 牵头，待 [#14](https://github.com/dengmawei/multimodal-rule-engine/issues/14) 联调。当前入口只读取采集点。本次没有签收业务绑定或快照。

## 隔离服务与同源代理

[原报文、逐项读数、目录与回滚计数](service.json) · [真实目录截图](catalog.png)

使用 #13 的服务构建和[本机隔离脚本](../../../build-support/local-integration/acquisition.py)，工作台生产构建为 `index-e0DxB_tb.js`。Chrome 经 Nginx 访问工作台与控制服务，Nacos 配置与发现，Kafka 4.1.2 和 MySQL 8.0.46 均在临时目录创建。每轮使用新空间、随机测试身份、独立主题，完成后回收。报告只含测试空间与本轮生成的来源标识，无连接参数或授权头。

- 首轮成功的独立验证在空目录上先通过浏览器写入，再用服务查询并重入。后续按仓库脚本的标准顺序复跑，服务端先验空目录、重复和回滚，再由[浏览器脚本](../../../workbench-ui/tests/acceptance/acquisition.mjs)核对三种权限、重入、冲突、异常定位和 390×844 返回，之后重新查询目录与行数。链接报告与真实目录截图来自整合后生产构建的最后一次复跑。
- 指向旧实例的请求返回 `SOURCE_INSTANCE_CHANGED`。同名实例切换用浏览器协议样本验证，未对运行中的 Kafka 删除重建主题。未知结果后的目录查证也使用协议样本。
- 联调过程曾出现 Nacos 配置同步超时、包服务未启动、读取来源 HTTP 503。失败轮次均未计为业务通过。换用同批服务包和最新脚本，分开运行代理联调与全量浏览器套件后通过。

复跑时先在 `platform/workbench-ui` 执行 `npm.cmd ci`、`npm.cmd run build`、`npm.cmd test` 和 `npm.cmd run test:browser`。可用 `INGRESS_EVIDENCE` 指定浏览器样本截图目录。服务复跑按[隔离环境说明](../../local-integration/README.md)准备依赖和服务包，从仓库根目录运行下列命令，报告路径须尚不存在。

```powershell
python -B platform/build-support/local-integration/acquisition.py --browser `
  --mysql "$lab/mysql/bin/mysqld.exe" --kafka "$lab/kafka-libs" `
  --nginx "$lab/nginx/nginx.exe" --nacos "$lab/nacos/target/nacos-server.jar" `
  --report "$lab/ingress-review.json"
```

## 浏览器样本对照

使用 plant-a 的 operator 样本。为验证滚动恢复，在 D1、D2 之前加入 D10 至 D19。页面上显示的 24 个点仅用于列表交互测试。每档均检查筛选 D1、cp1de 选中状态、非零滚动位置往返相等、无页面横向溢出和取消无新增写入。

| 视口 | 样本与登记 | 选择行 | 绑定入口 | 取消返回 |
| --- | --- | --- | --- | --- |
| 1920×1080 | [登记](preview-1920.png) | [选择](selected-1920.png) | [预选](target-1920.png) | [返回](returned-1920.png) |
| 1440×900 | [登记](preview-1440.png) | [选择](selected-1440.png) | [预选](target-1440.png) | [返回](returned-1440.png) |
| 1366×768 | [登记](preview-1366.png) | [选择](selected-1366.png) | [预选](target-1366.png) | [返回](returned-1366.png) |
| 1038×617 | [登记](preview-1038.png) | [选择](selected-1038.png) | [预选](target-1038.png) | [返回](returned-1038.png) |
| 390×844 | [登记](preview-390.png) | [选择](selected-390.png) | [预选](target-390.png) | [返回](returned-390.png) |
