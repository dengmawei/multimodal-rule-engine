# 业务资产与测点绑定

2026-12-20 · [#34](https://github.com/dengmawei/multimodal-rule-engine/issues/34) · 前端 `4f4ad5d` · Windows、Node 24.14.1、Chrome 159.0.8154.112

## 操作与验收

隔离环境使用 Java 17、MySQL 8.0.46 空库、Kafka 4.1.2 临时主题、Nacos 2.5.2、Nginx 与工作台、包、控制服务。控制服务接入 [#14](https://github.com/dengmawei/multimodal-rule-engine/issues/14) 的资产管理接口。临时账号 writer 登记 [#13](https://github.com/dengmawei/multimodal-rule-engine/issues/13) 采集点，assets 在 Chrome 中读目录、维护资产，viewer 独立回查且 writable 为 false。凭据仅经标准输入传入。空间、来源标识和内容摘要仅属于该轮隔离数据。

| 用例与前置 | 预期 | 实测及证据 |
| --- | --- | --- |
| FE05-A · #14 | 实例继承循环泵模板，扩展不覆盖已有点 | [模板](proxy/template.png)定义驱动端温度，点码 de、FLOAT64、℃。P101、P102、P103 各分配独立业务点。扩展重复 de 被拒，只有 [P103](proxy/instance.png) 多出非驱动端，另两台和模板仍各一项 |
| FE05-B · #13、#14、[#33](https://github.com/dengmawei/multimodal-rule-engine/issues/33) | 从采集目录预选，确认用途后才绑定 | 390×844 [选择 cp1de](proxy/confirm-proxy.png) 后确认 D1.properties.de → bp101de，原位[返回目录](proxy/return-proxy.png)。同流程完成 D2.properties.de → cp2de → bp102de。尝试将 cp3nde 用于驱动端，[提示用途冲突且禁止提交](proxy/refused.png)。错类型和单位另由单元测试核对 |
| FE05-C · #14 | 冻结两成员 R1，再加 P103，不能丢弃缺绑成员 | [候选修订 3](proxy/candidate.png) 显示新增 P103、缺绑 1 项，冻结按钮禁用。D3.properties.de → cp3de → bp103de 后[机组修订 4](proxy/repaired.png) 显示完整三成员。[只读回查](proxy/results.json) 的原快照仍为 P101、P102，新增 P103，无移除和缺绑 |
| FE05-D · [#16](https://github.com/dengmawei/multimodal-rule-engine/issues/16)、[#17](https://github.com/dengmawei/multimodal-rule-engine/issues/17)、[FE07-B/D](https://github.com/dengmawei/multimodal-rule-engine/issues/36) | 取消不清除阻断，成功后重查原稿，迟到回执不能覆盖其他草稿 | [浏览器样本](../../workbench-ui/tests/browser/assets.spec.mjs) 中 thermal 修订 7 的 input 取消未请求计划，补绑后重读成员和差异，再用原始 R1 引用请求一次 plan-preview。写入尚未响应时切换到 other 修订 8，无额外计划请求。真实代理已验证资产侧补绑和回查，真实计划重编译及三泵准入待联调 |

输入节点样本可对照[缺绑定位](browser/input-missing.png)、[补绑后完整机组](browser/input-repaired.png)和[返回原稿](browser/input-return.png)。这里特意让预览接口仍返回阻断诊断，验证页面遵循规划结果。编辑目录、实例绑定修订、机组修订和冻结快照分别核对。工作台不会用候选成员替换运行引用。三泵规则仍须按分母、状态上限和精确版本独立评审。本次未发布规则或切换运行。首轮负责人实机复核可沿上表 B、C 操作，重点核对 D1 到 P101 的用途确认、返回位置与补绑前后范围。

## 浏览器样本

以下截图使用本地 Vite、Chrome 和固定 HTTP 响应，操作身份为 plant-a 内的 operator。五档均筛选 D1、选择 P101、核对确认按钮初始禁用、按完整来源写入一次，返回后恢复 D1 和 cp1de 选中状态，再定位 G1 比较 R1。每次截图断言页面无横向溢出。另验证过期差异、撤权清空、冲突和结果未知不自动重试。

| 视口 | 预选与确认 | 返回 | 缺绑位置与快照 |
| --- | --- | --- | --- |
| 1920×1080 | [绑定](browser/confirm-1920.png) | [目录](browser/return-1920.png) | [差异](browser/compare-1920.png) |
| 1440×900 | [绑定](browser/confirm-1440.png) | [目录](browser/return-1440.png) | [差异](browser/compare-1440.png) |
| 1366×768 | [绑定](browser/confirm-1366.png) | [目录](browser/return-1366.png) | [差异](browser/compare-1366.png) |
| 1038×617 | [绑定](browser/confirm-1038.png) | [目录](browser/return-1038.png) | [差异](browser/compare-1038.png) |
| 390×844 | [绑定](browser/confirm-390.png) | [目录](browser/return-390.png) | [差异](browser/compare-390.png) |

## 复跑

在 `platform/workbench-ui` 执行。构建和 90 项单元测试通过。首次专项用临时 20 秒限时，完整链路超时。按项目配置执行完整浏览器套件 70 项通过，最终样式和回跳调整后再次构建、跑单元及资产专项 11 项全部通过。[结果摘要](verification.json)

~~~powershell
npm.cmd ci
npm.cmd run build
npm.cmd test
npm.cmd run test:browser
$env:ASSET_EVIDENCE = 'D:\lab\assets-browser'
npm.cmd run test:browser -- assets.spec.mjs
~~~

服务联验须先按[隔离联调说明](../local-integration/README.md)准备依赖并构建含 #14 的服务 JAR。使用 `--assets` 复用登记和环境回收过程，独立空库只执行一套资产写入。下列路径按本机调整，报告文件须尚不存在。

~~~powershell
$lab = 'D:\lab'
$env:ASSET_EVIDENCE = "$lab/assets-proxy"
python -B tests/acceptance/asset_browser.py --assets --mysql "$lab/mysql/bin/mysqld.exe" --kafka "$lab/kafka-libs" --nacos "$lab/nacos/target/nacos-server.jar" --nginx "$lab/nginx/nginx.exe" --report "$lab/assets.json"
~~~
