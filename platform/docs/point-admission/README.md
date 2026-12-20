# 均温计划预览与两次准入

[工单 #17](https://github.com/dengmawei/multimodal-rule-engine/issues/17) · [冻结计划原文](frozen.json) · [四包规划清单](../../config-examples/graph-temperature-profile.json.example) · [原有离线基线](../group-temperature-plan.md)

## C12 · 预览与准入记录

在规则编排页查看「执行计划与诊断」。本次样例由四个 1.0.0 算子的 Planner 编译，使用 plant-a 的 G1 快照 R1。来源为 topic-instance-7 的 pump-temperature R1，解析 R3，测点 properties.de。输入和关联固定同一份快照摘要。端口依次为 reading → sample、members → collection、average → result。P101、P102 各取最新值，分母 2，逐泵等权。全员采样年龄均在 [0, 15000) 毫秒内时，每次新采样触发计算，V3 逐次送往目标 A 的绑定 R7。

保存后分别点「发布检查」「启动检查」。每次请求只带 graphId、graphRevision、planFingerprint 三项，调用 `POST /api/control/spaces/{space}/sample-starts/admission/{PUBLISH|START}`。服务检查当前身份、原图引用、已上架精确包和验证尝试，重新编译并比对整个冻结计划。目标授予只进入结果节点。资产服务比较当前目录和冻结快照，控制服务核对固定 Worker 的身份、SDK 摘要、能力与命令余量。结果不写运行记录，也不预留资源。启动准备及等待后重试仍须重新检查。

| 对同一预览的后续操作 | 实测判定 | 影响与处理 |
| --- | --- | --- |
| 有权限和能力，空位 0，先检查发布 | PUBLISHABLE | 吞吐未知仅提示，未启动 |
| 增加未绑定的 P103，检查启动 | MEMBERS_CHANGED | 新增、缺绑、绑定变化均含 P103，定位 input、associate、mean、output。原分母仍为 2 |
| 恢复原范围，移除 KEYED_STATE_V1，空位仍为 0 | CAPABILITY_MISSING | 阻断关联节点，未固定运行或获取 RUN 引用 |
| 撤销 Worker 授权 | SCOPE_DENIED | 阻断，拒绝回执无成员清单 |
| SDK 摘要变化 | SDK_MISMATCH | 阻断，重新核对部署版本 |
| 条件恢复，仅无空位 | WAITING_CAPACITY | 等候后重新检查 |
| 余量 1，吞吐仍未知 | STARTABLE，trafficWarning 为 true | 通过本次准入检查，未派发任务 |

变更成员或绑定后需重新选点、编译、保存并确认范围。当前 1.0.0 关联包只支持两泵，增加第三泵时还需审批支持三泵的包、状态上限和配置。不能靠点击重试采纳新分母。旧版运行的引用和解释保持不变。

Chrome HTTP 样本截图见[计划和包版本](preview.png)、[成员变化](members.png)、[能力不足](CAPABILITY_MISSING.png)、[失权](SCOPE_DENIED.png)、[资源等待](WAITING_CAPACITY.png)和[吞吐未知](STARTABLE.png)。

## C13 · 有效期与授权结果

选择成员关联，修改「有效期（秒）」并移开焦点。按毫秒保留原值，服务按精确十进制值判断。样例批准 15 秒，包 schema 仍要求精确的 15000 毫秒。

| 输入 | 编译结果 | 诊断定位 |
| --- | --- | --- |
| 0 秒 | VALIDITY_INVALID | 关联节点 sample / validForMillis |
| 15 秒 | 四节点规划成功，三条交换，冻结读回一致 | 规范编码 1.5E+4，分母 2 |
| 90 秒 | VALIDITY_SCOPE_DENIED | 关联节点 sample / validForMillis |
| 15 秒，缺目标授权或授权修订不符 | TARGET_SCOPE_DENIED | 结果节点 result / targets |

## 复跑与证据边界

在 Windows、Java 17.0.19、Maven 3.9.10、Node 24.14.1 和 Chrome 159 上复跑。以 d02988f 为基线，全量 Maven verify 通过 20 个模块、735 项测试。同步 dafa6db 后复测工作台、控制服务、Worker 及其依赖，13 个模块、435 项测试通过，重新生成的计划与归档正文一致。工作台生产构建、105 项单元测试及 100 项 Chrome 用例通过。

在仓库根目录执行以下命令。工作台测试生成 `platform/workbench-service/target/temperature-admission.json`。控制测试独立检查归档正文的 SHA-256 摘要，并调用发布检查、启动检查和运行准备。Chrome 使用 HTTP 样本验证交互与节点定位。

~~~powershell
mvn.cmd -B -ntp -f platform/pom.xml verify
Set-Location platform/workbench-ui
npm.cmd ci
npm.cmd test
npm.cmd run build
npm.cmd run test:browser
~~~

[工作台测试](../../workbench-service/src/test/java/io/gewu/platform/workbench/graph/application/GraphPointBindingsTest.java)使用实际算子规划器和资产契约文件，目录代次 2、验证尝试 approved 和连接器描述摘要为测试材料。[准入判定](../../workbench-service/src/test/java/io/gewu/platform/workbench/graph/temperature/PointAdmissionTest.java)覆盖两个时刻的条件组合。[控制测试](../../control-service/src/test/java/io/gewu/platform/control/PointAdmissionServiceTest.java)以测试替身提供资产、包、存储与 Worker 的证据。[工作台浏览器测试](../../workbench-ui/tests/browser/graph-temperature.spec.mjs)覆盖授权拒绝、成员变化、资源等待和修改后旧结果失效。

如需另存截图，在工作台目录将 `GRAPH_EVIDENCE` 设为仓库外的空目录，再执行 `npm.cmd run test:browser -- graph-temperature.spec.mjs -g 均温计划`。

这些记录不证明真实 MySQL、MinIO、Nacos、代理或常驻 Worker 的联合运行。正式环境需按[配置说明](../../config-examples/README.md)替换离线审批材料，使用已核验的 Worker。发布版本持有和运行生命周期由 [#24](https://github.com/dengmawei/multimodal-rule-engine/issues/24) 承接，原有执行器兼容检查继续生效。
