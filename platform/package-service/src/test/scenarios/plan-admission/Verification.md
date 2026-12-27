# 目录、对象与计划联验记录 · #153

2026-12-27，北京时间。分支 `dengmawei/m3-c87-plan-admission`。[复跑步骤与消费方接口](README.md) · [原任务首次交付](../../../../../execution-plan/OperatorAdmissionVerification.md) · [正反输入](../../../../../execution-plan/src/test/resources/operator-admission/v1/) · [本次脱敏输出](result.txt)

## 候选与环境

- 原分支 `342b9c9465666228562ed3d4180939a54e4e7ec1` 与指定主线 `fea59ddb1da4c3a4efe5d4c1932c99a5e7363b80` 在本工作区正常合并为 `9ff94fb1bbf1a2009430822747810d2130e013ae`，树 `cbc7c6c723213ac945588635fdc595118cb074b5` 与预合一致。实现与探针 `f9291b100a7ce961ad54555c0aaa422edbd2aebc`，探针反例修正 `6f41ac97d5b3fca190706e902bde242e0026afc1`。本次证据独立提交。主线尚无本次集成提交。
- 直接前置沿用同一候选内的 C77 `f05d052`（旧包与受管能力）、C79 `c9d2be8`（分区）、C80 `888911a`（资产 HTTP）、C76 `04bd3a4`（Plan 消息）。本轮另消费 C88 `e6b45cb` 的发行包及输入契约。
- Windows 11 amd64，Temurin 17.0.19，Maven 3.9.10，Python 3.11.9，PyMySQL 1.2.4，minio 客户端 7.2.20。MySQL 8.0.46 程序 SHA-256 为 `47ffd2c32f36e5cb79f78bed0ff5272d7559c383f88c43c753470d5a5dfbe8a0`，本机 MinIO 程序 SHA-256 为 `a1a0d03a5152b83577e1f6590eafaefb4a98112c55d5c99077a3f2654f882b95`。只用程序，新卷、新身份、新库、新版本桶。应用版本 0.1.0-SNAPSHOT，t02-isolated-test，配置由 run.py 生成，无部署配置变更。
- 包库 20 次迁移、25 表，控制库 45 次、75 表，工作台库 7 次、15 表，资产库 10 次、26 表。空库权限回归 24 次拒绝，工作台库仅做建库检查。包格式 1.1-candidate，计量资源格式 1，页面协议 v2。测试目标每阶段一个分区，预算 32768 字节和 128 个动作，每成员分配 16384 字节和 64 个动作，显式 STABLE。

## 预期与实测

| 验收点 | 实测与定位 |
|---|---|
| 已安装原件应与最新版分离 | 三包均安装至 AVAILABLE，目录代次 2。逐个按 versionId 回读并对照上传 SHA-256，再将每个键的最新版换成非 ZIP，随后旧周期、新差值、测试端口全部规划成功。两个发行包的固定 SHA-256 见输出，差值重建包逐字节相同 |
| 资产精确读取与权限 | 上传计量 v1、日历 v3 和 v4 后，仍可按原版读回 line v3。三份正文与授权空间的样本逐字段相符，无权账号读取均为 403 ACCESS_DENIED |
| 两阶段绑定 | 7 节点各 2 次规划，另有 1 次错误发现摘要。按请求原文校验回执，调换验证尝试的单测得到 DISCOVERY_DIGEST_MISMATCH。逐组对账 15 次数据库读取与安装依据，15 个读取及同标识的 PLANNING 引用均释放 |
| 权限、代次、包摘要 | 缺委托 403 FORBIDDEN，过期代次 409 CATALOG_GENERATION_CONFLICT，未受信摘要 403 PLUGIN_NOT_TRUSTED，受信未安装摘要 404 CATALOG_NOT_FOUND，拿旧包摘要冒充差值包 409 OPERATOR_TYPE_MISMATCH。均未产生新的读取。准入单测另对请求摘要正确但包被替换的情形返回 PACKAGE_DIGEST_MISMATCH，定位 /nodes/source/packageDigest |
| 篡改请求或发现结果 | 对两次实际请求分别追加空格，得到 DISCOVERY_PROOF_MISMATCH 与 RESOLUTION_PROOF_MISMATCH，均指 /nodes/delta/requestDigest。用错误发现摘要重新调用解析，得到 PLANNING_DISCOVERY_CHANGED，指 /nodes/delta/discoveryDigest |
| 正向计划 | inlet → periodic 保留原定时入口，每键 1 个动作。counter → delta → shift 通过，差值每键 16384 字节，班次每键 1024 字节，白班按 M11、M12 覆盖 A、B，Plan 经页面协议往返一致 |
| 缺组合、越界成员 | MANAGED_COMBINATION_MISSING 指 /nodes/delta/requiredCapabilities，M15 方向不符得到 METER_KEY_OUT_OF_SCOPE，指 /stages/delta/members/M15 |
| 计量、日历被替换或授权失效 | RESOURCE_DIGEST_MISMATCH 分别指 /nodes/delta/config/scopeId 和 /nodes/shift/config/window/calendar/resourceId。缺失精确版或撤销授权分别得到 METERING_VERSION_MISSING 和 SCOPE_DENIED，指 /nodes/delta/config/scopeVersion |
| 总分表同时求和、同宽错窗 | M01 加 M11 得到 INCLUDED_METER，指 /nodes/overlap/config/metering/selected/0。关联错开一分钟得到 WINDOW_START_MISMATCH，指 /nodes/join/config/window/startMillis |

## 复测与失败记录

- 合并后首次 `mvn -o -f platform/pom.xml verify` 通过 24 模块、1106 项。新增请求绑定和时钟校验后定向测试 9 项通过，随后补充表计授权与规范正文单测。
- 首轮回环完成 15 次读取及材料释放，5 个自建进程均已结束，但 MinIO 长路径导致退出时 WinError 145，整轮失败。按本轮精确目录和文件清单清理残留并确认路径不存在。改用仓库已有的扩展路径临时卷管理，再跑成功并核对目录消失。
- 一轮 Maven 复测与探针编译同时访问 planning-runtime 的 operator-sdk JAR，Windows 文件占用导致 plugin-verifier 在 copy-dependencies 阶段失败，下游跳过。改为串行完整复跑，无跳过参数，未改测试门槛。
- 最终完整 `mvn -o -f platform/pom.xml verify` 于 16:33:51 成功，10 分 24 秒，24 模块，按 Maven 单元与集成测试汇总行合计 1109 项，失败、错误、跳过均为 0。execution-plan 55（其中准入 10、分区规划 7、分区冻结 4），package-service 221（其中受管包服务 4、包规划 11），workbench-service 177（其中图语义 14、包规划客户端 5），asset-service 27，control-service 188，worker-service 143，measurement-change 14，build-verification 65。以上为构建回归，外部持久化另按下述脚本验证。
- 全量构建后的首次加严联验中，探针对未受信摘要预期 404，实测 HTTP 403，整轮失败，子进程和临时卷已回收。复核 InstalledNodePlanner.prepare 在 store.acquire 前先调用 requireTrusted，将未受信摘要和受信未安装摘要拆为两项精确断言，保留目录 404 校验。仅修改 Maven 外部探针，生产代码与 Maven 测试无变化。
- 修正探针后最终联验在全量构建后单独运行，使用独立新卷。脚本退出码为 0，回收本轮 5 个进程并确认临时卷已删除。只留摘要和业务判定，不提交临时身份、服务日志、原始 RPC 或对象数据。

## 未签范围

本轮实际运行包服务目录、对象读取、隔离 JVM 规划、资产服务端点、准入编译与逻辑分区。测试宿主显式提供图、阶段、目标能力及成员，输入、班次和错窗关联使用测试包。未执行真实窗口计算、恢复、故障注入或容量压测。生产工作台及浏览器未接入。C101 仍需保留两阶段原文并接同次服务端编译，FE19 仍需联合核对字段定位、过期编辑和页面错误映射。待同候选跨模块联调及合入后主线回归，不能据此关闭议题。
