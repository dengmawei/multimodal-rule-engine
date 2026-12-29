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
