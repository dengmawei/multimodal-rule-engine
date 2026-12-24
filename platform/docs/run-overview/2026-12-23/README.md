# 首页关注与运行返回复核（#45）

后续的[真实代理首页往返与回执核查](../../run-joint/README.md)另行记录。

2026-12-23，基线 `c5131a65a83bdff7f8e0b684ff5ea8feddb9d396`，代码及用例 `d604e41a84a87a6f940293e40f96e184af9576e6`。旧任务分支 `81709c8` 已合并，干净快进。只读比对本机 `2bb8538` 上未提交的 RunSummary、RunMonitor 和诊断改动，保留原件。沿用主线的空间隔离、草稿修订收藏、投影校验与首因核对。

## 实机样稿与异常记录

Windows、Node 24.14.1、Vue 3.5.46、Playwright 1.65.1、Chrome 159.0.8154.113。以下截图来自真实 Vue 工作台与回环 HTTP 固定样本，测试各自分配端口，使用独立浏览器上下文和内存事件 `sample-*`，不访问业务库。样本中各行彼此独立。

| 路径 | 核对结果 |
| --- | --- |
| [首页关注](sample-home.png) | 4 个运行实例，2 条已核实异常，1 条首因未知。GB20 的 40 条成员记录中 39 有效、P061 到期，不能据此认定泵停机。G2 等待周期无异常，G3 原尝试回执待查，G4 缺首因节点，保留计算失败事实。 |
| [总览返回](sample-list.png) | 从摘要进入回执待查范围。目标 B 已确认，不能匹配 A 的未知回执。按 A、运行中、看板和本地观测分钟筛选，进入 V4，返回总览另改条件，再后退两次，原条件、原行焦点均恢复。反向时间区间提示纠正。 |
| [运行收藏](sample-pins.png) | 390 像素下，收藏 V3 的 mean 节点后仍按原事件打开。服务推进到另一事件时，原地址不展示新画布和控制入口，明确选择后才进入最新观测。冻结后退不沿用另一个事件的样本。拒读清除运行引用。 |
| [读取失败](sample-offline.png) | 503 后当前状态未知，摘要不显示有效计数，保留时间和快照。修复了失联后仍能通过历史采样切换冻结状态的问题。恢复读取后可重新选择。过期、版本替换、迟到响应和切空间另有浏览器回归。 |

## 接口与集成边界

- 继续使用 `GET /api/control/spaces/{space}/runs`，未修改 HTTP、地址参数、控制命令或共享外壳。沿用序号、`fresh`、`eventExpired` 和读取状态判断观测有效性，不从成员有效期或关注阈值推导失联。
- 运行中实例按操作、规则、运行范围和版本去重。缺员与回执只计该类型首因经核对的运行机组行，同一实例下可有多行。可见成员数不充当应到数。目标限定与交付首因同时筛选时，须命中同一责任，未知回执须有原尝试。无依据时不合并跨规则问题。
- 首页摘要按对应范围查询，原“查询运行状态”恢复原总览。新增筛选随当前访问历史保存，时间区间取行观测时间，按浏览器本地时间包含首尾分钟，原值保留在时间提示中。按已加载投影筛选，不提供任意历史时段查询。运行最近访问与收藏各限 5 条，仅在本次授权会话内保存定位字段。重新读取后按原版本、节点和事件核对，不可见时隐藏详情。
- 可以独立合并本次前端改动。C52/C53 仍需提供正式观测覆盖、时效和跨规则关联、订阅及原尝试证据。多 Worker 的 40→39→40、独立恢复、真实目标与双模式代理 F5/F6、人工视觉签收均待后续联验。本轮未启动独占联调环境，未执行 Maven 全量验证。

## 本地复跑

在 `platform/workbench-ui` 下运行。构建与类型检查通过，主包 511.91 kB 触发 Vite 体积提示。Node 单测 144 项通过。29 项针对性浏览器用例通过（2.4 分钟），覆盖首页、运行监控和工作台评审，包含 390、1038、1366、1440、1920 像素宽度。

```powershell
npm.cmd ci --offline --no-audit --no-fund
npm.cmd run build
npm.cmd test
$env:RUN_EVIDENCE='test-results/overview-sample'
npm.cmd run test:browser -- home.spec.mjs run-monitor.spec.mjs workspace-review.spec.mjs
```

[首页单测](../../../workbench-ui/tests/unit/home.test.mjs)与[浏览器用例](../../../workbench-ui/tests/browser/run-monitor.spec.mjs)包含正反例。下面另用[历史代理存档](../proxy/browser.json)逐条离线回放，四种原响应均匹配原节点及 V3，最新发布版 V4。仅 MISSING、UNKNOWN 分别进入缺员和回执范围。本次未重新连接该代理。

```powershell
@'
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {summarizeRuns,filterRuns,emptyFilters,focusCounts} from './src/home/run-summary.js';
import {runTarget} from './src/home/run-target.js';
import {resolveVisit} from './src/home/run-visits.js';
const data=JSON.parse(readFileSync('../docs/run-overview/proxy/browser.json','utf8'));
for (const cause of ['MISSING','PENDING','UNKNOWN','FAILED']) {
  const row=data[cause], {rows,counts}=summarizeRuns([row],true,0);
  assert.equal(counts.issue,1);
  assert.equal(filterRuns(rows,emptyFilters(),row.nodeId,cause).length,1);
  assert.equal(resolveVisit([row],runTarget(row)).row,row);
  assert.equal(focusCounts(rows).receipt,Number(cause==='UNKNOWN'));
  assert.equal(focusCounts(rows).missing,Number(cause==='MISSING'));
  console.log(cause,row.groupId,row.version,row.latestVersion,focusCounts(rows));
}
'@ | node --input-type=module
```
