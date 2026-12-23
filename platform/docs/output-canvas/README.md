# 结果输出面板接入正式画布

2026-12-23，基线 `c07d71d7a6e6ab999cc1984ccee315fa95002b95`。Windows，JDK 17.0.19，Node 24.14.1，Playwright Chrome。画布中的 `gewu.result.publish` 通过节点注册回调加载输出面板。上架包和授权目录配置见[工作台配置说明](../../config-examples/README.md#正式画布的结果输出目标)。

![正式画布内将压差映射到 HTTP 目标并选择按变化发布，浏览器固定接口](output-canvas.png)

## 验证边界

- [画布浏览器测试](../../workbench-ui/tests/browser/graph-pressure.spec.mjs)使用正式工作台入口、固定目录、预览、保存和回读接口。规则 `pressure` 从修订 7 保存至 8。将 `pair.difference` 的 `delta` 映射到 `receipt` 修订 9 的 `dp`，类型为 `DECIMAL:8:2`，单位 MPa。缺映射或按变化未选比较字段时不可应用。撤销、重做和重开后对照节点 JSON 及字段引用。模拟 403 后禁止应用，刷新恢复后允许应用，撤回目标后再次阻断。单独验证虚拟点修订 2 只允许一条输入和逐次发布，取消编辑不写入。实测符合预期。
- [工作台测试](../../workbench-service/src/test/java/io/gewu/platform/workbench/graph/application/GraphPointBindingsTest.java)使用 MockMvc 和模拟身份授权验证目标目录，缺少凭据返回 401、无权访问返回 403，两者均未读取目标。授权后只返回本空间声明，禁止缓存。使用本地声明核对空间、类型、修订、重复目标与额外字段。用真实输出算子解析压差配置并核对授权资源摘要，提交错误单位时返回 `OUTPUT_TARGET_FIELDS`。
- [独立样本回放](../../workbench-ui/tests/acceptance/output-contract.mjs)核对虚拟点 5 次、HTTP 每次 5 次、按变化 4 次、按周期 2 次。正式画布不载入测试样本。
- 本轮没有部署服务、修改线上配置、创建虚拟点或发送 HTTP。尚未验证实际目录接入后的代理、持久化、批量建点、发布准入和交付回执。业务投产仍需对应的授权和运行验证。

## 复测

从 `platform` 执行服务验证和 UI 回归。设置 `PRESSURE_EVIDENCE` 为本地截图目录可复现截图。

```powershell
mvn.cmd -pl workbench-service -am verify
Set-Location workbench-ui
npm.cmd test
npm.cmd run build
npm.cmd run test:browser -- --workers=3
node tests/acceptance/output-contract.mjs (git rev-parse HEAD)
```
