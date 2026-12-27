# 计量关系与生产日历真实代理联验

2026-12-27 在 Windows 本机复测 [#146](https://github.com/dengmawei/multimodal-rule-engine/issues/146)。生产静态包、真实包服务和控制服务、独占 MySQL 8.0.46/InnoDB 与 Nginx 1.31.10 联通。首次及第三次完整通过，第二次撤权步骤超时。最终证据取自第三次。此前[固定响应验证](../README.md)单独保留。

## 候选和环境

| 项目 | 实际版本 |
| --- | --- |
| 分支 | `dengmawei/m3-fe18-calendar-editor`，开工干净，原 HEAD 与远端均为 `694f39340626889a2a43852304059bfe1b3c3a84` |
| C80 | 从 origin 取回 `9625710d4a27e1d287bf45d7733e7d6f4f9362b6`，含 HTTP 实现 `b8f7e9c009dc0de4e64a0fd046faeff636669d12` |
| 非快进合并候选 | `eb354ea535ab17f2619c26e1a23106a38162641a`。git merge-tree 和合并后树均为 `693d51a791bce633c5cbee499377852bcaac5b69` |
| 验证脚本 | `0534158adc612866b8a6eaae17b0c32560b5285c`。合并后只有验收脚本及证据变更，生产前后端使用同一合并候选。证据提交用 `git log -1 --format=%H -- platform/workbench-ui/docs/metering-verification/proxy` 从仓库根回读 |
| 工具 | Temurin 17.0.19、Maven 3.9.10、Python 3.11.9、Node 24.14.1、npm 11.11.0、Vue 3.5.46、Vite 8.3.8、Playwright 1.65.1、本机 Chrome 159.0.8154.113，真实代理用 1366 × 1240 无头窗口 |
| 配置 | [C80 场景](../../../../control-service/src/test/scenarios/metering-http/README.md) 的 verify.py Git 对象 `06cdb388da4dc352d511b79d66671941efe5c0a4`，工作台锁文件对象 `a5da520d00e3ee8d5e021271904f5ea4c9d24ed8`。使用隔离测试身份、空间资产委托、固定回环 OpenFeign、默认到期预警 P7D，未增加部署配置 |
| 空库建表 | 每轮由场景独立创建，包库执行 20 个迁移、25 张表，控制库 45 个迁移、75 张表，工作台库 7 个迁移、15 张表，资产库 V001 至 V010 共 26 张表。跨库探针 24 次均为 MySQL 1142 |
| 制品 SHA-256 | package-service 0.1.0-SNAPSHOT `75575ae9a7467cc63c173ca5fbbcd4cac198a647d311ede69811f0798366cb36`，control-service 0.1.0-SNAPSHOT `8c5f30269374d3bd19adc80d64dd85b82a5db67495f60169871acefbaa7b29bc`。dist/index.html `94cbdfc78f176ac4b6e3a51ab4cc12664e0b27af4d622203e6497c31cc5c3598`，MeteringEditor-DRYjz6BH.js `5f501736eb1d897ab5b32a4a7c57bc6fee13a0e33e9c295dadfe9f58a9561119` |

## 实际结果

[请求、回读原件与断言](checks.json) 中 writes 是浏览器的 6 次写请求，readback 是独立 GET 的 V3、V4 与计量正文。合成空间统一替换为 isolated-space，去除凭据、请求头、端口和临时路径。[页面 Nginx 记录](proxy.txt) 保留方法、资产相对路径、页面代理状态、上游状态。共 57 GET、13 POST，含独立查证、并发修改和拒绝探针。57 次 200、1 次 404、3 次 409、9 次 403，上下游状态逐条一致。场景初始化和登录轮询不计入资产请求。

| 预期 | 同候选实测 |
| --- | --- |
| 日历发布不替换原绑定 | 实例 A 的目录 R8 继承 lineA 的 line V3，V4 发布前 GET 404。编辑时缺班及重叠阻止发布，定位 /days/1/shifts/1/startMillis。修复后浏览器 POST 完整 V4，R9 仍继承 V3。原 V3 及新 V4 逐字段等于[样本](../../../../contract-json/src/test/resources/metering-calendar/v1/README.md)，同号异名 409 |
| 跨夜及例外 | [V4 对照](calendar.png) 显示 18 日白班 13 小时，21:00 交班，夜班 11 小时至次日 08:00。19 日夜间为未排班。三日班表已到期，仍能查历史。08:00 自然日仍有冲突 |
| 保存、撤销和刷新 | 默认写入只传目录修订及四字段引用。R10 [重新登录读到本级 V4](local-default.png)，手动切至 V3 显示 12 小时夜班，再选回 V4。传 null 撤销后 R11 [重新登录恢复 lineA V3](restored.png)，localDefault 为空 |
| 计量范围 | 从页面录入七个测点，发布 workshop V1 后目录为 R12，精确回读等于 scope.json。M11 和 M12 对 A、B 范围可加，追加 M01 后[提示总分表不能混加](scope.png) |
| 结果未知 | 保存默认、撤销默认、发布计量范围时分别由 Chrome 路由将原请求提交至 Nginx 一次。收到真实 200 后丢弃回执，页面进入[待核实](pending.png)。查证按原位置 GET 索引和精确版本，核对本级默认或发布正文，没有第二次 POST。只证明目标状态，未模拟事务中断或证明命令归属 |
| 目录并发和同层冲突 | 通过同源真实接口给 peer 设 V4，旧目录提交 409。重读返回 409 并[提示来源冲突](conflict.png)。撤销 peer 后原页面重读恢复 V3，目录 R14 |
| 权限与清屏 | 只读无编辑及默认按钮，直接发布、设默认均 403。无权用户和跨空间默认请求拒绝，目录不变。保持控制服务、页面及用户令牌，按场景撤销资产授权并重启包服务。原页面写入返回 403 ACCESS_DENIED，清除来源、弹窗与地址定位，[仅余拒绝提示](denied.png)。原凭据查索引、精确读和发布均 403，只读用户重新登录仍可读 V3，目录保持 R14 |

第一轮正常撤销，丢弃保存默认与计量发布回执，完整通过。第二轮加入撤销回执丢失和刷新截图，三次丢回执均通过，包服务重启后等待“确认变更”按钮 15 秒超时。该轮不能判定通过。工作台每 15 秒复核空间授权，失联会退出，失败当时未留鉴权响应，具体原因未确定。第三轮在两页各允许一次登录复核 GET 等待场景 REVOKED 后原样转发，未改工作台超时、授权和写路径，实测等待均为 0 毫秒。另明确断言浏览器原写请求的 403 及仅含 code 的错误体。第一、三轮资产代理日志 SHA-256 相同。未发现需要修改生产前端或后端的可复现缺陷。

## 复跑

先按场景说明把 MYSQLD、NGINX 指向本机二进制文件，准备 Maven 离线依赖与 Chrome。以下从 platform 运行。复跑使用新的输出目录。

```powershell
$env:MAVEN_OPTS='-XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$env:PYTHONUTF8='1'
$env:PYTHONDONTWRITEBYTECODE='1'
mvn.cmd -o -B -ntp -pl control-service,package-service -am verify
python -m pip install -r build-support/local-integration/requirements.txt --target asset-service/target/pydeps
$env:PYTHONPATH=(Resolve-Path asset-service/target/pydeps).Path
Push-Location workbench-ui
npm.cmd ci --no-audit --no-fund
npm.cmd run build
npm.cmd test
npm.cmd run test:browser -- metering.spec.mjs assets.spec.mjs workspace.spec.mjs --output=playwright-report/candidate-regression
Pop-Location
python -u workbench-ui/tests/acceptance/metering_proxy.py --mysql $env:MYSQLD --nginx $env:NGINX --output workbench-ui/playwright-report/proxy-recheck
```

- Maven 十模块构建通过，九个测试模块共 638 项，无失败、错误或跳过。前端使用原锁文件已安装的依赖，vue-tsc 和生产构建通过，保留主包超过 500 kB 的 Vite 警告。全量单测 246 通过，无跳过。
- 固定响应浏览器回归 46 通过，含资产 24、计量 9、工作台 11 和匹配到的调试工作台 2。与真实代理分开统计。
- [启动脚本](../../../tests/acceptance/metering_proxy.py) 子进程执行原 verify.py --serve，用独立临时目录、回环端口和第二个 Nginx 仅对外提供 dist、运行时插件来源与代理。/api/control/ 指向 READY 网关，/api/t05/ 指向同轮包服务，移除外来服务凭据并禁止自动重试。临时凭据不在静态目录中。[浏览器脚本](../../../tests/acceptance/metering_proxy.mjs) 只使用本轮临时身份，场景退出核对凭据文件已清理。
- 本轮未验生产身份、Nacos 发现、插件内容、真实规则持有、运行切版、跨段续接、生产数据库故障和主线合并回归。未变更主线或关闭议题。
