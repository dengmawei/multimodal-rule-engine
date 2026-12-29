# POWER 分钟积分终点图样 · #179

原审计图保留唯一终点 `{"nodeId":"integral","portId":"out","mode":"DISCARD_AUDITED"}` 和空的 `scenarioPlan.targets`。保存和读取都不从目录补写目标。

新修订沿用来源、积分节点和边。在 graphJson 中把 terminals **替换**为下列数组，在 editorStateJson 中同步保存唯一的 scenarioPlan.targets。该样例的摘要为占位值，不能作为授权。资源定位取当前空间 OutputTargets 的 HTTP 目录，摘要按 OutputTargets.resolve 生成，必须与绑定修订、原图、组、成员和发布授权一起重新核验。地址和凭据均不得进入图。

```json
[{"nodeId":"integral","portId":"out","mode":"HTTP_RECEIPT","targetId":"energy","bindingRevision":"7","resourceDigest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]
```

```json
[{"id":"energy","bindingRevision":"7"}]
```

共享契约为 `ExecutionPlan.TerminalSpec(output, mode, receipt)`，其中 `receipt` 为 `ExecutionPlan.HttpReceipt(Identity targetId, Revision bindingRevision, PackageDigest resourceDigest)`。旧两参构造器保留，审计终点不序列化 receipt。HTTP 计划存储格式为 `execution-plan-storage-power-http-v1`，仍是独立的两阶段原图。试算不得把终点解释为外发许可或产生真实交付。

## 服务端选择与回读

工作台以 `/api/workbench/spaces/{space}` 为前缀。GET `/output-targets` 返回本空间已授权目录数组。以下为测试目录的完整单项，保留成员顺序。fields 描述完整事件的原载荷及 quality，精确契约由 POWER 固定，quality 为 GOOD 或 UNKNOWN，full 和 reason 允许显式空值。不能删去未知质量或用默认值补空。

```json
{"id":"energy","spaceId":"plant","objectId":"U01","bindingRevision":"7","kind":"HTTP",
 "memberIds":["P101","P102"],"fields":{
 "field":{"type":"STRING"},"direction":{"type":"STRING"},"start":{"type":"TIMESTAMP"},
 "end":{"type":"TIMESTAMP"},"sampleId":{"type":"STRING"},"sampleTime":{"type":"TIMESTAMP"},
 "validUntil":{"type":"TIMESTAMP"},"coveredMillis":{"type":"INT64"},"missingMillis":{"type":"INT64"},
 "quality":{"type":"STRING"},"reason":{"type":"STRING"},"area":{"type":"DECIMAL:38:6","unit":"kW*ms"},
 "confirmed":{"type":"DECIMAL:30:6","unit":"kWh"},"full":{"type":"DECIMAL:30:6","unit":"kWh"}}}
```

POST `/graphs/{graph}/scenario-forms` 保留 saveId、expectedRevision、title、selection、packages、template 六字段。仅 POWER 选择 HTTP 时增加 `"powerTarget":{"id":"energy","bindingRevision":"7"}`。不选时省略第七字段。服务端检查组、成员、来源与目标字段、单位和绑定。撤权或错组返回 403 POWER_TARGET_UNAPPROVED，已获权目标错版返回 409 POWER_TARGET_VERSION_CHANGED。多余字段或空选择拒绝。

响应含 diagnostics 和 edit。该样本的 edit.graphJson 中唯一终点为

```json
{"bindingRevision":"7","mode":"HTTP_RECEIPT","nodeId":"integral","portId":"out","resourceDigest":"sha256:4828471fc3870e940da15cb86499b653c0461761a4fc4d39af6dfcfd038d7994","targetId":"energy"}
```

edit.editorStateJson 的 scenarioPlan.targets 同上。终点由服务端生成，浏览器不计算摘要。建图默认半小时保持不变，保存前显式设置原积分参数为一分钟及授权有效期。POST `/graphs/{graph}/saves` 提交 edit 的五字段，GET `/graphs/{graph}/revisions/{revision}` 回读 graphJson 和 editorStateJson。建图后目录漂移会阻断预检和保存，发布另查当前目录、原图摘要和原修订授权。
