# 管理服务的旧配置兼容检查

2026-12-29，[#177](https://github.com/dengmawei/multimodal-rule-engine/issues/177) 功能子项。M2 输入 `b47cce482b49eadcbe24c424d58d5258161fde8d`，本轮起点 `1c5f2a238fb16bbb74307967238f1ae935e82e3a`，检查代码 `8b23416ca3b08ad1b4c82891da8d9ea496ff8520`。仅修改验证目录。

## 复跑

在仓库根目录，使用 Git、JDK 17、Python 3.11 和已预热的 Maven 依赖缓存，将下方路径替换为缓存根目录。无需 Maven 命令。两版提交都须在本地。

```powershell
python -I -B platform/build-verification/configuration-compatibility/check.py --cache '<缓存根目录>'
```

[启动器](check.py) 仅读取列明的七个依赖 JAR，版本按仓库 Spring Boot 4.0.10。检查使用 Java 17 源文件模式，子进程只继承执行所需的路径，缺包或无法读到历史对象时退出非零。首次尝试的 PowerShell 启动脚本被本机执行策略拒绝，未执行检查。交付版使用 Python 启动 Java，未调整系统策略。

[检查器](ConfigurationCompatibility.java) 用 git show 读取两版已提交的 [Nacos 引导](../../config-examples/nacos-bootstrap.yaml)、[公共与服务样例](../../config-examples/nacos/) 和四份 application.properties。工作区未提交的配置不参与。使用 Spring YamlPropertiesFactoryBean 展平 YAML，Java Properties 读取键值，Spring PropertySourcesPropertyResolver 解析占位符。只提供合成主机输入，按服务级覆盖公共级、公共级覆盖应用默认值合并。普通外置子文件不展开 Spring 占位符，也不打开这些文件。

## 检查结果

在 Windows x64、Java 17、Python 3.11 上退出 0。old 为原部署合并后的键数，三个 Added 分别统计应用默认值、服务 YAML、Properties 示例层新增键，层间有重叠。hostMissing 为逐一移除的旧主机输入数。

```text
PASS package-service old=30 appAdded=0 yamlAdded=0 exampleAdded=0 hostMissing=6
PASS workbench-service old=39 appAdded=10 yamlAdded=2 exampleAdded=8 hostMissing=5
PASS control-service old=72 appAdded=9 yamlAdded=0 exampleAdded=9 hostMissing=1
PASS worker-service old=27 appAdded=9 yamlAdded=0 exampleAdded=9 hostMissing=1
PASS bootstrap, shared defaults, replacement rollback, expected rejections=59
```

原有键和样例值保持一致。对照的 28 个新增应用键中，旧 Data ID 保持原功能时没有新增无条件必填项。只有工作台 YAML 新增场景时间授权和隔离试算开关。其余 26 个由应用默认值兜底，其中 25 个在 Properties 示例中列出，另一个是隔离目录的主机输入。**Properties 示例不参与 YAML 部署自动加载。** 开启新能力时按 [部署说明](../../config-examples/README.md) 把经审核的共享值显式写入服务 Data ID，主机私有项仍由外部提供。

| 范围 | 预期与实测 |
| --- | --- |
| 公共引导 | 无后缀 Data ID、YAML、先公共后服务、禁止自动刷新、重试及缓存关闭均保持。移除任一引导占位输入均解析失败 |
| 包服务 | 无新增项。旧模板已启用路径的六个主机绑定逐一缺失均检出 |
| 工作台 | 旧模板的五个主机输入仍需提供。新增八项授权默认空，隔离试算默认关闭、目录为空。试算启用时拒绝缺目录、相对路径或缺图保存和运行准备。严格告警的合成时间许可拒绝空、绑定不符、重复及错误进度类型 |
| 控制服务 | 保留运行文件绑定。受管运行和采样默认关闭，五组授权及进度为空，采样预算空。合成 START 校验拒绝缺运行开关、无许可、异常 JSON、跨空间、过期、重复主体、租户冲突和操作不符。采样另核执行方、上层开关、预算和分区一致性。资产沿用采集开关和空间，检查库文件、空间冲突和告警时长，缺省 P7D，负值、错误格式及毫秒溢出均拒绝 |
| Worker | 保留准备文件绑定。固定会话和通道默认关闭。容量缺省零，启用后槽位、状态和恢复预算须为正，定时动作允许零。拒绝缺能力、整数越界、无会话先开通道和缺通道参数 |

59 次拒绝由离线检查器断言，含 6 个引导输入、13 个旧路径主机输入、5 个回退残留及 35 个功能前置反例。合成策略按 [受管运行及授权](../../docs/managed-services/README.md) 的选定约束检查。没有调用生产鉴权或创建服务 Bean。

## 回退与边界

- 升级前保留原 Data ID 完整版本和主机变量清单。只补新增项。四服务的合成自定义端口在升级和回退后都保持原值。
- 切换前停新接纳，先核对未结算的命令、许可与持有责任。恢复整份旧 Data ID，撤销新增主机变量，并按原引导重启后复核。仅覆盖同名旧键会留下控制、工作台和 Worker 的新开关或许可，三组反例均检出。
- 旧工作台 YAML 缺少隔离试算开关。新制品配旧 YAML 时，若仍注入 `WORKBENCH_ISOLATED_TRIAL_ENABLED` 为真，开关也会为真。恢复前一并撤销该变量与 `WORKBENCH_ISOLATED_TRIAL_DIRECTORY`。不满足其余条件时仍无法据此判定试算可用。
- 以上只验证配置取值、合成输入和选定的部署前置。未连接 Nacos，未验证真实配置中心优先级、主机文件权限或内容、完整授权结构、真实重启与跨服务接管。库恢复另见 [管理库演练](../management-upgrade/verification.md)。未运行 C104、负载、性能、全量构建、代理或服务栈，未冻结或签收。

## 电量配置增量复核（2026-12-29）

从干净的 `fb75ae56a866cb5208d4696a1f01359fd447d3f7` 接续，检查代码 `738a21df62271dabdcfc3bd77f43c2c274bc2926`。保留上文 M2 基线和旧版 59 项结果。下列版本分别用 git show 读取同一组文件，均与 M2 独立对照。没有合并、切换工作区或复制部署配置。

在仓库根目录串行复跑。省略 `--revision` 沿用 HEAD，按该版本 ManagedRunConfiguration 是否引用 power-channels 选择预期。显式指定下列提交时预期固定，即使应用与示例同时遗漏三键也不能降为旧版检查。

```powershell
$script = 'platform/build-verification/configuration-compatibility/check.py'
$cache = '<缓存根目录>'
foreach ($revision in 'fb75ae56a866cb5208d4696a1f01359fd447d3f7',
                      '099523ee901b5efe80bc9d5b332e1cbd87d78f29',
                      'f1044efad04e52d022714a4392234d278ece6e1e') {
    python -I -B $script --cache $cache --revision $revision
    if ($LASTEXITCODE -ne 0) { throw 'Offline configuration verification failed' }
}
```

| 本次输入 | 应用新增键 | YAML 新增键 | Properties 示例新增键 | 预期拒绝实得 | 退出码 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 旧命令，检查时 HEAD 为 fb75ae56 | 28 | 2 | 26 | 59 | 0 |
| 固定 fb75ae56 | 28 | 2 | 26 | 59 | 0 |
| 固定 099523ee | 31 | 2 | 29 | 80 | 0 |
| 固定 f1044efa | 31 | 2 | 29 | 80 | 0 |

两份增量版本中，控制服务的 `gewu.managed-runs.power-channels` 及工作台的 `gewu.graph-workbench.power-source-grants`、`gewu.graph-workbench.power-publications` 都在各自应用属性和 Properties 示例中显式声明为 `[]`。服务 YAML 无需补键即可沿用应用空数组。M2 原 YAML、保留自定义端口的升级配置、整份替换后的旧 Data ID 均未产生默认授权记录。

每键另测七个拒绝反例，共 21 项。分别移除应用声明、移除示例声明、单改示例、两边同时填入非空数组、只覆盖旧键留下新值、整份替换后留有高优先级同名值、合成 Spring 占位符仍取到残留变量。清除覆盖后再查空数组。哨兵仅用于检测配置残留，未作为有效许可使用。

告警 `delivery` 是既有 `gewu.managed-runs.alarm-markers` 审批记录内的可选字段，未计作新增顶层键。检查只覆盖配置声明、占位符和覆盖顺序，未测试真实 Nacos、运行身份、告警交付、电量通道接管、业务准入或执行效果。未运行 Maven 或任何服务，未冻结签收。
