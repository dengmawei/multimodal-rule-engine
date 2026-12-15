# WP09-T02 有序时间接入检查点

已交付有限时间接入。单一固定来源的分片在原 RunSpec 下登记，业务 DATA 与 W、IDLE、RESUME、END 在同一 Lane 序列内接纳。运行行、来源身份、依赖修订、原始材料、接纳游标和最小审计一并约束重复写入。接纳回执可在服务进程更换后按 deliveryId 查回。

控制面入口位于 `/api/control/spaces/{space}/sample-starts/{requestId}/time-input`。POST 登记依赖，GET 查询进度，POST `/records` 进入同一有序责任链，GET `/records/{deliveryId}` 查原回执。启用前应用 [V017](../../platform/control-service/src/main/resources/db/migration/V017__task_time_input.sql)，在控制服务的 Nacos YAML 启用 `gewu.time-input.enabled`。该入口沿用隔离测试身份和固定计划；每 Lane 的 256 条有限材料上限包含控制记录。门 B 的持续分段在 T07。

接纳与结算分别推进。活动分片未提供已结算的进度会阻塞整体水位线，全空闲保留最后一个有限 W，恢复后水位线不倒退。T03 使用接入层的同事务预检与结算接口，由执行帧驱动实际结算。

工程落点与项目经理检查点 §4 的表名示意有一处差异。旧样本入箱以数据位置推进，新 profile 的同一 Lane 还包含控制位置。本轮用 V017 的时间接入表保管固定依赖、Lane 及原始信封，和原接纳共用控制服务的运行父锁、授权、事务及审计，旧样本表和位置语义兼容原运行。T03 从该持久接纳层结算。

## 独立复测

JDK 17。在独立的 `platform` 构建副本执行，避免覆盖演示使用中的 JAR。连接文件从仓库外提供，测试固定使用已授权的 MySQL 数据库；计划采用 T01 真实 Planner 生成的点样本冻结计划。

```powershell
$fixture = '<原工作区绝对路径>\platform\evidence\wp09\t01\point-plan-after.json'
& 'C:\example\tools\apache-maven-3.9.10\bin\mvn.cmd' -B -ntp -o -pl control-service -am -Pcontrol-external '-Dtest=InputProgressTest,SampleIngressTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dit.test=TimeInputExternalIT' '-Dt02.connections=C:\example\config\wp01-t02\connections.properties' "-Dtime.input.plan=$fixture" verify
```

实际构建及 MySQL 日志〔本地归档〕中 6 项定向测试和 1 项真实数据库测试通过。真实库验证包含缺口拒绝、同身份异内容冲突、同采样跨位置拒绝、权限拒绝、未收到回执时用新 JVM 查回原记录、取消后阻止继续接纳和释放未履行责任。该进程复验直接调用生产存储；控制面的完整 HTTP、外部工业连接器和多阶段进度传播分别在后续联验。A07-S3-01、A08-S3-01 的接纳路径，对应 E03/E04；A10-S3-02/03 的推进规则已做定向验证。

首次真库执行发现依赖指纹使用了不在公共编解码闭集的内部记录。修复为按固定顺序编码公共身份与序号，使用同一冻结计划及真实库复跑通过。最初失败证据〔本地归档〕

QA 另用打包后的控制服务和真实 MySQL 验证了 HTTP 接管与服务进程重启。原进程退出后，新进程查回同一原始回执并补齐缺口，随后从数据库验出原始材料摘要与接管审计都保持一致。该验证使用回环地址上的鉴权与计划夹具。 独立复测证据与命令〔本地归档〕

2026-12-04 补齐控制面取件。首个 JVM 只接纳 DATA、W 并退出，新的执行协调者只拿空间及原请求身份，从 MySQL 找到 Lane 下一位置、重建原始信封并按设备键核对有效 Unit。随后推进 W 到 60 秒。实际提交许可、捕获和 T04 承接见 取件及提交交付说明〔本地归档〕。
