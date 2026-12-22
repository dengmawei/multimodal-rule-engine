# F1 来源目录与实时来源验收记录

[任务 #42](https://github.com/dengmawei/multimodal-rule-engine/issues/42) · [接口、权限矩阵和样本](README.md) · [构建与独立复测摘录](verification.txt)

2026-12-22 北京时间，Windows 11 x64，Temurin 17.0.19，Maven 3.9.10，Python 3.11.9，openpyxl 3.1.5。受测提交 [bb867db](https://github.com/dengmawei/multimodal-rule-engine/commit/bb867db5f5fe4b45c4432ac1f2fe30215751410c)，基于 `0188f79`。仅使用合成数据和临时回环凭据。无外部平台账号或生产数据。

## 复跑

从 `platform` 运行。Maven 离线复跑需已缓存依赖。Python 脚本自动绑定回环随机端口，使用 HTTP 客户端实际请求，未收到响应或状态不符均会失败。文件转换与单独启动对端的命令见[接口说明](README.md)。

```powershell
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US'
mvn.cmd -o -B -ntp -pl contract-json -am verify
python -X utf8 build-support/local-integration/test_source_catalog.py -v
python -X utf8 build-support/local-integration/test_pump_reference.py -v
mvn.cmd -o -B -ntp verify
```

## 对照结果

| 输入与独立预期 | 观测 |
| --- | --- |
| 本地目录版本 3，2 台设备各 2 点 | Excel、CSV 表头及 4 行共 55 个单元格相同，两个文件各转换为 2 页，与固定 JSON 逐字段一致。跨空间、混版和真实业务配对清单均拒绝 |
| 混合目录版本 7，3 台设备各 2 点 | HTTP 取 1、2、3，得到 D001～D003 各 inlet、outlet。同版重读第 1 页内容一致，重复序列 1、1、2、3 最终仍为 6 个点 |
| 缺页、错页、版本变化 | HTTP 注入 1、3，与断页清单一致。Java 缺首、中、尾页均报 PAGE_GAP，重复页改名报 PAGE_CONFLICT。版本或总数变化报 SNAPSHOT_CHANGED，均无可发布快照 |
| 空目录版本 8 与失败分开 | HTTP 200，第 1 页总数和数组长度均为 0。独立只读候选不修改旧快照。第 2 页暂不可用返回 503，未作为空页 |
| 临时凭据只读 plant-a 的指定外部来源 | 无凭据及错凭据 401，越空间及越来源 403，写入 405，续页漏版本、越界或参数重复 400，旧版本 409。逐个核对固定错误体，无目录字段 |
| 同码同位置、不同来源 | 两个 D001 在分区 0 位置 100 的入口和出口分别为 0.40 / 1.10 与 0.50 / 1.38 MPa。设备键、点键、采样身份彼此隔离，交叉解析绑定失败 |
| 原文重读、换版与重建 | 重读 100 读数一致，101 同值新样本，102 破损原文可往返且解析失败。解析修订改变保留原始位置与点键。更换主题实例后即使位置同为 100，旧流拒绝，新流产生不同身份 |

[Java 测试](../../contract-json/src/test/java/io/gewu/platform/json/SourceCatalogJsonCodecTest.java)对照固定文件与手写预期。[独立测试](../../build-support/local-integration/test_source_catalog.py)从回环 HTTP、CSV 和 Excel 分别取数，不调用 Java 组装逻辑。两侧共用固定页，无引擎输出回填。上述结果与预期一致。

全量离线 verify 在 `f8b88ca` 加本次生产代码和首批 6 项来源测试时启动。20 个模块完成，Surefire 765 项、Failsafe 7 项通过，均无跳过。运行期间快进至 `0188f79`，引入 #40 的独立 Python 样本和说明，设备示例从 P001 等改为 D001 等，补入换版隔离和非法位点测试。生产 Java 代码未再变动。

`bb867db` 单独复跑前 3 条命令。契约及依赖 73 项通过，含来源 8 项。文件与回环 6 项、泵样本回归 12 项均通过。分次执行的重叠用例不累加。

## 影响与交接

- 变更限定在公共契约、JSON 白名单、新增测试及本地联调工具。沿用原有数据流、点字段和读数编解码，不调整生产服务、数据库、配置、既有绑定或前端。
- C37 使用完整 `PointKey` 做一级映射，提交前复核版本和授权，断页保留旧数据。C40 按 `Offset` 处理原文备份，另验同位置异内容冲突、持久化和恢复。C60 使用两份 `stream.json` 和损坏原文验证解析与诊断。FE02 使用两种字段布局、0.40 入口压力和错误响应联调，接收与备份状态需单独取证。
- 仅覆盖受控回环对端、文件和离线 Kafka 报文。未连接真实外部平台、Kafka、数据库或代理，未运行浏览器、原生 Excel、生产授权与删除流程。主题重建通过更换实例 ID 模拟。回环令牌不代表生产身份系统。
