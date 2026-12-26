# 运行契约独立验证记录 · #136

2026-12-27（北京时间）。工作区 `m3-c74-runtime-contracts`，分支 `dengmawei/m3-c74-runtime-contracts`。开工时工作区干净，origin 为 dengmawei/multimodal-rule-engine，无同名远端分支，同名议题仅 #136。远端 main 与本地起点均为 `b47cce482b49eadcbe24c424d58d5258161fde8d`。代码、[读写矩阵与工作台字段对照](../contracts/runtime-v2.md)、[固定向量](src/test/resources/runtime/) 提交 `cad97266a95968ffa6234d51e03a4021920d876a`。本记录以单独提交追加。

## 复跑

Windows 11 amd64，Temurin Java 17.0.19，Maven 3.9.10，UTF-8 样本。无服务或数据库连接。在 `platform/` 执行以下命令。第二条含前一条的上游模块，计数不累加。

```powershell
mvn -pl contracts,contract-json -am verify -B -ntp
mvn -pl execution-plan -am verify -B -ntp
```

代码提交上 07:30:27 第一条 BUILD SUCCESS，contracts 22、operator-sdk 15、contract-json 62，共 99 项。07:30:54 第二条 BUILD SUCCESS，另含 execution-plan 34，共 133 项。两次均 0 失败、0 错误、0 跳过，含本任务新增 14 项。旧 SamplingCommitTest 6 项通过。

| 验证入口及向量 | 预期 | 本地实得 |
|---|---|---|
| RuntimeSamplingVectorTest，v1/event-1、event-2 和两份 receipt | v1 原字节可读，组与触发不变，旧定时器走事件时间 | 四份 Git blob 与 execution-plan/src/test/resources/sampling/v1 同名文件逐一相同，规范化 SHA-256 与 v1/digests.json 全部相符。缺接管、定稿和目标证明的能力显式列出 |
| RuntimeSamplingVectorTest，v2/replay、waiting-group | 同报两点只触发一次，异位置同值保留，未齐只更新状态 | 位置 12、12、13、12 依次为 TRIGGER、REPLAY、TRIGGER、REPORT_CONFLICT。未齐组可提交，无触发、结果和交接，伪造结果或变更原文被拒绝 |
| RuntimeWindowTest，RuntimeWindowVectorTest，v2/unit-temperature-late-reading、expiry | 左闭右开，可信进度与业务覆盖分离，时钟互不替代 | 10000 毫秒归下窗，W 等于窗尾可封闭，不能证明该瞬时或补足表计区间。无能力的严格策略、回退进度、提前定稿均拒绝。第 15 秒 s2 失效，旧注册代次不触发 |
| RuntimeCommitVectorTest，v2/commit、handover、lookup | 只接受当前许可、完整前驱和原状态格式。结果未知查原批 | 代次 7 失权，8 可推进 41 至 42。断位、错格式、同号异摘要、未决重试、用已提交证明续写均被拦截。确认未提交后换权重试保持结果与责任身份。纯定时批可无输入 |
| 同上，v2/transfer | 按原上游边界重放，换键不丢原键 | 批内交接 0 保留 unit/U01 到 site/site-a、aggregate/p4，换序号拒绝 |
| 同上，v2/targets | 同一输出按绑定修订隔离，查证不重发 | A、B 的 effectId 不同。换绑定、换结果修订能区分，改原文、冒用尝试或复用他目标回执拒绝。前后 B 的 attemptId 相同，尝试号均为 1 |
| RuntimeCommitVectorTest 变异输入 | 未知语义不允许丢字段回写 | 版本 99 报 UNSUPPORTED_VERSION。未知时间域、重复字段、未知字段、非规范长整数和尾随对象均拒绝 |

固定提交帧按紧凑规范字节计算得到 `sha256:4f7cfe56b851ae4fe91ec665a64cd3e21aa6932f6dd8489a85c5d37874805b21`。查证、交接和两份目标责任均引用此边界。

## 跨任务只读核对

通过以下命令读取 C72 #134 已交付的 v2 输入和独立预期，未合入该分支。用 Python 3.11.9 在本机逐项比对 4 条采样、2 个标记、6 个窗口检查点和 3 个目标动作，再用上述 Java 用例回读运行向量并验证计算与查证语义。

```powershell
git show 72953a43767030b94e0ab96084cbfbb4c0735378:platform/build-support/local-integration/pump-samples/v2/unit-temperature-late-reading.json
git show 72953a43767030b94e0ab96084cbfbb4c0735378:platform/docs/pump-samples/v2/unit-temperature-late-reading.csv
```

- 原输入和预期 CSV 的 SHA-256 分别为 `ee3e35ddcdfda053c2d7937b892df14be9a09a1d0bc6bcfb842b84d2b42fd9f3` 和 `d71c549c2eff2244747af85c2750b4ae6830e9273e92e76fc9b657b8f7615549`。
- 草案与 C72 的差异为原位置从 0 起、分支独立序号、结果键含起点、A/B 确认取 13.1/14.6 秒。交付向量已改为本地位置 1～4、动作顺序 1/2/3/5、结果键 complete-10、13/14 秒确认。时间单位从秒转为毫秒，A-1/B-1 映射为目标和原尝试号，CONFIRMED 对应 ACKNOWLEDGED。生成 JSON 的 CRLF 曾触发 git diff --check，统一 LF 后复核通过。
- D1/P101（iot-801）与 D2/P102（iot-802）属于 U01。s1、s2、t9、t5 分别为 10、40、30、20 ℃。及时窗 D1 贡献 9+1 秒，均值 12，D2 整窗 40，10 秒定稿 26。完整窗在 10、12 秒均等待。12 秒接管 t5，P101 当前仍是 t9 的 30 ℃，及时分支保留 26。13 秒 W 到 10，D1 贡献 5+4+1 秒，均值 16，与 D2 等权得 28 ℃。同一修订下 A 已确认、B 未知，14 秒查原 B-1 补确认。
- 样本采用模拟空间、运行、目标绑定与状态格式。未给独立入口延迟，首次接收与接管在此例同刻。外部设备仅做映射对照，未跑真实混合入口。

## 验证范围

本记录只覆盖离线 Java 契约、序列化、既有计划消费方测试和静态样本对照。尚未在同一集成候选核验工作台响应、FE17 浏览器、真实代理、旧包准入、来源进度证明、多 Worker 调度与隔离、SDK 回调、事务持久化、恢复前缀、目标网络投递及真实查证。向量中状态编码和许可是测试材料，不证明真实制品可加载或已授权。验证后远端 main 观测到 `a74acab52312b9817a48ae482e170b8ff985bf34`（#184），相对起点未改动 contracts 或 contract-json。本分支保留开工基线，待协调端集成复测、主线回归和签收。
