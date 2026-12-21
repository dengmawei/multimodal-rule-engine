# 工作台联合复核

2026-12-21，北京时间。技术复核人 Codex，候选 `31aa572`。[构建及浏览器逐项记录](build.txt)中的序号只对应本轮。在 Windows Chrome 159 中用临时 reviewer 经独占回环 Nginx 操作 Vue 生产包。编辑、只读、断流及乱序等浏览器样本另列。所有页面共用同一份[生产构建](artifacts.json)。本轮增加验收驱动，未更改界面或生产接口。

## 从采集目录返回原行

[完整操作录像](normal/binding.webm) · [登记和拒绝回执](normal/register.json) · [资产快照及来源](normal/results.json)

| 操作 | 期望与实测 |
| --- | --- |
| 先筛选 D1，选 cp1nde，再筛选 P101 | [用途不符](normal/mismatch.png)。字段为 properties.nde，单位和类型相同也不能绑定为驱动端。没有绑定按钮。返回仍选中 cp1nde |
| 改选 cp1de，打开确认后取消 | [弹窗](normal/confirm.png)列出 D1、properties.de、cp1de → bp101de、P101。勾选用途前不能确认。取消后显示未绑定，返回仍保留 D1 和 cp1de。错误与取消合计 0 次资产写请求 |
| 再次进入并确认两泵 | [D1 返回](normal/return-1.png)和 [D2 返回](normal/return-2.png)均保留筛选与高亮选项。独立读回 G1 的 R1，两条绑定均为修订 1，分别对应 P101 和 P102 |

**项目负责人已复核，通过。** 2026-12-21，负责人在本次交付会话中明确确认筛选、确认、取消和返回的评审结论。此结论供 [FE02-E #31](https://github.com/dengmawei/multimodal-rule-engine/issues/31) 和[第二批首次实机评审 #38](https://github.com/dengmawei/multimodal-rule-engine/issues/38) 共用，范围限于上述工作台操作。

技术复核中，390×844 下字段、单位、来源、用途错误及确认框均可辨认，长来源标识换行，底栏未遮挡返回和确认按钮。采集目录与实例分别用[采集点列表](../../workbench-ui/src/acquisition/PointDirectory.vue)和[资产列表](../../workbench-ui/src/assets/AssetPanel.vue)调用同一个 [ObjectList](../../workbench-ui/src/shared/ObjectList.vue)。公共层只转交选项，资产页判定用途，服务核实写入。

## 首页与正式运行

[页面定位记录](expiryRefill/monitor-home.json) · [Kafka 输入、运行帧和 A 实效](expiryRefill/results.json)

1. 15,000 ms 时 P102 到期。390×844 的[首页](expiryRefill/home-wait.png)显示等待 P102，点击后[诊断](expiryRefill/home-detail.png)选中成员关联节点。地址的空间、图、运行、范围、版本、机组、节点和事件均与代理回读一致，观测时间为 07:19:20.650514700 UTC。
2. 浏览器完成定位后驱动才发 107。第 16 秒 D2.de 更新为 42，与 P101 保留的 32 得到 37 ℃。同一实例 `run-be2e5e7a-c137-47c9-87b1-12c420d6aa97` 继续运行。[详情](expiryRefill/home-expired.png)提示原事件失效，计算正常。[返回首页](expiryRefill/home-return.png)显示新事件，仍指向 V3。页面读到的事件与控制端第 6 帧观测相同。
3. 再进详情并刷新，凭据为空。重新认证后仍定位新事件。退出并后退，[登录页](expiryRefill/signed-out.png)没有空间值、运行实例或监控内容。此操作结束浏览器会话，不撤销服务端测试账户。

## 前端逐项对照

| 任务 | 本轮核验和沿用的专项凭据 |
| --- | --- |
| [FE01 #30](https://github.com/dengmawei/multimodal-rule-engine/issues/30) | A、C 用例 95～100 覆盖六入口、三布局、三主题、两档密度、刷新和焦点。B、D 用例 101～103 覆盖拒绝、换空间和旧响应。沿用 [adda640 双空间实测与直达](../workspace-shell/README.md)的同名规则、撤权、跨空间和只读写入 403。候选另经真实代理验证上面的刷新与退出。通用订阅迟到仅在回调样本验证 |
| [FE02 #31](https://github.com/dengmawei/multimodal-rule-engine/issues/31) | A～D 用例 70～80 覆盖空态、乱序、继承、诊断和查证。E 用例 1～20 加上本轮绑定往返。历史快照和 P103 差异另见 [FE05 真实回查](../asset-workbench/README.md) |
| [FE03 #32](https://github.com/dengmawei/multimodal-rule-engine/issues/32) | A 用例 37～38 编辑与只读空态。B 用例 39～44 保留未保存输入并比较修订，沿用 [90af5dd 真实双窗口](../workbench-home/README.md)的修订 4→5 与原请求查证。自 c1bad22 合入后首页、会话和 App.vue 源文件未变。C 见本轮实机定位。D 用例 45～46 覆盖收藏、标时快照、断流和失权，未启用跨终端同步 |
| [FE04 #33](https://github.com/dengmawei/multimodal-rule-engine/issues/33) 和 [FE05 #34](https://github.com/dengmawei/multimodal-rule-engine/issues/34) | 真实预览和登记两台设备四点，重复请求相同，冲突 409。双泵绑定见录像。补绑后原稿重查另见[计划与补绑](../point-workbench/README.md) |
| [FE06 #35](https://github.com/dengmawei/multimodal-rule-engine/issues/35) 和 [FE07 #36](https://github.com/dengmawei/multimodal-rule-engine/issues/36) | [空白画布录像](normal/commission.mp4)和[草稿、试算与发布](normal/commission.json)核对四包身份、三条边、试算及发布后再启动。草稿冲突和保存响应丢失沿用[双窗口证据](../graph-workspace/README.md) |
| [FE08 #37](https://github.com/dengmawei/multimodal-rule-engine/issues/37) | [目标回执](normal/monitor-103-receipts.png)核对效果、尝试、正文摘要和确认。移动端选择节点，返回总览，按图查询并再次进入同一运行。缺员和恢复详见本页，版本与故障路径见[验收单](README.md) |

## 本轮五档视口

为保存对照，另开录像及截图重跑 workspace、assets 和 home 三组共 30 项，全部通过。计入原 103 项范围。表中前四项为 Chrome 加载候选 Vue 源码和 HTTP 样本，末列为同一真实运行的代理截图。各档无整页横向溢出。

| 视口 | 端口与焦点 | 采集目录原行 | P103 缺绑 | 首页节点 | 代理监控 |
| --- | --- | --- | --- | --- | --- |
| 1920×1080 | [画布](browser/graph-1920.png) | [返回](browser/return-1920.png) | [差异](browser/compare-1920.png) | [收藏](browser/home-1920.png) | [运行](normal/run-1920.png) |
| 1440×900 | [画布](browser/graph-1440.png) | [返回](browser/return-1440.png) | [差异](browser/compare-1440.png) | [收藏](browser/home-1440.png) | [运行](normal/run-1440.png) |
| 1366×768 | [画布](browser/graph-1366.png) | [返回](browser/return-1366.png) | [差异](browser/compare-1366.png) | [收藏](browser/home-1366.png) | [运行](normal/run-1366.png) |
| 1038×617 | [画布](browser/graph-1038.png) | [返回](browser/return-1038.png) | [差异](browser/compare-1038.png) | [收藏](browser/home-1038.png) | [运行](normal/run-1038.png) |
| 390×844 | [画布](browser/graph-390.png) | [返回](browser/return-390.png) | [差异](browser/compare-390.png) | [收藏](browser/home-390.png) | [运行](normal/run-390.png) |

[六入口与外观切换录像](browser/navigation.webm) · [默认混合主题紧凑](browser/mixed-compact.png) · [全浅紧凑](browser/light-compact.png) · [全深标准](browser/dark-standard.png)。首页另对照[编辑身份](browser/editor.png)、[只读身份](browser/reader.png)、[修订冲突](browser/conflict.png)和[断流快照](browser/stale.png)。
