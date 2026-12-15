# 多频率网格对齐与显式补齐

此示例包含七个可独立打包的算子类型。设备测量入口使用摄氏度和设备键，机组结果按机组键捕获。网格采样、前值补齐和机组关联使用各自的托管状态。固定关系按计划冻结，设备归属节点声明机组键，由平台阶段交换执行重分区。

| 节点 | 输入 → 输出 | 责任 |
| --- | --- | --- |
| `grid-measurement-source` | 外部有限来源 → `measurement` | 接入摄氏温度与质量。 |
| `grid-sample` | `measurement` → `grid-sampled-slot` | 在 `t < W` 或有界终点封闭后，每设备每槽输出原值或缺失。 |
| `grid-gap-fill` | `grid-sampled-slot` → `grid-filled-slot` | HOLD 仅使用最近未过期的原始 GOOD 锚点。坏值保留缺失原因，合成槽不改锚点。 |
| `grid-relation` | `grid-filled-slot` → `grid-related-slot` | 查固定关系，保留 `deviceId` 并输出 `groupId`。 |
| `grid-aligned-join` | `grid-related-slot` → `grid-group-point` | 按机组和网格时刻等待两个显式成员槽，保留成员数据、质量和来源。 |
| `grid-temperature-metric` | `grid-group-point` → `grid-temperature-metric` | 允许合成且两成员有效时求均值，输出合成人数和固定分母。 |
| `grid-metric-capture` | `grid-temperature-metric` → 平台连接器 | 捕获业务结果及质量证据。 |

`GridSample`、`GapFill`、`GridRelation`、`AlignedJoin` 使用一致的 `gridId`、`originMillis`、`stepMillis`、`startMillis`、`endMillis`、`relationId`。时间参数为绝对 Unix 毫秒。当前算子包最多支持 16 个槽，每个固定机组包含两个不同设备。槽数上界为单轮 32 KiB 输出保留足够空间。缺失设备的显式槽需要宿主依据固定成员建立初始责任，收到该设备的授权进度或终结后才会输出。槽时刻在半开分析区间内。输入在同设备同刻冲突时，按原始事件身份的字节顺序选末条。默认原锚点有效期为 15 秒，恰好 15 秒时过期。

有界终结补发的槽仍携带原 `gridTime`，事件 `eventTime` 使用平台确认的终结发布时间。结果身份由网格、业务键和槽时刻确定。运行中间恢复仍需保留游标、按槽暂存的原始采样、原锚点和已结算机组槽。

在仓库根目录构建并打包。

```powershell
mvn -f platform/pom.xml -pl operator-examples/grid-alignment -am package
python platform/operator-examples/grid-alignment/package-operators.py
```

包位于 `target/packages`。每个 ZIP 包含普通 JAR、唯一算子类型、显式入口、配置 Schema 和独立的配置页面。`GridAlignmentTest` 覆盖 SDK 调用及公共线协议，服务安装、实际计划、持久交换、Worker 接管和浏览器验证由端到端验收执行。
