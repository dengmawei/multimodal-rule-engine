# 算子计划准入回环联验

[本轮验收记录](Verification.md) · [脱敏实测输出](result.txt)

以当前工作区构建的 package-service、control-service、plugin-verifier、SDK 和 execution-plan 为准。运行在 Windows 本机，使用两个指定的便携程序新建环境。脚本不接收运行中的服务地址、数据目录或账号。

## 复跑

在仓库根目录用 PowerShell 顺序执行。需要 Java 17 的 java、javac，Maven 3.9，Python 3.11，MySQL 8.0 和支持版本化、管理接口的 MinIO。将两个环境变量分别设为本机获准使用的 mysqld.exe、minio.exe 完整路径。离线 Maven 命令需要依赖已缓存，首次准备可去掉 `-o`。

```powershell
mvn -o -f platform/pom.xml verify
if ($LASTEXITCODE -ne 0) { throw 'verify failed' }
python -m venv platform/target/admission-venv
$python = 'platform/target/admission-venv/Scripts/python.exe'
& $python -m pip install -r platform/build-support/local-integration/requirements.txt
if ($LASTEXITCODE -ne 0) { throw 'dependency installation failed' }
& $python -B -X utf8 platform/package-service/src/test/scenarios/plan-admission/run.py --mysql $env:MYSQLD_EXE --minio $env:MINIO_EXE
if ($LASTEXITCODE -ne 0) { throw 'admission probe failed' }
```

请等构建结束后再运行探针，避免 Windows 同时读取和替换 planning-runtime 的 JAR。Maven 全量验证不代跑该脚本。最后需同时看到读取依据相符、引用释放、子进程停止、临时目录删除且退出码为零。传输失败或服务未就绪会终止验证。

## 实际链路

1. [启动器](run.py)复用仓库的 [空库迁移](../../../../../build-support/local-integration/storage.py)和 [C80 回环启动方式](../../../../../control-service/src/test/scenarios/metering-http/verify.py)。新建临时卷，随机端口且核对监听进程，临时凭据与角色隔离。MySQL 以 `--no-defaults` 和新数据目录初始化。MinIO 禁用浏览器，服务身份仅获本轮新桶的版本查询和指定前缀读写。用完停止本轮子进程并回收包含日志、凭据和对象的临时卷。
2. 经资产 HTTP 发布模板、设备、计量范围 v1、日历 v3 后再发布 v4。按精确版本读回，对照[原始样本](../../../../../contract-json/src/test/resources/metering-calendar/v1/)（仅替换临时授权空间），另用无权角色验证 403。向包服务上传三个 ZIP，发起安装，等待 AVAILABLE 和资源释放。两个原始发行包核对固定摘要，新差值包同时核对本次重建字节。
3. 从新 MySQL 的上传记录取版本号，逐个读取该版本核对摘要，再给每个键放入内容不同的最新版。后续规划只能靠已安装的原对象版本成功。全程不改写目录和读租约。
4. [Java 探针](AdmissionProbe.java)按拓扑向内部包服务 POST DISCOVER、RESOLVE，在同一次解析中传入上游实际回执的输出契约。解析端与发现端分别核对实际请求原文摘要，再检查同一节点、安装操作、验证尝试、清单和发现摘要。控制服务返回的正文独立用于准入复核。按[正反配置](../../../../../execution-plan/src/test/resources/operator-admission/v1/)调用 [OperatorPlanAdmission](../../../../../execution-plan/OperatorPlanAdmission.md)、逻辑分区和页面编解码。最后将两阶段回执的安装依据与数据库全部规划读取按包、代次、操作、尝试、清单逐组对账，并逐个核对材料引用释放。
5. 每行 `PASS RPC` 为节点名及四个 SHA-256，依次对应发现请求、发现回执、解析请求、解析回执。原文只在验证进程内传递。随机请求标识、安装操作和验证尝试会改变相关摘要和计划指纹。复跑按固定 ZIP 摘要、拒绝码与字段、回执绑定、预算、读取数量和释放状态判断。

## 适用范围与消费方

- [旧周期关联](../../../../../plugin-verifier/src/test/resources/compatibility/periodic-asset-2.0.0.zip)和[表计差值](../../../../../operator-examples/measurement-change/verify/gewu-meter-delta-1.0.0.zip)使用原包。输入、班次、错窗关联由 [ScenarioPlanner](ScenarioPlanner.java) 提供测试端口，也经过真实安装和隔离规划。它只声明端口和资源，计算回调不可执行。测试指定图、阶段、成员、目标能力、时间证明和预算。成功表示所给计划可准入，不能证明真实宿主能力、计费结果、跨表汇总执行或故障恢复。
- C101 的空白图与模板需在服务端复用相同准入路径。现有 [HttpPackagePlanningClient](../../../../../workbench-service/src/main/java/io/gewu/platform/workbench/graph/client/HttpPackagePlanningClient.java) 校验后返回简化的 Resolution。需在同次图分析内保留两阶段原始正文构造 Proof，按鉴权重取 Assets，随切分好的图、宿主 Target 和分区请求编译。发布、试算和接管按目标重验。不能从前端上传的结果还原证据。
- FE19 可消费 `Compiled.preview` 投影的 C76 `WorkbenchMessages.Plan`，按图版本、previewId 和 editSequence 排除过期结果，展示精确包摘要、计划指纹、资源快照标识、键域、能力和说明。拒绝由服务端将 `Rejected.getMessage()` 和 `pointer()` 映射到节点、端口、配置或分区。当前 [Problem](../../../../../contract-json/src/main/java/io/gewu/platform/json/WorkbenchMessages.java) 是有限枚举，无法直接承载全部拒绝码与阶段路径，需协议方和消费方补映射再联调。权限错误继续脱敏。
- 这里未接生产工作台、前端、网关和部署环境。后续应在同一候选复验空白图和模板、过期预览、字段导航、实际宿主与发布目标。保留本轮回环证据，主线集成及关闭由协调端处理。
