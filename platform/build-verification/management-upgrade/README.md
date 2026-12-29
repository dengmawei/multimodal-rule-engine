# 管理库旧数据与恢复演练

只供 Windows x64 本地功能验证。入口接收 MySQL 8.0 程序路径，可选指定下文的固定控制库提交，复用 [独占实例夹具](../../build-support/local-integration/storage.py) 的新目录、随机口令、回环端口和进程归属校验。程序退出时关闭自己的实例并移除临时目录。仅输出摘要，不能用作部署或线上备份工具。

## V047 基线与预期

[样本](samples.py) 在历史脚本之间写入。M2 的 `b47cce4` 到本次基线仅新增四个迁移文件。按文件名、NUL、UTF-8 文本（统一换行）、NUL 依次拼接，核对每库历史 SHA-256。历史文件被替换、断号或未经核对的新版本都会失败。包库 V002 仅适用于早期实验表，沿用 [原校验](../../build-support/local-integration/upgrade_rehearsal.py) 核对 V001 的两列。没有自动迁移器。

| 库 | M2 → 当前 | 检查点 | 已升级副本再次执行 |
| --- | --- | --- | --- |
| 包 | 21 → 21 | V020 写入 ACTIVE、RELEASED，V021 后保留原材料并补 GRAPH。另存切换后 PLAN | 重放 V021，GRAPH 和 PLAN 均不变 |
| 控制 | 45 → 47 | 保留 V044 分区记录及采样控制、未决命令与凭据。另存 UNKNOWN 计算意向 | 分别执行 V046 和 V047，均须报 1050 |
| 工作台 | 7 → 8 | 使用 [v1 草稿](../../contract-json/src/test/resources/workbench/v1/draft.json)，配置和画布的高精度原串、未结回执原样返回。另存隔离报告 | 重放 V008 不变，同主体同请求更换报告号须命中原请求唯一键 1062 |
| 资产 | 9 → 10 | V003 正文保持未激活，V008 预留升级后两个新增列均为空。同设备、点码和路径在不同物理来源保留各自单位 | V010 报 1050，有持有者执行原归档 SQL 必须明确返回 ACTIVE_RESOURCE_HOLDS |

每库停写导出 M2 备份，执行新增 DDL 并记摘要。写入一条新版记录后再备份，恢复到新库，核对原记录、新责任、所有表和列字符集及排序规则、导出原文。仅规范化 MySQL 重新导出时列排序规则前隐含字符集的声明。另将 M2 备份恢复至空库，按顺序重升，摘要须与首次升级一致。用含新增记录的预期复核该副本，必须准确拒绝缺行，最后再核对原库未变。1050 只在指定的反例中接受。正常升级遇到任何错误都应停止，DDL 无跨脚本回滚保证。

**停写后若已有新数据，旧备份不能直接接管。** 四库为独立存储合成样本，部分正文只做原文比对。跨库业务一致性、旧服务可执行性、客户数据及运行日志没有由此得到验证。回退前需按责任结算新引用和命令，保护未决计算、报告、日志及备份。资产 V004 的目录逆转换与 V010 的原表归档是不同路径，分别见 [目录维护](../../asset-service/maintenance/README.md) 和 [计量维护](../../asset-service/maintenance/metering.md)。其他三库本轮只做副本恢复，无原库降级操作。

## 从仓库根目录复跑

准备 Python 3.11 虚拟环境，安装 [依赖清单](../../build-support/local-integration/requirements.txt) 中的 psutil、PyMySQL[rsa]、minio、redis。后两项仅由现有夹具导入。使用同套 Community 8.0.46 ZIP 中的 mysqld、mysql、mysqldump，保留 lib、share。将环境变量 MYSQLD_BINARY 指到解压后的 mysqld.exe。逐条核对退出码，任何一步非零均停下查因。

```powershell
$env:PYTHONUTF8 = '1'
$check = 'platform/build-verification/management-upgrade'
python -B -m unittest discover -s $check -v
python -B "$check/rehearse.py" --mysql $env:MYSQLD_BINARY
```

### V048 告警责任专项

在本地拥有下列提交时，使用同一虚拟环境和上面的程序路径，单独运行一次完整四库演练。该命令通过 git show 将指定的 V048 读取到本轮临时目录，不改变当前工作树。旧版 79 表结果见 [原记录](mysql.json)，本次专项见 [验证记录](alarm-verification.md)。

```powershell
$check = 'platform/build-verification/management-upgrade'
$revision = '793247cd75d05b3360a53e9be65941b13e35232a'
python -B "$check/rehearse.py" --mysql $env:MYSQLD_BINARY --control-revision $revision
if ($LASTEXITCODE -ne 0) { throw 'Upgrade verification failed' }
```

- [校验器与合成行](alarm_delivery.py) 先固定 V001～V047 的文件名和正文摘要，指定提交时还逐一比对 Git 对象。V048 单独固定文件名和 SHA-256。省略参数时本地 V047 检查 79 表，合入同一 V048 后检查 80 表。已跟踪版本缺失、改写、断号和额外 SQL 均拒绝。离线测试的固定输入也要求该 Git 对象可用。
- 通用路径从 M2 重升并保留未决命令。专项路径在 V047 副本另写计算意向、租约及旧审计，升级后新表应为空。再写四类记录，恢复完整备份逐字段核对，分别注入一项约束冲突，核对错误码、约束名及原件未变。
- 将同一份带数据的 V047 备份恢复到新库后再升级，须与首次升级后、写入告警前一致。再按含告警的预期核对，只有 `managed_alarm_delivery` 缺行才算命中专项反例。缺计算意向或租约是独立失败。该检查不执行正式告警恢复或补发。

### 旧版定向复测

旧包、草稿、执行计划和资产定向复测需 Java 17、Maven 3.9 和已预热的本地仓库 MAVEN_CACHE。仅对列出的消费方选测。依赖模块允许无匹配，必须另核 Surefire 实际运行的十个类、用例数及零跳过，见[本轮记录](verification.md)。

```powershell
$settings = (Resolve-Path platform/build-support/maven-central.settings.xml).Path
$cache = $env:MAVEN_CACHE
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
$opts = @('-B','-ntp','-o',"-Dmaven.repo.local=$cache",'-gs',$settings,'-s',$settings,
          '-f','platform/pom.xml','-am','-Dsurefire.failIfNoSpecifiedTests=false')
mvn.cmd @opts -pl plugin-verifier,contract-json,execution-plan test '-Dtest=VerifierProcessTest#loadsPinnedPeriodicPackageOnCurrentSdkWithoutRebuildingIt,WorkbenchJsonCodecTest,ManifestJsonCodecTest,PackagePlanningWireTest,ExecutionRoundTest,StrictAsyncWorkTest'
mvn.cmd @opts -pl asset-service package '-Dtest=AssetDirectoryTest,PointProductionTest,MeteringResourcesTest,SourceBatchTest'
```

仅用上述资产构建输出和对应依赖运行现有维护探针。需要本地 Git 包含原资产代码 7664da56 与 04bd3a4c。两个脚本各自新建实例，不启动服务。

```powershell
$libs = New-Item -ItemType Directory "platform/build-verification/target/libs-$([guid]::NewGuid().ToString('N'))"
foreach ($module in 'asset-service','operator-sdk','contracts','contract-json') {
    Copy-Item "platform/$module/target/$module-0.1.0-SNAPSHOT.jar" $libs
}
foreach ($path in 'tools/jackson/core/jackson-databind/3.1.8/jackson-databind-3.1.8.jar',
        'tools/jackson/core/jackson-core/3.1.8/jackson-core-3.1.8.jar',
        'com/fasterxml/jackson/core/jackson-annotations/2.21/jackson-annotations-2.21.jar',
        'org/mybatis/mybatis/3.5.19/mybatis-3.5.19.jar',
        'com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar') {
    Copy-Item "$cache/$path" $libs
}
python -B platform/asset-service/maintenance/rehearse.py --mysql $env:MYSQLD_BINARY --libraries $libs
python -B platform/asset-service/maintenance/rehearse_metering.py --mysql $env:MYSQLD_BINARY --libraries $libs
```
